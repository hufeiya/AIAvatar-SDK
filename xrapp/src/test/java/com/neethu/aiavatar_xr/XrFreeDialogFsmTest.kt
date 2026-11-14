package com.neethu.aiavatar_xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 免按说话档状态机纯 JVM 锁(docs/xr-openxr-feasibility.md §6 P2「自由对话 +
 * 半双工」+ §10 风险 13「TTS SPEAKING 期间暂停收音,恢复带防抖」):
 * 开麦防抖/句尾静默收口/无语音丢弃/硬上限/半双工强制暂停/冷却/PTT 抢麦。
 * 时间全部显式传入,确定可重放;tick=100ms(Config 默认)。
 */
class XrFreeDialogFsmTest {

    private val cfg = XrFreeDialogFsm.Config()

    /** 推进辅助:每步 +100ms 喂一个幅度采样,返回最后一步的时刻。 */
    private fun feed(
        fsm: XrFreeDialogFsm,
        amp: Int,
        micAllowed: Boolean,
        steps: Int,
        startMs: Long,
    ): Long {
        var now = startMs
        repeat(steps) {
            now += cfg.tickMs
            fsm.evaluate(amp, micAllowed, now)
        }
        return now
    }

    /** 安静放行直到开麦(START 在 feed 内触发),返回 START 那步的时刻(=录音起点)。 */
    private fun armQuiet(fsm: XrFreeDialogFsm, startMs: Long): Long {
        var now = startMs
        repeat(30) {
            now += cfg.tickMs
            if (fsm.evaluate(0, true, now) == XrFreeDialogFsm.Action.START) return now
        }
        throw AssertionError("FSM never armed")
    }

    // ── 开麦防抖(恢复带防抖)────────────────────────────────────────────────

    @Test
    fun `arms only after mic stays allowed for debounce window`() {
        val fsm = XrFreeDialogFsm(cfg)
        // 安静放行 500ms(< 800ms 防抖窗):不开麦
        var now = feed(fsm, amp = 0, micAllowed = true, steps = 5, startMs = 0)
        assertEquals(XrFreeDialogFsm.Action.NONE, fsm.evaluate(0, true, now))
        assertFalse(fsm.isRecording)
        // 继续安静到累计 700ms(第一步放行时刻=100ms):仍不开麦
        now = feed(fsm, amp = 0, micAllowed = true, steps = 3, startMs = now)
        assertFalse(fsm.isRecording)
        // 累计 800ms 整 → 开麦
        now += cfg.tickMs
        assertEquals(XrFreeDialogFsm.Action.START, fsm.evaluate(0, true, now))
        assertTrue(fsm.isRecording)
        assertEquals(1, fsm.arms)
    }

    @Test
    fun `brief mic allowance does not accumulate toward arm debounce`() {
        val fsm = XrFreeDialogFsm(cfg)
        var now = feed(fsm, amp = 0, micAllowed = true, steps = 5, startMs = 0)   // 500ms 安静
        // 放行中断(SPEAKING 想开始/PTT 抢了):安静计时清零
        now = feed(fsm, amp = 0, micAllowed = false, steps = 1, startMs = now)
        now = feed(fsm, amp = 0, micAllowed = true, steps = 5, startMs = now)     // 又只有 500ms
        now += cfg.tickMs
        assertEquals(XrFreeDialogFsm.Action.NONE, fsm.evaluate(0, true, now))
        assertFalse(fsm.isRecording)
    }

    // ── 句尾静默收口 → SEND ──────────────────────────────────────────────────

    @Test
    fun `speech confirmed then silence sends utterance`() {
        val fsm = XrFreeDialogFsm(cfg)
        val armT = armQuiet(fsm, 0)
        // 说话 ~300ms → 连续 2 个超阈即确认
        feed(fsm, amp = 9_000, micAllowed = true, steps = 3, startMs = armT)
        assertTrue(fsm.hasSpeech)
        // 滞回带(1800..3500):不算静默也不重置语音,继续录
        val midT = feed(fsm, amp = 2_500, micAllowed = true, steps = 2, startMs = armT + 300)
        assertEquals(XrFreeDialogFsm.Action.NONE, fsm.evaluate(2_500, true, midT))
        assertTrue(fsm.isRecording)
        // 安静 800ms(不足 900):不送
        val tailT = feed(fsm, amp = 300, micAllowed = true, steps = 8, startMs = midT)
        assertEquals(XrFreeDialogFsm.Action.NONE, fsm.evaluate(300, true, tailT))
        // 静默累计满 900ms → 收口送 ASR
        assertEquals(XrFreeDialogFsm.Action.SEND, fsm.evaluate(300, true, tailT + 2 * cfg.tickMs))
        assertFalse(fsm.isRecording)
        assertEquals(1, fsm.sends)
    }

