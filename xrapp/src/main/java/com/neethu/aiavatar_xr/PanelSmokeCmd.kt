package com.neethu.aiavatar_xr

import com.neethu.avatarcompanion.ai.AiProvider

/**
 * form 五字段白名单(计划 §3「AI 配置」范围表;TTS 独立服务商/引擎等扩展字段
 * 不在本阶段表单,故也不在冒烟白名单)。字段名大小写不敏感(adb 手输容错),
 * [SettingsFormState] 五字段与 [PanelSmokeCmd.FormSet] 写入路径共用此清单。
 */
enum class PanelFormField(val key: String) {
    PROVIDER("provider"),
    MODEL("model"),
    BASE_URL("baseUrl"),
    KEY("key"),
    VOICE("voice");

    companion object {
        /** 字段名解析(大小写不敏感;null=白名单外)。 */
        fun parse(s: String): PanelFormField? =
            entries.firstOrNull { it.key.equals(s.trim(), ignoreCase = true) }
    }
}

/**
 * XR_CMD `panel` 冒烟子命令解析与回显正本(阶段2 分片5,评审意见6「冒烟入口统一
 * 挂既有 panel 子命令,不引入 panel2」;docs/xr-app-feature-port-plan.md §8 冒烟
 * 矩阵的驱动通道):纯 JVM 零 Android 依赖,[PanelSmokeCmdTest] 锁定解析/白名单/
 * 遮罩/中文数字双写法归一。
 *
 * 职责切分(三方同口径:XrCommands 白名单 ↔ 本类 ↔ 测试):
 * - [parse]:整段 panel 参数(如 "page 3"/"form set key sk-x")→ 命令对象;
 *   子命令白名单外/参数缺失一律归 [Usage],回显走 [Companion.usageEcho];
 * - 回显生成器(companion 内):全部冒烟回显文案收口在此——调用方只传**已脱敏**
 *   数据(草稿摘要经 [SettingsFormState.toLogSummary]、单字段 Key 经
 *   [SettingsFormState.maskSecret]),Key 明文不进任何入参、不出现在任何回显/
 *   日志(计划 §6.3);用法错误里「收到」的原始片段经 [Companion.echoSafe]
 *   脱敏(只留首词,值区不落——拼错子命令携带的 Key 也不进 logcat);
 * - 执行侧在 [UiPanel] 冒烟入口(page 切页/form 读写草稿/save 提交/status 快照)
 *   与 MainActivity(probe 探针发起、panelSmoke 装配缝),解析正本只有本类。
 *
 * 子命令表(冒烟白名单正本 [SUBS];open/close/toggle/place/state 五个属阶段0
 * 面板面,不走本类,见 XrCommands.applyPanel 的路由注释):
 * ```
 * panel page <0-3|对话|人物|动作|设置>   页导航(数字/中文双写法归一,越界 clamp)
 * panel form get <字段>                  读设置页草稿单字段(key 恒遮罩)
 * panel form set <字段> <值>             写草稿(不落 prefs,与手指编辑同一条路径)
 * panel save                             触发保存生效链(=「保存并生效」同一提交)
 * panel status                           页签+草稿摘要+applyStatus 单行(Key 遮罩)
 * panel probe                            文件选择器可达性探针(分片2 实现,解析并入本类)
 * panel ctx <list|new|switch|delete|view> 上下文冒烟族(分片1;首词委托 XrPanelCtxCmd)
 * panel char <list|activate|deactivate|delete|greeting|model|cancel>
 *                                        人物冒烟族(分片3;首词委托 XrPanelCharCmd)
 * panel lore <list|global|bind|enable|delete|import|active>
 *                                        世界书冒烟族(阶段3 分片5;首词委托 XrPanelLoreCmd)
 * panel liveness <get <字段>|set <字段> <值>>
 *                                        拟人感冒烟族(阶段4 分片2;首词委托 XrPanelPersonaCmd)
 * panel motion <list|play|loop|stop|idle|state>
 *                                        动作冒烟族(阶段4 分片2;首词委托 XrPanelPersonaCmd)
 * panel expr <list|set|clear>            表情冒烟族(阶段4 分片2;首词委托 XrPanelPersonaCmd)
 * ```
 */
