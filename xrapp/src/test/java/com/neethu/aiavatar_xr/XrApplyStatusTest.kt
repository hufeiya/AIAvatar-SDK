package com.neethu.aiavatar_xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AI 配置应用状态机纯 JVM 锁(docs/xr-app-feature-port-plan.md §6.1「UI 显示
 * 已保存 / 正在应用 / 已生效 / 失败及原因,不以写入 prefs 冒充生效;异步应用
 * 串行化并带 generation ID,旧结果不得覆盖新选择」):推进链 / busy 拒绝及其
 * 回显文案 / 旧代次结果不覆写 / FAILED 携带原因且可重试 / FAILED→重试→APPLIED
 * 代次推进 / contextRotated 标记与新 contextId 透传(分片4)。
 *
 * 用例业务语义(provider 路由/音色写回/上下文轮换)由 avatar-companion 既有
 * UpdateAiSettingsTest/SelectContextTest 锁定,不在 xrapp 重复——本类只锁
 * 状态机面(阶段/代次/透传标记/回显文案)。
 */
class XrApplyStatusTest {

    @Test
    fun `advances idle to saved to applying to applied with monotonic generation`() {
        val m = XrApplyStatusMachine()
        assertEquals(ApplyPhase.IDLE, m.current.phase)
        assertEquals(0L, m.current.generation)
        assertTrue(m.requestSave())
        val saved = m.current
        assertEquals(ApplyPhase.SAVED, saved.phase)
        assertEquals(1L, saved.generation)
        assertTrue(m.beginApply())
        val applying = m.current
        assertEquals(ApplyPhase.APPLYING, applying.phase)
        assertEquals(2L, applying.generation)
        assertTrue(m.markApplied(applying.generation))
        val applied = m.current
        assertEquals(ApplyPhase.APPLIED, applied.phase)
        assertNull(applied.reason)
        // 每次被接受的推进换代次(单调递增)
        assertEquals(3L, applied.generation)
    }

    @Test
    fun `save request during applying is rejected as busy`() {
        val m = XrApplyStatusMachine()
        m.requestSave()
        m.beginApply()
        val before = m.current
        // APPLYING 期间:新保存请求拒绝,状态与代次原地不动
        assertFalse(m.requestSave())
        assertEquals(before, m.current)
        // SAVED(已认领、尚未 beginApply)同样 busy,不接受第二个请求
        val m2 = XrApplyStatusMachine()
        assertTrue(m2.requestSave())
        assertFalse(m2.requestSave())
        assertEquals(ApplyPhase.SAVED, m2.current.phase)
    }

    @Test
    fun `stale generation applied and failed results do not overwrite newer state`() {
        val m = XrApplyStatusMachine()
        m.requestSave()
        m.beginApply()
        // 结果携带的代次 = APPLYING 认领时的代次(beginApply 已再换代)
        val oldGen = m.current.generation
        assertTrue(m.markFailed(oldGen, "旧代次失败"))
        // 重新走链:新代次认领
        m.requestSave()
        m.beginApply()
        val newGen = m.current.generation
        assertTrue(newGen > oldGen)
        // 旧代次的完成/失败结果不得覆写新代次(拒绝,状态与代次不动)
        assertFalse(m.markApplied(oldGen))
        assertFalse(m.markFailed(oldGen, "迟到失败"))
        assertEquals(ApplyPhase.APPLYING, m.current.phase)
        assertEquals(newGen, m.current.generation)
        // 新代次结果正常接受
        assertTrue(m.markApplied(newGen))
        assertEquals(ApplyPhase.APPLIED, m.current.phase)
    }

    @Test
    fun `failed carries reason and retry reenters chain via request save`() {
        val m = XrApplyStatusMachine()
        m.requestSave()
        m.beginApply()
        val gen = m.current.generation
        assertTrue(m.markFailed(gen, "TTS 适配器装配失败"))
        val failed = m.current
        assertEquals(ApplyPhase.FAILED, failed.phase)
        assertEquals("TTS 适配器装配失败", failed.reason)
        // 可重试:再按保存 = 重新走链(FAILED → SAVED,代次继续单调;不经 IDLE)
        assertTrue(m.requestSave())
        assertEquals(ApplyPhase.SAVED, m.current.phase)
        assertTrue(m.current.generation > failed.generation)
    }

