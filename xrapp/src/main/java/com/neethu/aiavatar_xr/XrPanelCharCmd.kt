package com.neethu.aiavatar_xr

/**
 * XR_CMD `panel char` 人物冒烟族解析与回显正本(分片3;docs/xr-app-feature-
 * port-plan.md §8 冒烟矩阵 char 段的驱动通道):纯 JVM 零 Android 依赖,
 * [XrPanelCharCmdTest] 锁定解析/白名单外拒绝/脱敏。与 [XrPanelCtxCmd] 同款纪律
 * ——解析正本只有本类,回显构造收口在 companion,列表行文本正本在 [listRow]
 * (分片4 人物页手指路径复用同一份口径),用法错误里「收到」的原始片段经
 * [PanelSmokeCmd.echoSafe] 脱敏(粘贴滑手的整段不落 logcat)。
 *
 * 职责切分(三方同口径:PanelSmokeCmd.parse 委托 ↔ 本类 ↔ 测试):
 * - [parse]:char 段参数(如 "list"/"activate 2")→ 命令对象;白名单外/缺参/
 *   序号非正整数一律归 [Usage];
 * - 执行侧在 MainActivity(charAction 分派缝:activate 走 XrCompanionHost
 *   人物切换事务执行体,deactivate/delete/greeting 直连 SelectCharacter);
 *   `<n>` 目标 = char list 行序号(1 起,执行时按最新列表序号解析,不缓存)。
 *
 * 子命令表(白名单正本 [SUBS];`panel char` 整段由 PanelSmokeCmd.parse 首词
 * 委托进来):
 * ```
 * panel char list              卡列表(名称/激活态/绑定 voice·model·book 徽标行)
 * panel char activate <n>      激活第 n 张卡(=人物切换事务,认领先行)
 * panel char deactivate        取消激活(清卡人设+清历史+书回退全局)
 * panel char delete <n>        删除第 n 张卡(绑定/书绑定引用一并清理)
 * panel char greeting [n]      开场白待选列表 / 选择第 n 条(chooser 列表选择)
 * panel char model [n]         重列缺失模型的替代清单 / 选择第 n 个(仅本次生效)
 * panel char cancel            取消进行中的事务(仅校验/选择阶段可取消)
 * ```
 */
sealed class XrPanelCharCmd {

    /** 卡列表(读;行文本构造正本 [listRow])。 */
    data object List : XrPanelCharCmd()

    /** 激活第 [index] 张卡(写;人物切换事务入口,认领先行/异步推进)。 */
    data class Activate(val index: Int) : XrPanelCharCmd()

    /** 取消激活(写;直连 SelectCharacter,无会话=仅状态翻转)。 */
    data object Deactivate : XrPanelCharCmd()

    /** 删除第 [index] 张卡(写;不可逆,绑定/书绑定引用一并清理)。 */
    data class Delete(val index: Int) : XrPanelCharCmd()

    /** 开场白待选:[index] = chooser 列表序号(1 起);null = 不带参,重列待选。 */
    data class Greeting(val index: Int?) : XrPanelCharCmd()

    /** 缺失模型替代:[index] = 候选清单序号(1 起);null = 不带参,重列候选。 */
    data class Model(val index: Int?) : XrPanelCharCmd()

    /** 取消进行中的人物切换事务(仅校验/选择阶段可达)。 */
    data object Cancel : XrPanelCharCmd()

    /** 白名单外/参数缺失:拒绝(message=具体原因,回显经 PanelSmokeCmd.usageEcho)。 */
    data class Usage(val message: String) : XrPanelCharCmd()

    /** 子命令名(执行侧接受回显用;Usage 无名)。 */
    val op: String
        get() = when (this) {
            List -> "list"
            is Activate -> "activate"
            Deactivate -> "deactivate"
            is Delete -> "delete"
            is Greeting -> "greeting"
            is Model -> "model"
            Cancel -> "cancel"
            is Usage -> ""
        }