    @Test
    fun `speech resumes reset silence timer`() {
        val fsm = XrFreeDialogFsm(cfg)
        val armT = armQuiet(fsm, 0)
        feed(fsm, amp = 9_000, micAllowed = true, steps = 2, startMs = armT)
        // 静默 700ms(不足 900)→ 说话 → 再静默 700ms:计时器被重置,不送
        var now = feed(fsm, amp = 300, micAllowed = true, steps = 7, startMs = armT + 200)
        now = feed(fsm, amp = 9_000, micAllowed = true, steps = 1, startMs = now)
        now = feed(fsm, amp = 300, micAllowed = true, steps = 7, startMs = now)
        now += cfg.tickMs
        assertEquals(XrFreeDialogFsm.Action.NONE, fsm.evaluate(300, true, now))
        assertTrue(fsm.isRecording)
    }

    @Test
    fun `two loud samples required to confirm speech`() {
        val fsm = XrFreeDialogFsm(cfg)
        val armT = armQuiet(fsm, 0)
        feed(fsm, amp = 9_000, micAllowed = true, steps = 1, startMs = armT)      // 只 1 个超阈
        assertFalse(fsm.hasSpeech)
        // 之后一直安静:8s 无语音超时丢弃(不送静音文件)
        val now = feed(fsm, amp = 500, micAllowed = true, steps = 90, startMs = armT + 100)
        assertFalse(fsm.hasSpeech)
        assertEquals(1, fsm.discards)
        assertFalse(fsm.isRecording)
    }

    // ── 无语音超时丢弃 ───────────────────────────────────────────────────────

    @Test
    fun `no speech within timeout discards instead of sending silence`() {
        val fsm = XrFreeDialogFsm(cfg)
        val armT = armQuiet(fsm, 0)
        val t = feed(fsm, amp = 500, micAllowed = true, steps = 79, startMs = armT) // 7.9s
        assertEquals(XrFreeDialogFsm.Action.NONE, fsm.evaluate(500, true, t))
        assertTrue(fsm.isRecording)
        assertEquals(XrFreeDialogFsm.Action.DISCARD, fsm.evaluate(500, true, t + cfg.tickMs)) // 8s
        assertFalse(fsm.isRecording)
        assertEquals(1, fsm.discards)
        assertEquals(0, fsm.sends)
    }

    @Test
    fun `max utterance cap forces send while speech keeps flowing`() {
        val fsm = XrFreeDialogFsm(cfg)
        val armT = armQuiet(fsm, 0)
        val t = feed(fsm, amp = 9_000, micAllowed = true, steps = 149, startMs = armT) // 14.9s
        assertTrue(fsm.isRecording)
        assertEquals(XrFreeDialogFsm.Action.SEND, fsm.evaluate(9_000, true, t + cfg.tickMs)) // 15s
        assertEquals(1, fsm.sends)
    }

    // ── 半双工:SPEAKING 期间强制暂停收音(风险 13)────────────────────────────

    @Test
    fun `speaker starting mid utterance discards recording immediately`() {
        val fsm = XrFreeDialogFsm(cfg)
        val armT = armQuiet(fsm, 0)
        feed(fsm, amp = 9_000, micAllowed = true, steps = 5, startMs = armT)      // 已确认语音
        // phase → SPEAKING(micAllowed=false):立即 DISCARD,哪怕有语音也不送(混回声)
        val t = armT + 500
        assertEquals(XrFreeDialogFsm.Action.DISCARD, fsm.evaluate(9_000, false, t))
        assertFalse(fsm.isRecording)
        assertEquals(1, fsm.discards)
        assertEquals(1, fsm.speakerPauses)
        assertEquals(0, fsm.sends)
    }

