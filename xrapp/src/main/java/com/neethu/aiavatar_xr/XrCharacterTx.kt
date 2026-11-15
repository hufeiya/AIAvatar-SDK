package com.neethu.aiavatar_xr

import java.util.concurrent.atomic.AtomicReference

/**
 * 人物切换事务状态机(分片3,决策/执行分离同 [XrModelSwitcher]/[XrApplyStatusMachine]
 * 模式:**纯 JVM**,只裁决「人物切换事务走到哪一步」,不触卡库/书库/会话/pipeline
 * ——宿主执行体([XrCompanionHost.activateCharacter] 族)现读各库装配校验输入,
 * 按本机的状态推进执行动作;[XrCharacterTxTest] 锁定转移表。
 *
 * 「卡 ≠ 模型实体」语义落点:激活一张卡 = 一笔整体事务(卡人设/世界书/音色/
 * 模型/清历史五维一起换),卡的绑定模型只是其中**一个维度**——绑定模型缺失
 * 不否决事务,进 [State.AwaitModelChoice] 由用户选替代(**仅本次生效,不回写
 * 绑定**,绑定的正本语义=隐式记忆,只在用户真的改配置时写);取消也只在
 * 校验/选择阶段可达,模型装载窗口一旦开启就按既有 loadGate 语义不可中断。
 *
 * 状态(代次=尝试,认领时 +1;单尝试内推进不改代次,与 [XrModelSwitcher]
 * 「每次尝试一个代次」同口径):
 * - [State.Idle]:稳态,无事务;
 * - [State.Validated]:校验通过(卡可解析/绑定模型∈knownModels/绑定书∈书库;
 *   音色空绑定=沿用全局,不算失败),可直接推进 PREPARING;
 * - [State.AwaitModelChoice]:绑定模型缺失,待用户选替代或取消;
 * - [State.Preparing]:模型切换在途(pipeline 装载窗口;targetModel=null=卡无
 *   模型维度,执行体直接推进 COMMITTING,不开装载窗口);
 * - [State.Committing]:rebuild+activate 提交中(共享状态机此段 SAVED→APPLYING);
 * - [State.Applied]/[State.Failed]:稳态终态(重试=重新发起,认领重新走)。
 *
 * 与共享状态机的耦合(执行体职责):本机 **begin 之前**执行体必先
 * `requestApplySave` 认领(评审#1 认领先行——busy 拒绝发生在任何 prefs 写动
 * 之前);本机所有「认领后、装载/提交前」的失败(校验失败/取消/切换链未装配/
 * pipeline 收口失败)执行体一律映射到共享机的 SAVED 阶段失败臂
 * (`markApplyFailed`,[XrApplyStatusMachine.markFailed] 已扩为接受 SAVED),
 * 全链任何认领后的失败都有推进出口,不楔死。
 */
class XrCharacterTx {

    /** 状态快照(不可变;[generation] = 尝换代次,认领时 +1)。 */
    sealed class State {
        abstract val generation: Long

        /** 稳态:无事务在途(初始态 gen=0)。 */
        data class Idle(override val generation: Long) : State()

        /** 校验通过:[fileName] = 目标卡文件名(激活实体;模型维度由执行体装配)。 */
        data class Validated(override val generation: Long, val fileName: String) : State()

        /**
         * 绑定模型缺失,待选择:[missingModel] = 缺失的绑定模型名,
         * [alternatives] = 替代清单(=knownModels,选择仅本次生效不回写绑定)。
         */
        data class AwaitModelChoice(
            override val generation: Long,
            val fileName: String,
            val missingModel: String,
            val alternatives: List<String>,
        ) : State()

        /** 模型装载在途([targetModel] = 本次要切的模型文件名,null=无模型维度)。 */
        data class Preparing(
            override val generation: Long,
            val fileName: String,
            val targetModel: String?,
        ) : State()

        /** 提交中(voice 持久 → rebuild → activate)。 */
        data class Committing(override val generation: Long, val fileName: String) : State()

        /** 稳态:已生效(activate 已落,卡人设/书/清历史/开场白全链完成)。 */
        data class Applied(override val generation: Long, val fileName: String) : State()

        /** 稳态:失败/取消([reason] 携带原因;重试 = 重新 activate)。 */
        data class Failed(override val generation: Long, val reason: String) : State()
    }

    /**
     * 校验裁决(纯规则,[validate] 产出;执行体据此 [begin])。校验顺序 =
     * 卡 → 书 → 模型:**不可恢复臂(卡/书)先于可恢复臂(模型)**——否则可能
     * 给出模型替代选择后、提交前才撞上书缺失的硬失败。
     */
    sealed class Validation {
        /** 全部通过(音色空绑定不进裁决:那是「沿用全局」的解析臂,不是失败)。 */
        data object Ok : Validation()