    companion object {

        /** char 冒烟子命令白名单正本(PanelSmokeCmd 解析委托与测试对拍)。 */
        val SUBS = setOf("list", "activate", "deactivate", "delete", "greeting", "model", "cancel")

        /** char 段用法文案正本(PanelSmokeCmd.USAGE 末段引用同源,防两处漂移)。 */
        const val USAGE =
            "char list | char activate <n> | char deactivate | char delete <n> | " +
                "char greeting [n] | char model [n] | char cancel"

        /** 列表行的名称截断上限(卡名来自导入文件,行宽防线;超长截断加省略号)。 */
        const val ROW_NAME_MAX_CHARS = 24

        /** 开场白候选回显的单条截断上限(宏展开后的全文太长,列表只示预览)。 */
        const val GREETING_PREVIEW_CHARS = 40

        // ── 解析 ─────────────────────────────────────────────────────────────

        /**
         * 解析 char 段参数("list"/"activate 2"/"greeting");白名单外或参数缺失
         * 归 [Usage](永不抛异常/返回 null)。子命令大小写不敏感;`<n>` 序号解析
         * 成正整数(0/负数/非数字拒绝,上界执行时按最新列表大小回越界 echo),
         * 剥引号容错与 [XrPanelCtxCmd] 同款。
         */
        fun parse(raw: String): XrPanelCharCmd {
            val arg = raw.trim()
            val head = arg.substringBefore(' ').trim().lowercase()
            val rest = arg.substringAfter(' ', "").trim()
            return when (head) {
                "list" -> if (rest.isEmpty()) List else Usage("char list 不带参数($USAGE)")
                "activate" -> requiredIndex("activate", rest) { Activate(it) }
                "deactivate" -> if (rest.isEmpty()) Deactivate else Usage("char deactivate 不带参数($USAGE)")
                "delete" -> requiredIndex("delete", rest) { Delete(it) }
                "greeting" -> optionalIndex("greeting", rest) { Greeting(it) }
                "model" -> optionalIndex("model", rest) { Model(it) }
                "cancel" -> if (rest.isEmpty()) Cancel else Usage("char cancel 不带参数($USAGE)")
                else -> Usage("char: 未知子命令 '${PanelSmokeCmd.echoSafe(arg)}'($USAGE)")
            }
        }

        /** activate/delete 共用:序号 token 必填且为正整数。 */
        private fun requiredIndex(op: String, rest: String, build: (Int) -> XrPanelCharCmd): XrPanelCharCmd {
            val token = stripWrappingQuotes(rest)
            val n = token.toIntOrNull()
            if (n == null || n < 1) return Usage(indexMessage(op, rest))
            return build(n)
        }

        /** greeting/model 共用:不带参 = 重列(null);带参 = 正整数序号。 */
        private fun optionalIndex(op: String, rest: String, build: (Int?) -> XrPanelCharCmd): XrPanelCharCmd {
            if (rest.isEmpty()) return build(null)
            val token = stripWrappingQuotes(rest)
            val n = token.toIntOrNull()
            if (n == null || n < 1) return Usage(indexMessage(op, rest))
            return build(n)
        }

        /** 序号参数错误消息(token 经 echoSafe 脱敏;粘贴滑手不落明文)。 */
        private fun indexMessage(op: String, rest: String): String =
            "char $op: 序号需为正整数 '${PanelSmokeCmd.echoSafe(rest)}'($USAGE)"

        private fun stripWrappingQuotes(s: String): String {
            if (s.length >= 2) {
                val first = s.first()
                val last = s.last()
                if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                    return s.substring(1, s.length - 1)
                }
            }
            return s
        }

        // ── 行文本(listRow 正本;分片4 人物页与冒烟共用同一份口径)────────────

        /**
         * 卡列表行:`<序号>. [激活态] <名称> | 音色=… | 模型=… | 书=…`。
         * 绑定缺席的维度按生效口径回填:音色/书 =「全局」(boundOrGlobal 生效值
         * 落全局),模型 =「无」(不切模型,沿用当前装载)。[index] = 1 起序号
         * (activate/delete 的 `<n>` 口径一致)。
         */
        fun listRow(
            index: Int,
            name: String,
            active: Boolean,
            voice: String?,
            model: String?,
            book: String?,
        ): String {
            val trimmedName = if (name.length > ROW_NAME_MAX_CHARS) {
                name.take(ROW_NAME_MAX_CHARS) + "…"
            } else {
                name
            }
            return "$index. ${if (active) "[激活]" else "[ ]"} $trimmedName" +
                " | 音色=${voice ?: "全局"} | 模型=${model ?: "无"} | 书=${book ?: "全局"}"
        }

