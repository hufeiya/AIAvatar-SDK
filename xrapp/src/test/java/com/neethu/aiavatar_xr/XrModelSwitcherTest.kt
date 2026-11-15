package com.neethu.aiavatar_xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 模型切换状态机纯 JVM 锁(分片2;决策/执行分离同 XrApplyStatusTest/XrFreeDialog
 * 模式):代次单调 / busy 拒绝 / 成功臂与开关闸动作 / 失败恢复臂(gen 不变重载
 * 切换前模型)/ 恢复再失败兜底臂 / 兜底也失败关闸落透传 / 迟到回调丢弃(闸开
 * 附关闸防永久失画)/ loadAsync 拒绝回滚 / FELLBACK 可重试。
 *
 * 执行体接线(XrAvatarPipeline 的闸序/装配序/宿主字段回写)依赖 OpenXrHost/
 * XrAvatarMount,不可 JVM 化,归真机冒烟(方案「脚本统一阶段必须显式排入的
 * 真机判据」);本类只锁转移表与动作载荷,闸动作载荷即执行体的开/关闸指令。
 */
class XrModelSwitcherTest {

    /** 单测正本:与生产路径无关的占位路径(生产由 pipeline 注入 MainActivity.VRM_ASSET)。 */
    private val defaultAsset = "vrms/DEFAULT.vrm"

    private fun newSwitcher(): XrModelSwitcher = XrModelSwitcher(defaultAsset)

    // ── 认领与代次 ───────────────────────────────────────────────────────────

    @Test
    fun `switchTo claims with open gates action and monotonic generation`() {
        val m = newSwitcher()
        assertEquals(XrModelSwitcher.XrModelSwitchState.Idle(0L), m.state)
        assertFalse(m.busy)
        val action = m.switchTo(target = "vrms/B.vrm", prev = "vrms/A.vrm")
        // 认领即开闸指令(执行体据此后台加载;闸载荷=目标路径)
        assertEquals(XrModelSwitcher.Action.OpenGatesAndLoad("vrms/B.vrm"), action)
        val st = m.state
        assertTrue("认领后应处于 Switching(闸开)", m.busy && m.gatesOpen)
        assertEquals(XrModelSwitcher.XrModelSwitchState.Switching("vrms/B.vrm", "vrms/A.vrm", 1L), st)
        // 第二次尝试:上一尝试收口后代次继续单调(不回 0)
        assertTrue(m.onLoaded(1L) is XrModelSwitcher.Action.SettleSuccess)
        assertEquals(XrModelSwitcher.XrModelSwitchState.Idle(2L), m.state)
        m.switchTo("vrms/C.vrm", "vrms/B.vrm")
        assertEquals(3L, m.state.generation)
    }

    @Test
    fun `switchTo during switching or recovering is rejected as busy`() {
        val m = newSwitcher()
        m.switchTo("vrms/B.vrm", "vrms/A.vrm")
        val before = m.state
        // SWITCHING 期(闸开,加载在途):新请求 busy 拒绝,状态/代次原地不动
        assertEquals(XrModelSwitcher.Action.None, m.switchTo("vrms/C.vrm", "vrms/A.vrm"))
        assertEquals(before, m.state)
        assertEquals(
            "load_model 被拒:正在切换到「vrms/B.vrm」(加载窗口中),稍后再试",
            m.busyRejectMessage())
        // RECOVERING 期(恢复程在途):同样 busy 拒绝,文案指向恢复中的模型
        m.onLoadFailed(1L)
        assertEquals(XrModelSwitcher.Action.None, m.switchTo("vrms/C.vrm", "vrms/A.vrm"))
        assertEquals(
            "load_model 被拒:上一次切换失败、正在恢复「vrms/A.vrm」,稍后再试",
            m.busyRejectMessage())
        assertTrue(m.busy)
    }

    // ── 成功臂 ───────────────────────────────────────────────────────────────