sealed class PanelSmokeCmd {

    /** 页导航([PanelTab] 正本;数字 0-3 与中文标签双写法,越界按 clamp 归一)。 */
    data class Page(val tab: PanelTab) : PanelSmokeCmd()

    /** form get:读设置页草稿单字段(Key 字段执行侧恒经 maskSecret 遮罩)。 */
    data class FormGet(val field: PanelFormField) : PanelSmokeCmd()

    /** form set:写草稿(值原样入稿;执行侧不落 prefs)。 */
    data class FormSet(val field: PanelFormField, val value: String) : PanelSmokeCmd()

    /** save:触发保存生效链(整份草稿 → XrCompanionHost.apply,异步推进)。 */
    data object Save : PanelSmokeCmd()

    /** status:页签 + 草稿摘要 + applyStatus 单行(Key 遮罩)。 */
    data object Status : PanelSmokeCmd()

    /** probe:文件选择器可达性探针(分片2 实现不变;解析并入本类统一收口)。 */
    data object Probe : PanelSmokeCmd()

    /**
     * ctx 上下文冒烟族(分片1):[PanelSmokeCmd.parse] 首词 ctx 委托
     * [XrPanelCtxCmd.parse] 的产物(list/new/switch/delete/view;Usage 已先映射
     * 成 [Usage],不进本壳)。执行侧 MainActivity.contextAction 与上下文子页
     * 同一条缝。
     */
    data class Ctx(val op: XrPanelCtxCmd) : PanelSmokeCmd()

    /**
     * char 人物冒烟族(分片3):[PanelSmokeCmd.parse] 首词 char 委托
     * [XrPanelCharCmd.parse] 的产物(list/activate/deactivate/delete/greeting/
     * model/cancel;Usage 已先映射成 [Usage],不进本壳)。执行侧 MainActivity
     * .charAction 分派:activate 走 XrCompanionHost 人物切换事务执行体,
     * deactivate/delete/greeting 直连 SelectCharacter(分片4 人物页同一条缝)。
     */
    data class Char(val op: XrPanelCharCmd) : PanelSmokeCmd()

    /**
     * lore 世界书冒烟族(阶段3 分片5):[PanelSmokeCmd.parse] 首词 lore 委托
     * [XrPanelLoreCmd.parse] 的产物(list/global/bind/enable/delete/import/
     * active;Usage 已先映射成 [Usage],不进本壳)。执行侧 MainActivity.loreAction
     * 分派:读走书库快照缝,写走 XrCompanionHost 书操作入口(库落盘+会话热应用),
     * import 走 host 导入缝(世界书页同一条缝)。
     */
    data class Lore(val op: XrPanelLoreCmd) : PanelSmokeCmd()

    /**
     * liveness 拟人感冒烟族(阶段4 分片2):[PanelSmokeCmd.parse] 首词 liveness
     * 委托 [XrPanelPersonaCmd.parse] 的产物(get/set;Usage 已先映射成 [Usage],
     * 不进本壳)。字段白名单与值解析正本在 XrLivenessLine(分片1);执行侧走
     * XrCompanionHost 拟人感缝,写 = 持久化 + applyLivenessSettings 热应用
     * (§6.1 ①热应用类,不重建会话、不设 busy 闸,与 lore 操作同款)。
     */
    data class Liveness(val op: XrPanelPersonaCmd.Liveness) : PanelSmokeCmd()

    /**
     * motion 动作冒烟族(阶段4 分片2):首词 motion 委托 [XrPanelPersonaCmd]
     * 的产物(list/play/loop/stop/idle/state;Usage 已先映射)。执行侧 S5 接线:
     * 动作页手指路径与冒烟同一条执行面,统一前置闸 modelSwitchBusy,一次动作
     * 引擎接管宿主不手动补恢复;旧 play_anim 保持挂 idle 旧语义,新语义一律走
     * 本族(双入口防漂移,见 XrPanelPersonaCmd KDoc)。
     */
    data class Motion(val op: XrPanelPersonaCmd.Motion) : PanelSmokeCmd()