        // ── 回显构造(入参一律已脱敏:自由文本经 PanelSmokeCmd.echoSafe/截断)────

        /**
         * 执行接受回显(list/activate/deactivate/delete/greeting/model/cancel
         * 七个子命令通用):activate 走事务链(认领→校验→装载→重建→激活)其余
         * 也可能触库/触会话,同步回显只报「已接受」,完成结果随异步缝回显到
         * logcat/lastNotice(与 ctx/save 的异步提交同款口径)。
         */
        fun acceptedEcho(op: String): String =
            "char $op: 已接受(异步执行,结果随下一条 XR_CMD 日志/state lastNotice 回显)"

        /** char list 回显(rows=行文本,[listRow] 构造)。 */
        fun listEcho(rows: Collection<String>): String =
            if (rows.isEmpty()) {
                "char list: 卡库为空(导入入口归分片4 人物页)"
            } else {
                "char list: 共 ${rows.size} 张\n" + rows.joinToString("\n")
            }

        /** 序号越界回显(执行时按最新列表大小回;[index] 为数字不涉脱敏)。 */
        fun targetNotFoundEcho(op: String, index: Int, size: Int): String =
            "char $op: 序号 $index 越界(可用 1..$size;先 char list 对序)"

        /** 绑定模型缺失 → AWAIT_MODEL_CHOICE 回显(alternatives=knownModels;
         *  入参用 Collection——本类嵌套的 [List] 命令对象会遮蔽 kotlin.List,
         *  与 XrPanelCtxCmd.listEcho 同款规避)。 */
        fun awaitModelEcho(cardName: String, missingModel: String, alternatives: Collection<String>): String {
            val candidates = if (alternatives.isEmpty()) {
                "(无可用模型,只能 char cancel 取消)"
            } else {
                alternatives.mapIndexed { i, f -> "${i + 1}.${f}" }.joinToString(" ")
            }
            return "人物切换: 「$cardName」绑定模型 '$missingModel' 不在可用清单;候选: $candidates;" +
                "char model <n> 选替代(仅本次生效,不回写绑定)或 char cancel 取消"
        }

        /** 激活成功回显([chooserHint] 非空 = 有备选开场白待选,附选择指引)。 */
        fun activatedEcho(cardName: String, modelFile: String?, chooserHint: String?): String =
            buildString {
                append("人物切换: 已激活「$cardName」")
                if (modelFile != null) append("(模型=$modelFile)")
                append(",会话重建生效(卡人设+世界书+清当前历史)")
                if (chooserHint != null) append(";$chooserHint")
            }

        /** 失败回显(reason 由执行体按 kind 构造;是否已还原/零写动随 reason 文案)。 */
        fun failedEcho(op: String, reason: String): String = "char $op 失败: $reason"

        /** 开场白待选列表回显(file=待选卡文件名,choices=宏展开后的候选;
         *  入参用 Collection 规避嵌套 [List] 命令对象的遮蔽,同 awaitModelEcho)。 */
        fun greetingListEcho(file: String, choices: Collection<String>): String =
            if (choices.isEmpty()) {
                "char greeting: 待选卡 '$file' 的开场白清单为空"
            } else {
                "开场白候选 ${choices.size} 条:\n" + choices.mapIndexed { i, g ->
                    "${i + 1}. ${g.take(GREETING_PREVIEW_CHARS)}${if (g.length > GREETING_PREVIEW_CHARS) "…" else ""}"
                }.joinToString("\n") + "\nchar greeting <n> 选择"
            }

        /** 开场白选择完成回显(选择已记入卡绑定,P2-3 口径)。 */
        fun greetingChosenEcho(index1: Int): String = "开场白已选(#$index1),已朗读;选择已记入卡绑定"

        /** 替代模型受理回显(仅本次生效,不回写绑定;装载结果随事务异步回显)。 */
        fun replacementAcceptedEcho(modelFile: String): String =
            "替代模型 '$modelFile' 已受理(仅本次生效,不回写绑定;装载结果随事务链异步回显)"
    }
}