        /** 绑定模型缺失 → [State.AwaitModelChoice]([alternatives] = knownModels 全集)。 */
        data class MissingModel(val model: String, val alternatives: List<String>) : Validation()

        /** 绑定书不在书库 → 失败臂(书无替代机制,只能导入或换绑定)。 */
        data class MissingBook(val book: String) : Validation()

        /** 卡不可解析(不在卡库/文件损坏)→ 失败臂。 */
        data object CardUnresolvable : Validation()
    }

    private val stateRef = AtomicReference<State>(State.Idle(0L))

    /** 当前状态快照(观测/describe 用)。 */
    val state: State get() = stateRef.get()

    /** 事务是否在途(此间新事务一律 busy 拒绝)。 */
    val busy: Boolean
        get() = state is State.Validated || state is State.AwaitModelChoice ||
            state is State.Preparing || state is State.Committing

    /**
     * 绑定音色解析(校验门第四臂「音色空=沿用全局」;AiChatPrefs.voice 口径:
     * 存储值为完整引用或服务商短名,空/空白 = 不绑定,沿用全局音色)。
     * 返回 null = 无音色维度(执行体不写 prefs);非空 = 本事务按它落盘。
     */
    fun resolveBoundVoice(boundVoice: String?): String? =
        boundVoice?.trim()?.takeIf { it.isNotBlank() }

    /**
     * 校验(纯函数;执行体现读卡库/绑定表/书库/knownModels 善意喂入):
     * - 卡可解析([entryResolved];activate 按序号解析天然成立,留作通用门);
     * - 绑定模型([boundModel],空=无该维度)∈ [knownModels](assets vrms 全集);
     * - 绑定书([boundBook],空=无)∈ [knownBooks](书库文件名全集)。
     */
    fun validate(
        entryResolved: Boolean,
        boundModel: String?,
        knownModels: Collection<String>,
        boundBook: String?,
        knownBooks: Collection<String>,
    ): Validation = when {
        !entryResolved -> Validation.CardUnresolvable
        boundBook != null && boundBook !in knownBooks -> Validation.MissingBook(boundBook)
        boundModel != null && boundModel !in knownModels ->
            Validation.MissingModel(boundModel, knownModels.filter { it.isNotBlank() }.sorted())
        else -> Validation.Ok
    }

    /**
     * 发起事务(认领一次新尝试,代次 +1):Idle/Applied/Failed 才接受;
     * 在途(busy)= null 拒绝(状态与代次原地不动,零副作用)。校验产物决定落点:
     * Ok → [State.Validated];MissingModel → [State.AwaitModelChoice];
     * MissingBook/CardUnresolvable → [State.Failed](执行体随之走共享机 SAVED 失败臂)。
     *
     * @return 落定后的新状态(AWAIT 臂的候选清单随状态交给执行体回显);null=busy。
     */
    fun begin(fileName: String, validation: Validation): State? = casState { cur ->
        if (cur.busyState()) {
            null
        } else {
            when (validation) {
                is Validation.Ok -> State.Validated(cur.generation + 1, fileName)
                is Validation.MissingModel -> State.AwaitModelChoice(
                    cur.generation + 1, fileName, validation.model, validation.alternatives)
                is Validation.MissingBook -> State.Failed(
                    cur.generation + 1, "绑定书缺失: ${validation.book}(书库无此文件;先导入或换绑定)")
                is Validation.CardUnresolvable -> State.Failed(
                    cur.generation + 1, "卡不可解析(不在卡库或文件损坏)")
            }
        }
    }

    /** 校验通过 → PREPARING([targetModel] = 本次要切的模型文件名,null=无模型维度)。 */
    fun proceed(targetModel: String?): Boolean = cas { cur ->
        if (cur is State.Validated) State.Preparing(cur.generation, cur.fileName, targetModel)
        else null
    }

    /**
     * 替代模型选择(AWAIT → PREPARING;仅本次生效,不回写绑定):[modelFile]
     * 必须在替代清单内(清单=knownModels,天然合法);清单外/非 AWAIT = 拒绝。
     */
    fun chooseReplacement(modelFile: String): Boolean = cas { cur ->
        if (cur is State.AwaitModelChoice && modelFile in cur.alternatives) {
            State.Preparing(cur.generation, cur.fileName, modelFile)
        } else {
            null
        }
    }

