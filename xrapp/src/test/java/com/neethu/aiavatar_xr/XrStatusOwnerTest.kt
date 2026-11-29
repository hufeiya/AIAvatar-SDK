package com.neethu.aiavatar_xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设置页 AI 四态状态行归属仲裁(阶段3 遗留 #8 收口)纯 JVM 锁:[XrStatusOwner
 * .settingsStatusLine] 五相位(IDLE/SAVED/APPLYING/APPLIED/FAILED,[XrApplyStatus]
 * 状态面)× charTxInFlight 双布尔**全矩阵**断言——
 * - charTx 在途(true)= 恒 null:人物事务认领共享状态机期间,AI 四态行不渗设置页;
 * - 不在途(false)= statusLine() 原文透传(IDLE 空串转 null = 页面隐藏该行);
 * - FAILED 的 reason 原样透传;APPLIED 轮换形态(新上下文)同为透传。
 */
class XrStatusOwnerTest {

    // ── 矩阵:IDLE(空态)──────────────────────────────────────────────────────

    @Test
    fun `idle maps to null in both in-flight arms`() {
        val status = XrApplyStatus()  // IDLE gen=0
        assertNull("IDLE 不在途 → statusLine() 空串转 null(页面隐藏)",
            XrStatusOwner.settingsStatusLine(status, charTxInFlight = false))
        assertNull("IDLE 在途 → 恒 null",
            XrStatusOwner.settingsStatusLine(status, charTxInFlight = true))
    }

    // ── 矩阵:SAVED / APPLYING / APPLIED / FAILED(四态 × 双布尔)────────────────

    @Test
    fun `saved phase is hidden while char tx in flight and verbatim otherwise`() {
        val status = XrApplyStatus(ApplyPhase.SAVED, 1L)
        assertNull("SAVED + charTx 在途 → null(#8:机器此时描述人物事务认领)",
            XrStatusOwner.settingsStatusLine(status, charTxInFlight = true))
        assertEquals("SAVED 不在途 → statusLine() 原文",
            status.statusLine(), XrStatusOwner.settingsStatusLine(status, charTxInFlight = false))
        assertEquals("已保存", XrStatusOwner.settingsStatusLine(status, charTxInFlight = false))
    }

    @Test
    fun `applying phase is hidden while char tx in flight and verbatim otherwise`() {
        val status = XrApplyStatus(ApplyPhase.APPLYING, 2L)
        assertNull("APPLYING + charTx 在途 → null",
            XrStatusOwner.settingsStatusLine(status, charTxInFlight = true))
        assertEquals("APPLYING 不在途 → statusLine() 原文",
            status.statusLine(), XrStatusOwner.settingsStatusLine(status, charTxInFlight = false))
        assertEquals("正在应用…", XrStatusOwner.settingsStatusLine(status, charTxInFlight = false))
    }

    @Test
    fun `applied phase is hidden while char tx in flight and verbatim otherwise`() {
        val plain = XrApplyStatus(ApplyPhase.APPLIED, 3L)
        assertNull("APPLIED + charTx 在途 → null(人物事务的 APPLIED 不是 AI 配置的)",
            XrStatusOwner.settingsStatusLine(plain, charTxInFlight = true))
        assertEquals("APPLIED 不在途 → statusLine() 原文",
            plain.statusLine(), XrStatusOwner.settingsStatusLine(plain, charTxInFlight = false))
        assertEquals("已生效", XrStatusOwner.settingsStatusLine(plain, charTxInFlight = false))
        // 轮换形态(contextRotated+contextId)同为透传,文案由 statusLine 正本持有
        val rotated = XrApplyStatus(ApplyPhase.APPLIED, 4L, null, contextRotated = true, contextId = "ctx-b")
        assertNull(XrStatusOwner.settingsStatusLine(rotated, charTxInFlight = true))
        assertEquals("已生效(新上下文 ctx-b)",
            XrStatusOwner.settingsStatusLine(rotated, charTxInFlight = false))
    }

    @Test
    fun `failed phase is hidden while char tx in flight and reason passes verbatim`() {
        val reason = "TTS 适配器装配失败"
        val status = XrApplyStatus(ApplyPhase.FAILED, 5L, reason)
        assertNull("FAILED + charTx 在途 → null",
            XrStatusOwner.settingsStatusLine(status, charTxInFlight = true))
        val line = XrStatusOwner.settingsStatusLine(status, charTxInFlight = false)
        assertEquals("FAILED 不在途 → statusLine() 原文",
            status.statusLine(), line)
        assertEquals("失败:$reason", line)
        assertTrue("reason 原样透传(含空格/标点不清洗)", line!!.endsWith(reason))
    }

    // ── 归属语义边界:在途判别不问相位(任何相位只要在途即 null)──────────────

    @Test
    fun `in flight arm never leaks any phase line`() {
        val phases = listOf(
            XrApplyStatus(),
            XrApplyStatus(ApplyPhase.SAVED, 1L),
            XrApplyStatus(ApplyPhase.APPLYING, 2L),
            XrApplyStatus(ApplyPhase.APPLIED, 3L),
            XrApplyStatus(ApplyPhase.APPLIED, 4L, null, contextRotated = true, contextId = "ctx-c"),
            XrApplyStatus(ApplyPhase.FAILED, 5L, "任意原因"),
        )
        phases.forEach { status ->
            assertNull("相位=${status.phase} 在 charTx 在途时必须隐藏",
                XrStatusOwner.settingsStatusLine(status, charTxInFlight = true))
        }
    }
}