    @Test
    fun `success arm settles to idle with close gates action`() {
        val m = newSwitcher()
        m.switchTo("vrms/B.vrm", "vrms/A.vrm")
        val action = m.onLoaded(1L)
        // 成功臂 = 关闸指令(执行体装配后恢复 frameSink/tickHandler/桥)
        assertEquals(XrModelSwitcher.Action.SettleSuccess, action)
        assertEquals(XrModelSwitcher.XrModelSwitchState.Idle(2L), m.state)
        assertFalse(m.gatesOpen)
    }

    // ── 失败恢复臂(gen 不变)──────────────────────────────────────────────────

    @Test
    fun `failure arm keeps gates closed and reloads previous model with same generation`() {
        val m = newSwitcher()
        m.switchTo("vrms/B.vrm", "vrms/A.vrm")
        val action = m.onLoadFailed(1L)
        // 失败臂 = 闸保持关闭重载切换前模型(不是关闸,也不是开新闸)
        assertEquals(XrModelSwitcher.Action.LoadWhileGated("vrms/A.vrm"), action)
        assertEquals(
            XrModelSwitcher.XrModelSwitchState.Recovering("vrms/A.vrm", toDefault = false, 1L),
            m.state,
        )
        assertTrue("恢复程闸仍开(人物暂隐持续到恢复装载完成)", m.gatesOpen)
        // 恢复成功:SettleSuccess 关闸回 Idle,代次按收口推进
        assertEquals(XrModelSwitcher.Action.SettleSuccess, m.onLoaded(1L))
        assertEquals(XrModelSwitcher.XrModelSwitchState.Idle(2L), m.state)
        assertFalse(m.gatesOpen)
    }

    // ── 兜底臂 ───────────────────────────────────────────────────────────────

    @Test
    fun `recovery failure falls back to default vrm load while gated`() {
        val m = newSwitcher()
        m.switchTo("vrms/B.vrm", "vrms/A.vrm")
        m.onLoadFailed(1L) // → Recovering(prev)
        val action = m.onLoadFailed(1L)
        // 恢复再失败 = 闸保持关闭重载默认 VRM(路径来自构造注入,非状态机自造)
        assertEquals(XrModelSwitcher.Action.LoadWhileGated(defaultAsset), action)
        assertEquals(
            XrModelSwitcher.XrModelSwitchState.Recovering("vrms/A.vrm", toDefault = true, 1L),
            m.state,
        )
    }

    @Test
    fun `fallback success settles into fellback with close gates action`() {
        val m = newSwitcher()
        m.switchTo("vrms/B.vrm", "vrms/A.vrm")
        m.onLoadFailed(1L)
        m.onLoadFailed(1L)
        val action = m.onLoaded(1L) // 兜底装载成功
        assertEquals(XrModelSwitcher.Action.SettleFellBack, action)
        assertEquals(XrModelSwitcher.XrModelSwitchState.FellBack(2L), m.state)
        assertFalse(m.gatesOpen)
    }

    @Test
    fun `fallback failure closes gates into fellback without load`() {
        val m = newSwitcher()
        m.switchTo("vrms/B.vrm", "vrms/A.vrm")
        m.onLoadFailed(1L)
        m.onLoadFailed(1L) // 兜底程认领
        // 兜底也失败:不再发起加载,关闸落 FELLBACK(执行体落透传+lastError)
        val action = m.onLoadFailed(1L)
        assertEquals(XrModelSwitcher.Action.SettleFellBack, action)
        assertEquals(XrModelSwitcher.XrModelSwitchState.FellBack(2L), m.state)
        assertFalse(m.gatesOpen)
        assertFalse(m.busy)
    }

    // ── 迟到回调丢弃(含「先关闸防永久失画」合同)──────────────────────────────

