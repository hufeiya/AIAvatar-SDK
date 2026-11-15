package com.neethu.aiavatar_xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 人物切换事务状态机纯 JVM 锁(分片3;决策/执行分离同 XrModelSwitcherTest/
 * XrApplyStatusTest 模式):校验门四臂(卡可解析/模型在库/书在库/音色空走全局)
 * / 缺失模型 AWAIT_CHOICE 与取消恢复 / 代次单调 / busy 拒绝(连发激活的被拒者
 * 在机器层面零副作用=状态与代次原地不动,执行体保证「拒绝先于任何 prefs 写动」)
 * / 失败臂状态转移(SAVED 阶段失败臂可复用)。
 *
 * 执行体接线(XrCompanionHost 的认领先行/voice 后置持久/装载收口轮询)依赖
 * prefs/CardLibrary/XrAvatarPipeline,不可 JVM 化,归真机冒烟(方案「脚本统一
 * 阶段必须显式排入的真机判据」);本类只锁转移表。
 */
class XrCharacterTxTest {

    private fun newTx(): XrCharacterTx = XrCharacterTx()

    /** 常用库输入(卡可解析 + 模型/书全在库;各臂测试按需改一字段)。 */
    private val knownModels = listOf("A.vrm", "B.vrm", "C.vrm")
    private val knownBooks = listOf("book1.json", "book2.json")

    private fun okValidation() = XrCharacterTx.Validation.Ok

    // ── 校验门四臂 ───────────────────────────────────────────────────────────

    @Test
    fun `validate passes when card resolvable model and book in libraries`() {
        val tx = newTx()
        assertEquals(
            XrCharacterTx.Validation.Ok,
            tx.validate(
                entryResolved = true,
                boundModel = "A.vrm",
                knownModels = knownModels,
                boundBook = "book1.json",
                knownBooks = knownBooks,
            ),
        )
        assertEquals(
            "卡无模型维度(空绑定)与无绑定书(全局书)都不算缺失",
            XrCharacterTx.Validation.Ok,
            tx.validate(
                entryResolved = true,
                boundModel = null,
                knownModels = knownModels,
                boundBook = null,
                knownBooks = knownBooks,
            ),
        )
    }

    @Test
    fun `validate reports unresolvable card first`() {
        val tx = newTx()
        assertEquals(
            XrCharacterTx.Validation.CardUnresolvable,
            tx.validate(
                entryResolved = false,
                boundModel = "缺失.vrm",
                knownModels = knownModels,
                boundBook = "缺失书.json",
                knownBooks = knownBooks,
            ),
        )
    }

    @Test
    fun `validate reports missing book before recoverable missing model`() {
        val tx = newTx()
        // 卡/书/模型三臂同时缺失:不可恢复臂(书)先于可恢复臂(模型)——
        // 否则可能给出模型替代选择后、提交前才撞书缺失硬失败
        assertEquals(
            XrCharacterTx.Validation.MissingBook("缺失书.json"),
            tx.validate(
                entryResolved = true,
                boundModel = "缺失.vrm",
                knownModels = knownModels,
                boundBook = "缺失书.json",
                knownBooks = knownBooks,
            ),
        )
    }

    @Test
    fun `validate reports missing model with sorted known alternatives`() {
        val tx = newTx()
        val v = tx.validate(
            entryResolved = true,
            boundModel = "缺失.vrm",
            knownModels = listOf("C.vrm", "A.vrm", "  ", "B.vrm"),
            boundBook = null,
            knownBooks = knownBooks,
        )
        assertEquals(
            "缺失模型 → AWAIT 臂,候选=knownModels(空白条目剔除、排序稳定)",
            XrCharacterTx.Validation.MissingModel("缺失.vrm", listOf("A.vrm", "B.vrm", "C.vrm")),
            v,
        )
    }

    @Test
    fun `blank bound voice resolves to global (no voice dimension)`() {
        val tx = newTx()
        assertNull("空绑定 = 沿用全局,不写音色", tx.resolveBoundVoice(null))
        assertNull("空串 = 沿用全局", tx.resolveBoundVoice(""))
        assertNull("空白 = 沿用全局", tx.resolveBoundVoice("   "))
        assertEquals(
            "非空绑定原样保留(AiChatPrefs.voice 口径:完整引用或服务商短名)",
            "zh-CN-XiaoxiaoNeural",
            tx.resolveBoundVoice(" zh-CN-XiaoxiaoNeural "),
        )
    }

    // ── 缺失模型 AWAIT_CHOICE 与取消恢复 ─────────────────────────────────────