    @Test
    fun `rearm after speaker pause needs cooldown plus debounce`() {
        val fsm = XrFreeDialogFsm(cfg)
        val armT = armQuiet(fsm, 0)
        feed(fsm, amp = 9_000, micAllowed = true, steps = 3, startMs = armT)
        val discardT = armT + 400
        assertEquals(XrFreeDialogFsm.Action.DISCARD, fsm.evaluate(9_000, false, discardT))
        // 播放结束后立即放行:冷却(1200ms)内不开麦
        var now = feed(fsm, amp = 0, micAllowed = true, steps = 10, startMs = discardT)
        now += cfg.tickMs
        assertEquals(XrFreeDialogFsm.Action.NONE, fsm.evaluate(0, true, now))
        // 冷却过 → 防抖 800ms 内不开麦
        now = feed(fsm, amp = 0, micAllowed = true, steps = 5, startMs = now)
        now += cfg.tickMs
        assertEquals(XrFreeDialogFsm.Action.NONE, fsm.evaluate(0, true, now))
        // 防抖窗满 → 开麦(恢复带防抖 ✓)
        now = feed(fsm, amp = 0, micAllowed = true, steps = 3, startMs = now)
        assertTrue(fsm.isRecording)
    }

    // ── SEND/DISCARD 后的冷却 ────────────────────────────────────────────────

    @Test
    fun `after send no immediate rearm during cooldown`() {
        val fsm = XrFreeDialogFsm(cfg)
        val armT = armQuiet(fsm, 0)
        feed(fsm, amp = 9_000, micAllowed = true, steps = 3, startMs = armT)
        // 9 步静默(800ms,不足 900)→ 第 900ms 收口 SEND
        val sendT = feed(fsm, amp = 300, micAllowed = true, steps = 9, startMs = armT + 300) + cfg.tickMs
        assertEquals(XrFreeDialogFsm.Action.SEND, fsm.evaluate(300, true, sendT))
        // 立刻安静放行 → 冷却内 NONE
        var now = feed(fsm, amp = 0, micAllowed = true, steps = 5, startMs = sendT)
        assertEquals(XrFreeDialogFsm.Action.NONE, fsm.evaluate(0, true, now))
        assertFalse(fsm.isRecording)
    }

    // ── PTT 抢麦:abort ───────────────────────────────────────────────────────

    @Test
    fun `abort returns true when recording and resets without cooldown`() {
        val fsm = XrFreeDialogFsm(cfg)
        val armT = armQuiet(fsm, 0)
        feed(fsm, amp = 9_000, micAllowed = true, steps = 3, startMs = armT)
        assertTrue(fsm.abort())
        assertFalse(fsm.isRecording)
        assertFalse(fsm.hasSpeech)
        // PTT 释放回 IDLE 后立刻放行:无冷却,只走常规防抖(800ms 后开麦)
        val now = armQuiet(fsm, armT + 300)
        assertTrue(fsm.isRecording)
        assertEquals(2, fsm.arms)
    }

    @Test
    fun `abort returns false when idle`() {
        val fsm = XrFreeDialogFsm(cfg)
        assertFalse(fsm.abort())
    }

    // ── 计数 ─────────────────────────────────────────────────────────────────

    @Test
    fun `counters accumulate across cycles`() {
        val fsm = XrFreeDialogFsm(cfg)
        // 第 1 轮:说一句 → SEND
        val armT1 = armQuiet(fsm, 0)
        feed(fsm, amp = 9_000, micAllowed = true, steps = 3, startMs = armT1)
        val sendT = feed(fsm, amp = 300, micAllowed = true, steps = 9, startMs = armT1 + 300) + cfg.tickMs
        assertEquals(XrFreeDialogFsm.Action.SEND, fsm.evaluate(300, true, sendT))
        // 第 2 轮:冷却+防抖后重新开麦 → 8s 无语音 → DISCARD
        val armT2 = armQuiet(fsm, sendT)
        val t2 = feed(fsm, amp = 500, micAllowed = true, steps = 79, startMs = armT2)
        assertEquals(XrFreeDialogFsm.Action.DISCARD, fsm.evaluate(500, true, t2 + cfg.tickMs))
        assertEquals(2, fsm.arms)
        assertEquals(1, fsm.sends)
        assertEquals(1, fsm.discards)
        assertEquals(0, fsm.speakerPauses)
    }
}