    @Test
    fun `mark results rejected outside applying phase`() {
        val m = XrApplyStatusMachine()
        // IDLE:无在途应用,完成/失败结果无处落
        assertFalse(m.markApplied(0L))
        assertFalse(m.markFailed(0L, "x"))
        assertEquals(ApplyPhase.IDLE, m.current.phase)
        m.requestSave()
        // SAVED:应用未开始,同样不接受结果
        assertFalse(m.markApplied(m.current.generation))
        assertEquals(ApplyPhase.SAVED, m.current.phase)
        // beginApply 只接受 SAVED:进入 APPLYING 后重复 beginApply 拒绝
        assertTrue(m.beginApply())
        assertFalse(m.beginApply())
        assertEquals(ApplyPhase.APPLYING, m.current.phase)
    }

    // ── 分片4扩充:busy 拒绝回显文案 / FAILED→重试→APPLIED 代次推进 / ──────────
    // ── contextRotated 标记透传(纯状态机面;业务语义归 avatar-companion)──────

    @Test
    fun `busy rejection message names the in-flight phase`() {
        // SAVED(已认领、应用未开始)被拒:文案说明「已保存、排队应用」
        val m = XrApplyStatusMachine()
        assertTrue(m.requestSave())
        assertEquals(
            "AI 配置保存被拒:上一次配置已保存、正在排队应用,稍后再试",
            m.current.busyRejectMessage())
        // APPLYING 被拒:文案说明「正在应用」
        assertTrue(m.beginApply())
        assertEquals(
            "AI 配置保存被拒:正在应用上一次配置,稍后再试",
            m.current.busyRejectMessage())
        // 拒绝不改状态:文案描述的仍是原地不动的在途阶段
        val before = m.current
        assertFalse(m.requestSave())
        assertEquals(before, m.current)
        assertEquals("正在应用…", m.current.statusLine())
    }

    @Test
    fun `failed retry and applied keeps generation monotonic across the chain`() {
        val m = XrApplyStatusMachine()
        m.requestSave()
        m.beginApply()
        val failedGen = m.current.generation
        assertTrue(m.markFailed(failedGen, "新配置装配失败: TTS 适配器装配失败"))
        assertEquals(ApplyPhase.FAILED, m.current.phase)
        // 重试 = 再按保存:FAILED → SAVED(重新认领,代次继续单调;不经 IDLE)
        assertTrue(m.requestSave())
        val retriedSaved = m.current
        assertEquals(ApplyPhase.SAVED, retriedSaved.phase)
        assertTrue(retriedSaved.generation > failedGen)
        // → APPLYING → APPLIED:整条链代次严格递增,APPLIED 无失败原因残留
        assertTrue(m.beginApply())
        val retriedGen = m.current.generation
        assertTrue(retriedGen > retriedSaved.generation)
        assertTrue(m.markApplied(retriedGen))
        val applied = m.current
        assertEquals(ApplyPhase.APPLIED, applied.phase)
        assertNull(applied.reason)
        assertTrue(applied.generation > retriedGen)
    }

    @Test
    fun `applied carries contextRotated and new contextId marker`() {
        val m = XrApplyStatusMachine()
        m.requestSave()
        m.beginApply()
        // 身份签名变化(服务商/模型):APPLIED 携带轮换标记与新 contextId
        val gen = m.current.generation
        assertTrue(m.markApplied(gen, contextRotated = true, contextId = "ctx-b"))
        val rotated = m.current
        assertEquals(ApplyPhase.APPLIED, rotated.phase)
        assertTrue(rotated.contextRotated)
        assertEquals("ctx-b", rotated.contextId)
        assertNull(rotated.reason)
        assertEquals("已生效(新上下文 ctx-b)", rotated.statusLine())
        // 语音/Key 变化不轮换(AiResolution 签名不含):无标记,状态行不附上下文
        assertTrue(m.requestSave())
        assertTrue(m.beginApply())
        assertTrue(m.markApplied(m.current.generation))
        val unrotated = m.current
        assertEquals(ApplyPhase.APPLIED, unrotated.phase)
        assertFalse(unrotated.contextRotated)
        assertNull(unrotated.contextId)
        assertEquals("已生效", unrotated.statusLine())
        // 迟到的轮换标记不得覆写新代次(与 reason 同一 CAS 闸)
        m.requestSave()
        m.beginApply()
        val newGen = m.current.generation
        assertFalse(m.markApplied(gen, contextRotated = true, contextId = "ctx-stale"))
        assertEquals(ApplyPhase.APPLYING, m.current.phase)
        assertEquals(newGen, m.current.generation)
    }