    @Test
    fun `missing model lands in await choice and cancel restores retryable state`() {
        val tx = newTx()
        val st = tx.begin(
            "card_a.json",
            XrCharacterTx.Validation.MissingModel("缺失.vrm", listOf("A.vrm", "B.vrm")),
        )
        assertEquals(
            XrCharacterTx.State.AwaitModelChoice(1L, "card_a.json", "缺失.vrm", listOf("A.vrm", "B.vrm")),
            st,
        )
        assertTrue(tx.busy)
        assertTrue("取消只在校验/选择阶段可达(AWAIT 可取消)", tx.cancel())
        val failed = tx.state as XrCharacterTx.State.Failed
        assertEquals(XrCharacterTx.CANCEL_REASON, failed.reason)
        assertFalse("取消后非 busy", tx.busy)
        // 取消恢复:认领释放语义 = 可再次发起(重试 = 重新 activate)
        assertEquals(XrCharacterTx.State.Validated(2L, "card_a.json"), tx.begin("card_a.json", okValidation()))
    }

    @Test
    fun `cancel is rejected once load window is open (preparing)`() {
        val tx = newTx()
        tx.begin("card_a.json", okValidation())
        assertTrue(tx.proceed("A.vrm"))
        assertFalse("装窗口期不可中断(既有 loadGate 语义)", tx.cancel())
        assertTrue("状态不动,装载仍在途", tx.state is XrCharacterTx.State.Preparing)
    }

    // ── 代次与 busy ──────────────────────────────────────────────────────────

    @Test
    fun `generation is monotonic per attempt claim`() {
        val tx = newTx()
        assertEquals(0L, tx.state.generation)
        tx.begin("card_a.json", okValidation())
        assertEquals(1L, tx.state.generation)
        tx.fail("中断")
        tx.begin("card_b.json", okValidation())
        assertEquals("新尝试继续单调(不回 0)", 2L, tx.state.generation)
    }

    @Test
    fun `concurrent activation is rejected busy with zero side effects`() {
        val tx = newTx()
        tx.begin("card_a.json", okValidation())
        val before = tx.state
        // 连发激活:在途期新事务被拒,机器层面零副作用(状态/代次原地不动);
        // 执行体层面 = 共享机先拒(认领先行),被拒者不发生任何 prefs 写动
        assertNull(tx.begin("card_b.json", okValidation()))
        assertEquals(before, tx.state)
        assertTrue(tx.busy)
        // AWAIT 期同样拒绝
        val awaiting = newTx()
        awaiting.begin(
            "card_a.json",
            XrCharacterTx.Validation.MissingModel("缺失.vrm", listOf("A.vrm")),
        )
        assertNull(awaiting.begin("card_b.json", okValidation()))
        assertEquals(
            XrCharacterTx.State.AwaitModelChoice(1L, "card_a.json", "缺失.vrm", listOf("A.vrm")),
            awaiting.state,
        )
    }

    // ── 失败臂状态转移(SAVED 阶段失败臂可复用)─────────────────────────────

    @Test
    fun `saved-phase failure arm releases from validated with reason`() {
        val tx = newTx()
        tx.begin("card_a.json", okValidation())
        assertTrue("校验失败释放/切换链未装配共用 fail 臂", tx.fail("模型切换链未装配"))
        val failed = tx.state as XrCharacterTx.State.Failed
        assertEquals("模型切换链未装配", failed.reason)
        assertEquals("失败臂不换代次(同尝试终止)", 1L, failed.generation)
        assertFalse(tx.busy)
    }

    @Test
    fun `saved-phase failure arm releases from await choice too`() {
        val tx = newTx()
        tx.begin("card_a.json", XrCharacterTx.Validation.MissingBook("缺失书.json"))
        val st = tx.state
        assertTrue("书缺失在 begin 内直接落 Failed(校验门)", st is XrCharacterTx.State.Failed)
        assertEquals(1L, st.generation)
        // 校验失败臂也可由执行体复用 fail() 释放(状态一致)
        val again = newTx()
        again.begin("card_a.json", okValidation())
        assertTrue(again.fail("书缺失"))
        assertTrue(again.state is XrCharacterTx.State.Failed)
    }

    @Test
    fun `pipeline settle failure from preparing lands failed without generation bump`() {
        val tx = newTx()
        tx.begin("card_a.json", okValidation())
        tx.proceed("A.vrm")
        assertTrue(tx.pipelineSettled(mounted = false, reason = "目标模型未装载"))
        val failed = tx.state as XrCharacterTx.State.Failed
        assertEquals("目标模型未装载", failed.reason)
        assertEquals(1L, failed.generation)
        // 失败后可重试(重试 = 重新 begin)
        assertEquals(XrCharacterTx.State.Validated(2L, "card_a.json"), tx.begin("card_a.json", okValidation()))
    }