    /**
     * expr 表情冒烟族(阶段4 分片2):首词 expr 委托 [XrPanelPersonaCmd] 的产物
     * (list/set/clear;Usage 已先映射)。执行侧 = session.faceDriver
     * .applyManualExpression/clearManualExpression 唯一入口(手动表情仲裁,
     * 禁直写 controller.setExpression 绕过);加载窗口内拒收并如实回显。
     */
    data class Expr(val op: XrPanelPersonaCmd.Expr) : PanelSmokeCmd()

    /** 白名单外/参数缺失:拒绝(message=具体原因,回显经 [Companion.usageEcho])。 */
    data class Usage(val message: String) : PanelSmokeCmd()

    companion object {

        /** 冒烟子命令白名单正本(XrCommands 路由与测试对拍;不含阶段0 五个子命令)。 */
        val SUBS = setOf("page", "form", "save", "status", "probe", "ctx", "char", "lore", "liveness", "motion", "expr")

        /** 词切分([echoSafe] 数词用;连续空白合一)。 */
        private val whitespace = Regex("\\s+")

        /**
         * panel 全部子命令的一段文案(help 与白名单外拒绝回显同源引用,与
         * XrCommands.printHelp/PanelSmokeCmdTest 三方同口径,防止两处漂移)。
         */
        const val PANEL_SUBS_TEXT =
            "open/close/toggle/place/state/page/form/save/status/probe/ctx/char/lore/" +
                "liveness/motion/expr"

        /** 冒烟子命令用法文案正本(白名单外拒绝回显的正文;测试锁定)。 */
        const val USAGE =
            "用法 panel page <0-3|对话|人物|动作|设置> | " +
                "form get <provider|model|baseUrl|key|voice> | " +
                "form set <字段> <值> | save | status | probe | " +
                XrPanelCtxCmd.USAGE + " | " + XrPanelCharCmd.USAGE + " | " +
                XrPanelLoreCmd.USAGE + " | " + XrPanelPersonaCmd.USAGE

        /**
         * 用法错误回显的 token 遮罩阈值:首个词 ≥ 此长度视为形似密钥(Key/粘贴
         * 滑手的整段),内容不回显只报长度——拼错的结构词(子命令/字段名)远短
         * 于此,真实 Key(sk-/ark- 前缀,几十字符)远长于此。
         */
        const val USAGE_ECHO_MASK_LEN = 12

        /**
         * 用法错误回显里「收到」片段的脱敏正本(计划 §6.3「Key 不写日志」的错误
         * 路径收口;此前只有拼对的 form set 回显设防,拼错子命令的错误回显把
         * 原始余段整段落 logcat——`panel frm set key sk-…` 落 XrCommands 用法错、
         * `panel page set key sk-…` 落 page 校验错,「六把 Key 明文零命中」的验收
         * 只在子命令拼对时成立)。规则:只回显**首个词**(应为子命令/字段名等
         * 结构词,排障保留),值区(余段)一律不落;首词自身 ≥[USAGE_ECHO_MASK_LEN]
         * 字符时视为形似密钥,只报长度不回显内容(`panel <KEY>` 单 token 形态)。
         */
        fun echoSafe(raw: String): String {
            val t = raw.trim()
            if (t.isEmpty()) return "(空)"
            val words = t.split(whitespace)
            val head = words.first()
            val headEcho =
                if (head.length >= USAGE_ECHO_MASK_LEN) "«长${head.length}字符不回显»" else head
            return if (words.size == 1) headEcho else "$headEcho …(共${words.size}词,余段不回显)"
        }

        // ── 解析 ─────────────────────────────────────────────────────────────

        /**
         * 解析整段 panel 参数("page 3"/"form set key sk-x"/"save");白名单外或
         * 参数缺失归 [Usage](永不抛异常/返回 null)。首词大小写不敏感,**值部分
         * 保留原样**(form set 的 Key/模型名大小写敏感,不折小写),首尾成对引号
         * 剥离(与 XrCommands.stripWrappingQuotes 同款容错,adb 内外双层引号写法)。
         */
        fun parse(raw: String): PanelSmokeCmd {
            val arg = raw.trim()
            // substringBefore 缺省值=整串(substringAfter 缺省值="");无参子命令
            // ("save")的 head 必须落在 "save" 而非空串
            val head = arg.substringBefore(' ').trim().lowercase()
            val rest = arg.substringAfter(' ', "").trim()
            return when (head) {
                "page" -> parsePage(rest)
                "form" -> parseForm(rest)
                "save" -> if (rest.isEmpty()) Save else Usage("save 不带参数")
                "status" -> if (rest.isEmpty()) Status else Usage("status 不带参数")
                "probe" -> if (rest.isEmpty()) Probe else Usage("probe 不带参数")
                // ctx 上下文冒烟族(分片1):整段余行委托 XrPanelCtxCmd,Usage 先映射
                "ctx" -> when (val c = XrPanelCtxCmd.parse(rest)) {
                    is XrPanelCtxCmd.Usage -> Usage(c.message)
                    else -> Ctx(c)
                }
                // char 人物冒烟族(分片3):整段余行委托 XrPanelCharCmd,Usage 先映射
                "char" -> when (val c = XrPanelCharCmd.parse(rest)) {
                    is XrPanelCharCmd.Usage -> Usage(c.message)
                    else -> Char(c)
                }
                // lore 世界书冒烟族(阶段3 分片5):整段余行委托 XrPanelLoreCmd,Usage 先映射
                "lore" -> when (val c = XrPanelLoreCmd.parse(rest)) {
                    is XrPanelLoreCmd.Usage -> Usage(c.message)
                    else -> Lore(c)
                }
                // liveness/motion/expr 三族(阶段4 分片2):整段余行连同族名委托
                // XrPanelPersonaCmd.parse,Usage 先映射(ctx/char/lore 同款)
                "liveness" -> mapPersona(XrPanelPersonaCmd.parse("liveness", rest))
                "motion" -> mapPersona(XrPanelPersonaCmd.parse("motion", rest))
                "expr" -> mapPersona(XrPanelPersonaCmd.parse("expr", rest))
                else -> Usage("未知子命令 '${echoSafe(arg)}'")
            }
        }

        /** persona 三族产物映射(Usage 先映射成 [Usage];族壳按嵌套族分派)。 */
        private fun mapPersona(cmd: XrPanelPersonaCmd): PanelSmokeCmd = when (cmd) {
            is XrPanelPersonaCmd.Usage -> Usage(cmd.message)
            is XrPanelPersonaCmd.Liveness -> Liveness(cmd)
            is XrPanelPersonaCmd.Motion -> Motion(cmd)
            is XrPanelPersonaCmd.Expr -> Expr(cmd)
        }

        /** page 解析:数字(任意整数,越界 clamp 归一)或中文标签(精确/唯一前缀)。 */
        private fun parsePage(rest: String): PanelSmokeCmd {
            val v = rest.trim()
            if (v.isEmpty()) return Usage("page: 缺页码/页签($USAGE)")
            v.toIntOrNull()?.let { return Page(PanelTab.byIndexClamped(it)) }
            PanelTab.ORDER.firstOrNull { it.label == v }?.let { return Page(it) }
            val prefixed = PanelTab.ORDER.filter { it.label.startsWith(v) }
            return prefixed.singleOrNull()?.let { Page(it) }
                ?: Usage("page: 页码/页签不合法 '${echoSafe(v)}'($USAGE)")
        }

        /** form 解析:get <字段> / set <字段> <值>(值=首个空白后的整段余行)。 */
        private fun parseForm(rest: String): PanelSmokeCmd {
            val op = rest.substringBefore(' ').trim().lowercase()
            val fieldPart = rest.substringAfter(' ', "").trim()
            return when (op) {
                "get" -> {
                    val f = PanelFormField.parse(fieldPart)
                        ?: return Usage("form get: 字段白名单外 '${echoSafe(fieldPart)}'" +
                            "(可用: ${PanelFormField.entries.joinToString("/") { it.key }})")
                    FormGet(f)
                }
                "set" -> {
                    val fieldToken = fieldPart.substringBefore(' ').trim()
                    val f = PanelFormField.parse(fieldToken)
                        ?: return Usage("form set: 字段白名单外 '${echoSafe(fieldToken)}'" +
                            "(可用: ${PanelFormField.entries.joinToString("/") { it.key }})")
                    val value = stripWrappingQuotes(fieldPart.substringAfter(' ', "").trim())
                    if (value.isEmpty()) return Usage("form set ${f.key}: 缺 <值>($USAGE)")
                    FormSet(f, value)
                }
                else -> Usage("form: 用法 form get|set <字段> [值]($USAGE)")
            }
        }

        /** 剥离首尾成对引号(adb 内外双层引号写法容错,与 XrCommands 同款)。 */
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

        // ── 写入值归一(执行侧 UiPanel 用;纯函数测试直打)────────────────────

        /**
         * provider 写入值解析:枚举名(大小写不敏感)或中文标签精确对拍;null=不合法
         * (回显走 [formSetBadValueEcho],不回显原值)。
         */
        fun parseProvider(value: String): AiProvider? {
            val v = value.trim()
            return AiProvider.entries.firstOrNull { it.name.equals(v, true) || it.label == v }
        }

        /** provider 写入值不合法时的可选值文案(枚举名+中文标签)。 */
        fun providerChoices(): String =
            AiProvider.entries.joinToString("/") { "${it.name}(${it.label})" }

        /**
         * voice 写入值归一:留空别名(空串/留空/默认/default)→ "";其余原样——
         * 存储口径=完整引用或服务商短名(AiChatPrefs.voice 正本),解析在
         * orchestrator facade resolveVoice,冒烟侧不改写。
         */
        fun normalizeVoiceValue(value: String): String {
            val v = value.trim()
            return if (v.isEmpty() || v == "留空" || v == "默认" || v.equals("default", true)) "" else v
        }

        // ── 回显构造(分片5 收口:入参一律已脱敏,Key 明文不得进任何入参)──────

        /** 用法错误回显(message=parse 给出的具体原因;正文=USAGE 正本)。 */
        fun usageEcho(message: String): String = "用法错误:$message;$USAGE"

        /** page 导航回显(describe=执行后的 UiPanel.describe() 状态行)。 */
        fun pageEcho(tab: PanelTab, describe: String): String =
            "page: 已切到「${tab.label}」(id=${tab.name});$describe"

        /** form get 回显(value=草稿单字段读回;key 字段调用方已按 maskSecret 遮罩)。 */
        fun formGetEcho(field: PanelFormField, value: String): String =
            "form get ${field.key}: $value"

        /** form set 回显(summary=写入后的 SettingsFormState.toLogSummary(),Key 遮罩)。 */
        fun formSetEcho(field: PanelFormField, summary: String): String =
            "form set ${field.key} 已写入草稿(未落 prefs);$summary"

        /** form set 值不合法回显(choices=可选值清单;不回显原值,写入值可能是 Key)。 */
        fun formSetBadValueEcho(field: PanelFormField, choices: String): String =
            "form set ${field.key}: 值不合法;可用: $choices"

        /** 冒烟子命令暂不可用回显(op=子命令名,why=原因,如 View 树未就绪)。 */
        fun unavailableEcho(op: String, why: String): String = "$op: $why"

        /** save 回显(summary=提交草稿的 toLogSummary,Key 遮罩;结果随 applyStatus 回推)。 */
        fun saveEcho(summary: String): String =
            "save: 已提交保存生效链(整份草稿→XrCompanionHost.apply,异步推进," +
                "状态随 applyStatus 回推、panel status 可查);$summary"

        /** status 回显(describe=UiPanel 状态行;draft=草稿摘要;apply=applyStatus 单行)。 */
        fun statusEcho(describe: String, draft: String, apply: String): String =
            "status: $describe | 草稿 $draft | apply ${apply.ifBlank { "-" }}"

        /** probe 回显(state=探针 describeState 快照;发起事实与取证口径同分片2)。 */
        fun probeEcho(state: String): String =
            "probe: 探针已发起(ACTION_OPEN_DOCUMENT */*);头显端看选择器是否弹出," +
                "返回后结果见 logcat PANEL-PICKER 与 panel state。当前: $state"

        /** 未装配类回显(what=主体名,如「面板」「探针」)。 */
        fun notReadyEcho(what: String): String = "${what}未装配(XR_UI_PANEL 关?)"
    }
}