    @Test
    fun `status line renders the four phases verbatim`() {
        // IDLE 无行(页面隐藏);其余四态直显,文案与计划 §6.1 逐字对应
        assertEquals("", XrApplyStatus().statusLine())
        assertEquals("已保存", XrApplyStatus(ApplyPhase.SAVED, 1L).statusLine())
        assertEquals("正在应用…", XrApplyStatus(ApplyPhase.APPLYING, 2L).statusLine())
        assertEquals("已生效", XrApplyStatus(ApplyPhase.APPLIED, 3L).statusLine())
        assertEquals(
            "失败:TTS 适配器装配失败",
            XrApplyStatus(ApplyPhase.FAILED, 4L, "TTS 适配器装配失败").statusLine())
    }

    // ── 分片1扩充(评审#2):SAVED 阶段失败臂 / 中性认领文案 ──────────────────

    @Test
    fun `saved phase failure arm releases the claim so later requests can claim`() {
        val m = XrApplyStatusMachine()
        assertTrue(m.requestSave())
        val savedGen = m.current.generation
        // 认领后、beginApply 前失败(deleteContext DAO IO 抛错/参数校验失败):
        // SAVED → FAILED,不再楔死 SAVED(busy 拒绝一切直到重启的同族坑)
        assertTrue(m.markFailed(savedGen, "上下文删除预步骤失败: DAO IO 抛错"))
        val failed = m.current
        assertEquals(ApplyPhase.FAILED, failed.phase)
        assertEquals("上下文删除预步骤失败: DAO IO 抛错", failed.reason)
        assertTrue("FAILED 状态不再 busy,后续请求可重新认领", !failed.busy)
        // 重新认领走链完整可推进(FAILED → SAVED → APPLYING → APPLIED)
        assertTrue(m.requestSave())
        assertEquals(ApplyPhase.SAVED, m.current.phase)
        assertTrue(m.current.generation > failed.generation)
        assertTrue(m.beginApply())
        assertTrue(m.markApplied(m.current.generation))
        assertEquals(ApplyPhase.APPLIED, m.current.phase)
    }

    @Test
    fun `saved failure arm keeps stale generation and phase guards`() {
        val m = XrApplyStatusMachine()
        // IDLE 仍不接受失败结果(与既有闸一致)
        assertFalse(m.markFailed(0L, "x"))
        assertEquals(ApplyPhase.IDLE, m.current.phase)
        m.requestSave()
        m.beginApply()
        assertTrue(m.markApplied(m.current.generation))
        // 走完一轮链后:旧代次(SAVED/APPLYING 期)的失败结果不得覆写 APPLIED
        val staleGen = m.current.generation - 1
        assertFalse(m.markFailed(staleGen, "迟到失败"))
        assertEquals(ApplyPhase.APPLIED, m.current.phase)
        // 新认领后本轮代次失败正常接受(状态机可继续推进)
        assertTrue(m.requestSave())
        val cur = m.current
        assertTrue(m.markFailed(cur.generation, "本轮失败"))
        assertEquals(ApplyPhase.FAILED, m.current.phase)
    }

    @Test
    fun `neutral busy rejection message drops the ai config wording`() {
        // SAVED 被拒:中性措辞只描述「已认领、排队执行」,不带「AI 配置保存」语境
        val m = XrApplyStatusMachine()
        assertTrue(m.requestSave())
        assertEquals(
            "上下文切换被拒:上一次应用已认领、正在排队执行,稍后再试",
            m.current.busyRejectMessageNeutral("上下文切换"))
        // APPLYING 被拒:同为中性措辞(评审#2:上下文/人物操作不该读作保存)
        assertTrue(m.beginApply())
        assertEquals(
            "上下文删除被拒:上一次应用仍在进行中,稍后再试",
            m.current.busyRejectMessageNeutral("上下文删除"))
        // 拒绝不改状态
        val before = m.current
        assertFalse(m.requestSave())
        assertEquals(before, m.current)
        // AI 配置链的原生文案保持不变(分片4 既有口径)
        assertEquals(
            "AI 配置保存被拒:正在应用上一次配置,稍后再试",
            m.current.busyRejectMessage())
    }
}