    @Test
    fun `commit failure from committing lands failed and retry works`() {
        val tx = newTx()
        tx.begin("card_a.json", okValidation())
        tx.proceed(null)
        assertTrue("无模型维度不开装载窗口,直接提交态", tx.pipelineSettled(mounted = true))
        assertTrue(tx.state is XrCharacterTx.State.Committing)
        assertTrue(tx.busy)
        assertTrue(tx.commitFailed("会话重建失败"))
        assertTrue(tx.state is XrCharacterTx.State.Failed)
        assertEquals(XrCharacterTx.State.Validated(2L, "card_a.json"), tx.begin("card_a.json", okValidation()))
    }

    @Test
    fun `full happy path validated preparing committing applied`() {
        val tx = newTx()
        assertEquals(XrCharacterTx.State.Validated(1L, "card_a.json"), tx.begin("card_a.json", okValidation()))
        assertTrue(tx.proceed("A.vrm"))
        assertEquals(XrCharacterTx.State.Preparing(1L, "card_a.json", "A.vrm"), tx.state)
        assertTrue("推进不改代次(代次=尝试)", tx.pipelineSettled(mounted = true))
        assertEquals(XrCharacterTx.State.Committing(1L, "card_a.json"), tx.state)
        assertTrue(tx.committed())
        assertEquals(XrCharacterTx.State.Applied(1L, "card_a.json"), tx.state)
        assertFalse(tx.busy)
        // Applied 稳态可再次发起
        assertEquals(XrCharacterTx.State.Validated(2L, "card_b.json"), tx.begin("card_b.json", okValidation()))
    }

    @Test
    fun `replacement choice only accepts listed candidates`() {
        val tx = newTx()
        tx.begin(
            "card_a.json",
            XrCharacterTx.Validation.MissingModel("缺失.vrm", listOf("A.vrm", "B.vrm")),
        )
        assertFalse("清单外拒绝(替代仅本次生效,不回写绑定)", tx.chooseReplacement("C.vrm"))
        assertEquals("拒绝后状态不动", 1L, tx.state.generation)
        assertTrue(tx.chooseReplacement("B.vrm"))
        assertEquals(
            "选定替代 → PREPARING(仅本次生效)",
            XrCharacterTx.State.Preparing(1L, "card_a.json", "B.vrm"),
            tx.state,
        )
    }

    // ── describe(XrBrainHost state 的 tx 行渲染源)────────────────────────────

    @Test
    fun `describe carries phase generation and target`() {
        val tx = newTx()
        assertEquals("idle gen=0(无人物事务)", tx.describe())
        tx.begin("card_a.json", okValidation())
        assertEquals("validated gen=1 card=card_a.json", tx.describe())
        tx.proceed("A.vrm")
        assertEquals("preparing gen=1 card=card_a.json model=A.vrm", tx.describe())
        val noModel = newTx()
        noModel.begin("card_b.json", okValidation())
        noModel.proceed(null)
        assertEquals("preparing gen=1 card=card_b.json model=-", noModel.describe())
        val awaiting = newTx()
        awaiting.begin(
            "card_a.json",
            XrCharacterTx.Validation.MissingModel("缺失.vrm", listOf("A.vrm", "B.vrm")),
        )
        assertEquals(
            "awaitModel gen=1 card=card_a.json missing=缺失.vrm 候选2个",
            awaiting.describe(),
        )
        tx.pipelineSettled(mounted = true)
        assertEquals("committing gen=1 card=card_a.json", tx.describe())
        tx.committed()
        assertEquals("applied gen=1 card=card_a.json", tx.describe())
        val failed = newTx()
        failed.begin("card_a.json", okValidation())
        failed.fail("书缺失")
        assertEquals("failed gen=1 reason=书缺失", failed.describe())
    }

    // ── 与共享状态机的镜像对拍(SAVED 臂形状)──────────────────────────────────

    @Test
    fun `shared machine saved arm mirrors tx failure arm transitions`() {
        // 认领→SAVED 臂失败→可再认领:与 XrApplyStatusMachine.markFailed(SAVED)
        // 同形状(阶段2 评审#2 收口),tx 机执行体逐臂映射到共享机
        val shared = XrApplyStatusMachine()
        assertTrue(shared.requestSave())
        val sharedGen = shared.current.generation
        assertTrue("SAVED 阶段 markFailed 接受(XrApplyStatus.kt:150-158)", shared.markFailed(sharedGen, "校验失败"))
        assertEquals(ApplyPhase.FAILED, shared.current.phase)
        assertTrue("失败后可重新认领", shared.requestSave())

        val tx = XrCharacterTx()
        tx.begin("card_a.json", okValidation())
        assertTrue(tx.fail("校验失败"))
        assertEquals(
            "tx 机失败臂可复用:Failed 稳态 + 可重新发起",
            XrCharacterTx.State.Validated(2L, "card_a.json"),
            tx.begin("card_a.json", okValidation()),
        )
    }
}
