package com.neethu.aiavatar_xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AI 配置应用状态机纯 JVM 锁(docs/xr-app-feature-port-plan.md §6.1「UI 显示
 * 已保存 / 正在应用 / 已生效 / 失败及原因,不以写入 prefs 冒充生效;异步应用
 * 串行化并带 generation ID,旧结果不得覆盖新选择」):推进链 / busy 拒绝 /
 * 旧代次结果不覆写 / FAILED 携带原因且可重试。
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
}