    @Test
    fun `stale callback while gates open closes gates before discard`() {
        val m = newSwitcher()
        m.switchTo("vrms/B.vrm", "vrms/A.vrm")
        assertTrue(m.gatesOpen)
        // gen 失配的迟到回调(正常接线不可达,防御臂):先关闸再丢弃,回稳态
        val action = m.onLoaded(99L)
        assertTrue(
            "迟到回调丢弃必须附关闸(防永久失画)",
            action is XrModelSwitcher.Action.DiscardStale &&
                (action as XrModelSwitcher.Action.DiscardStale).closeGates,
        )
        assertFalse(m.gatesOpen)
        assertEquals(XrModelSwitcher.XrModelSwitchState.Idle(2L), m.state)
        // 失败回调同理
        val m2 = newSwitcher()
        m2.switchTo("vrms/B.vrm", "vrms/A.vrm")
        assertTrue(
            m2.onLoadFailed(42L) is XrModelSwitcher.Action.DiscardStale &&
                (m2.state as? XrModelSwitcher.XrModelSwitchState.Idle) != null,
        )
        assertFalse(m2.gatesOpen)
    }

    @Test
    fun `stale callback while gates closed is dropped without gate action`() {
        val m = newSwitcher()
        m.switchTo("vrms/B.vrm", "vrms/A.vrm")
        m.onLoaded(1L) // 收口 → Idle(2)
        val before = m.state
        // 收口后同尝试的重复回调(gen 已过期):纯丢弃,状态/代次不动,无关闸载荷
        val action = m.onLoaded(1L)
        assertEquals(XrModelSwitcher.Action.DiscardStale(closeGates = false), action)
        assertEquals(before, m.state)
        // 失败回路的重复回调同样纯丢弃
        m.switchTo("vrms/C.vrm", "vrms/B.vrm")
        m.onLoadFailed(3L)
        m.onLoaded(3L) // 恢复成功收口
        val after = m.state
        assertEquals(
            XrModelSwitcher.Action.DiscardStale(closeGates = false),
            m.onLoadFailed(3L),
        )
        assertEquals(after, m.state)
    }

    // ── 回滚与重试 ───────────────────────────────────────────────────────────

    @Test
    fun `abort rolls back attempt and closes gates`() {
        val m = newSwitcher()
        m.switchTo("vrms/B.vrm", "vrms/A.vrm")
        // loadAvatarFromAssetsAsync 拒绝(loadGate 互斥;防御臂)→ 回滚关闸
        assertEquals(XrModelSwitcher.Action.Rollback, m.abort(1L))
        assertEquals(XrModelSwitcher.XrModelSwitchState.Idle(2L), m.state)
        assertFalse(m.gatesOpen)
        // 代次不符的 abort 不动状态
        m.switchTo("vrms/C.vrm", "vrms/B.vrm")
        assertEquals(XrModelSwitcher.Action.None, m.abort(99L))
        assertTrue(m.gatesOpen)
    }

    @Test
    fun `fellback state allows retry switch`() {
        val m = newSwitcher()
        m.switchTo("vrms/B.vrm", "vrms/A.vrm")
        m.onLoadFailed(1L)
        m.onLoadFailed(1L)
        m.onLoadFailed(1L) // 三连失败落 FELLBACK
        assertEquals(XrModelSwitcher.XrModelSwitchState.FellBack(2L), m.state)
        // FELLBACK 不是死态:可再次发起切换(换目标重试)
        assertEquals(
            XrModelSwitcher.Action.OpenGatesAndLoad("vrms/C.vrm"),
            m.switchTo("vrms/C.vrm", prev = defaultAsset),
        )
        assertTrue(m.gatesOpen)
    }

    @Test
    fun `results outside in-flight attempts are rejected`() {
        val m = newSwitcher()
        // IDLE:完成/失败/回滚无处落(无在途尝试)
        assertEquals(XrModelSwitcher.Action.DiscardStale(closeGates = false), m.onLoaded(0L))
        assertEquals(XrModelSwitcher.Action.DiscardStale(closeGates = false), m.onLoadFailed(0L))
        assertEquals(XrModelSwitcher.Action.None, m.abort(0L))
        assertEquals(XrModelSwitcher.XrModelSwitchState.Idle(0L), m.state)
        // 完整走一轮后状态机仍可继续推进(丢弃臂不楔死)
        assertEquals(
            XrModelSwitcher.Action.OpenGatesAndLoad("vrms/B.vrm"),
            m.switchTo("vrms/B.vrm", "vrms/A.vrm"),
        )
        assertEquals(XrModelSwitcher.Action.SettleSuccess, m.onLoaded(1L))
    }
}