    /**
     * 取消(仅校验/选择阶段可达,方案「装窗口期不可中断」如实为既有 loadGate
     * 语义:PREPARING 起装载窗口已开,取消被拒):→ [State.Failed](reason=
     * [CANCEL_REASON]),执行体据此走共享机 SAVED 失败臂释放认领。
     */
    fun cancel(): Boolean = fail(CANCEL_REASON)

    /**
     * 认领后、装载/提交前的失败臂(校验失败释放、切换链未装配、取消共用;
     * = 共享机 SAVED 阶段失败臂的 tx 侧镜像,测试口径「SAVED 阶段失败臂可复用」):
     * Validated/Await → [State.Failed](同代次,本尝试终止)。
     */
    fun fail(reason: String): Boolean = cas { cur ->
        when (cur) {
            is State.Validated, is State.AwaitModelChoice -> State.Failed(cur.generation, reason)
            else -> null
        }
    }

    /**
     * 模型装载收尾(执行体观察 pipeline 状态机 busy 清零后推进):mounted=true →
     * [State.Committing];false → [State.Failed](装载失败,恢复臂已由分片2
     * pipeline 承担;voice 尚未写,零还原)。
     */
    fun pipelineSettled(mounted: Boolean, reason: String? = null): Boolean = cas { cur ->
        when {
            cur is State.Preparing && mounted -> State.Committing(cur.generation, cur.fileName)
            cur is State.Preparing && !mounted ->
                State.Failed(cur.generation, reason ?: "模型切换失败")
            else -> null
        }
    }

    /** 提交失败(rebuild 失败 outcome;执行体已按 pre-tx 快照还原):→ [State.Failed]。 */
    fun commitFailed(reason: String): Boolean = cas { cur ->
        if (cur is State.Committing) State.Failed(cur.generation, reason) else null
    }

    /** 提交成功(activate 全链完成):→ [State.Applied]。 */
    fun committed(): Boolean = cas { cur ->
        if (cur is State.Committing) State.Applied(cur.generation, cur.fileName) else null
    }

    /**
     * busy 拒绝回显(执行体防御臂文案正本;正常接线时共享状态机先于本机拒绝,
     * 本机 busy 且共享机空闲 = 接线错误,防御臂释放共享认领并如实回显)。
     */
    fun busyRejectMessage(): String = when (state) {
        is State.AwaitModelChoice ->
            "人物切换被拒:上一笔事务待选模型(char model <n> 选择或 char cancel 取消)"
        is State.Preparing ->
            "人物切换被拒:上一笔事务模型装载中(窗口期不可中断),稍后再试"
        is State.Committing ->
            "人物切换被拒:上一笔事务提交中,稍后再试"
        else -> "人物切换被拒:上一笔事务仍在进行中,稍后再试"
    }

    /** 单行 describe(XrBrainHost.describeState 的 tx 行渲染源;phase/gen/target)。 */
    fun describe(): String = when (val st = state) {
        is State.Idle -> "idle gen=${st.generation}(无人物事务)"
        is State.Validated -> "validated gen=${st.generation} card=${st.fileName}"
        is State.AwaitModelChoice ->
            "awaitModel gen=${st.generation} card=${st.fileName} " +
                "missing=${st.missingModel} 候选${st.alternatives.size}个"
        is State.Preparing ->
            "preparing gen=${st.generation} card=${st.fileName} model=${st.targetModel ?: "-"}"
        is State.Committing -> "committing gen=${st.generation} card=${st.fileName}"
        is State.Applied -> "applied gen=${st.generation} card=${st.fileName}"
        is State.Failed -> "failed gen=${st.generation} reason=${st.reason}"
    }

    /** CAS 推进:[next] 返回 null = 拒绝(状态不动);竞争自旋重试。 */
    private inline fun cas(next: (State) -> State?): Boolean {
        while (true) {
            val cur = stateRef.get()
            val nxt = next(cur) ?: return false
            if (stateRef.compareAndSet(cur, nxt)) return true
        }
    }

    /** [cas] 的带返回值版([begin] 需把落定状态交给执行体回显)。 */
    private inline fun casState(next: (State) -> State?): State? {
        while (true) {
            val cur = stateRef.get()
            val nxt = next(cur) ?: return null
            if (stateRef.compareAndSet(cur, nxt)) return nxt
        }
    }

    private fun State.busyState(): Boolean = when (this) {
        is State.Validated, is State.AwaitModelChoice, is State.Preparing, is State.Committing -> true
        else -> false
    }

    companion object {
        /** 取消臂的失败原因正本(执行体 markApplyFailed 与回显同源引用)。 */
        const val CANCEL_REASON = "人物切换已取消(校验/选择阶段;未写任何配置)"
    }
}
