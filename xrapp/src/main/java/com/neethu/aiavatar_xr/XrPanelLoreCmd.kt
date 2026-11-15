package com.neethu.aiavatar_xr

/**
 * XR_CMD `panel lore` 世界书冒烟族解析与回显正本(分片5;docs/xr-app-feature-
 * port-plan.md §7 阶段3「世界书:导入、列表、全局/卡绑定、开关、删除;正确保持
 * 绑定书优先级和重启恢复」的驱动通道):纯 JVM 零 Android 依赖,[XrPanelLoreCmdTest]
 * 锁定解析/白名单外拒绝/脱敏。与 [XrPanelCtxCmd]/[XrPanelCharCmd] 同款纪律——
 * 解析正本只有本类,回显构造收口在 companion,列表行文本正本在 [listRow]
 * (世界书页手指路径复用同一份口径),用法错误里「收到」的原始片段经
 * [PanelSmokeCmd.echoSafe] 脱敏(粘贴滑手的整段不落 logcat)。
 *
 * 职责切分(三方同口径:PanelSmokeCmd.parse 委托 ↔ 本类 ↔ 测试):
 * - [parse]:lore 段参数(如 "list"/"global 2"/"enable off")→ 命令对象;白名单
 *   外/缺参/序号非正整数一律归 [Usage];
 * - 执行侧在 MainActivity(loreAction 缝:读与写都走 [XrCompanionHost] 书操作
 *   入口,写 = 库落盘 + 会话热应用)与世界书页 [UiPanelLorebookPage](手指操作
 *   同一条缝);`<n>` 目标 = lore list 行序号(1 起,执行时按最新列表序号解析,
 *   不缓存)。
 *
 * 子命令表(白名单正本 [SUBS];`panel lore` 整段由 PanelSmokeCmd.parse 首词
 * 委托进来):
 * ```
 * panel lore list              书列表(名称/条目数/来源徽标/全局·卡绑定标记行)
 * panel lore global <n|null>   设全局书(序号)/清除全局书(null 解绑写法)
 * panel lore bind <n> [卡名]   绑定第 n 本书(不带卡名=当前激活卡)
 * panel lore enable on|off     总开关(持久+热应用)
 * panel lore delete <n>        删除第 n 本书(卡绑定/全局位引用一并清理)
 * panel lore import <名>       导入收件箱同名文件(host 导入缝,先卡后书仲裁)
 * panel lore active            生效书回显(卡绑定>全局受总开关口径)
 * ```
 *
 * [Unbind] 不在冒烟白名单:它是世界书页行内「解绑」按钮的命令对象(页面直接
 * 构造,不经 parse);冒烟侧的解绑写法 = `lore global null`(清全局)/换绑
 * (`lore bind <n>`)。
 */
sealed class XrPanelLoreCmd {

    /** 书列表(读;行文本构造正本 [listRow])。 */
    data object List : XrPanelLoreCmd()

    /**
     * 设全局书([index] = lore list 行序号 1 起;null = 清除全局,即冒烟侧
     * `lore global null` 的「null 解绑写法」)。
     */
    data class Global(val index: Int?) : XrPanelLoreCmd()

    /** 绑定第 [index] 本书([cardName] = 卡文件名或卡名;null = 当前激活卡)。 */
    data class Bind(val index: Int, val cardName: String?) : XrPanelLoreCmd()

    /** 解绑([cardFile] = 卡文件名;null = 当前激活卡;世界书页「解绑」按钮专用)。 */
    data class Unbind(val cardFile: String?) : XrPanelLoreCmd()

    /** 总开关([on] = 开/关;持久+热应用)。 */
    data class Enable(val on: Boolean) : XrPanelLoreCmd()

    /** 删除第 [index] 本书(不可逆;卡绑定/全局位引用一并清理)。 */
    data class Delete(val index: Int) : XrPanelLoreCmd()

    /** 导入收件箱同名文件([fileName] = 收件箱扫描清单里的文件名,原样透传)。 */
    data class Import(val fileName: String) : XrPanelLoreCmd()

    /** 生效书回显(读;卡绑定>全局受总开关,正本 [activeLine])。 */
    data object Active : XrPanelLoreCmd()

    /** 白名单外/参数缺失:拒绝(message=具体原因,回显经 PanelSmokeCmd.usageEcho)。 */
    data class Usage(val message: String) : XrPanelLoreCmd()

    /** 子命令名(执行侧接受回显用;Usage 无名)。 */
    val op: String
        get() = when (this) {
            List -> "list"
            is Global -> "global"
            is Bind -> "bind"
            is Unbind -> "unbind"
            is Enable -> "enable"
            is Delete -> "delete"
            is Import -> "import"
            Active -> "active"
            is Usage -> ""
        }

    /** 世界书页行数据(host 构造;[text] = [listRow] 正本,双标记供行着色)。 */
    data class PageRow(
        val index1: Int,
        val text: String,
        /** 该书当前是全局书。 */
        val global: Boolean,
        /** 该书当前绑定着激活卡。 */
        val boundActive: Boolean,
    )

    /** 生效书快照(lore active 冒烟/页「生效书」行/state lore 行共用;纯基本形态)。 */
    data class ActiveInfo(
        /** 总开关(关 = 不注入,生效书行明示)。 */
        val enabled: Boolean,
        /** 当前激活卡文件名(null = 无激活卡,只看全局)。 */
        val activeCardFile: String?,
        /** 激活卡绑定书(经书库存留校验后;null = 未绑或绑定书已删)。 */
        val boundFile: String?,
        /** 全局书(经书库存留校验后;null = 未设或已删)。 */
        val globalFile: String?,
        /** 生效书文件名(卡绑定 > 全局;null = 无)。 */
        val effectiveFile: String?,
        /** 生效书条目数(无生效书 = 0)。 */
        val effectiveEntries: Int,
    ) {
        /** 生效书来自卡绑定(LorebookLibrary.activeBookFor:绑定书存在即优先)。 */
        val effectiveFromCard: Boolean
            get() = boundFile != null && effectiveFile == boundFile
    }

    companion object {

        /** lore 冒烟子命令白名单正本(PanelSmokeCmd 解析委托与测试对拍;不含页面专用 Unbind)。 */
        val SUBS = setOf("list", "global", "bind", "enable", "delete", "import", "active")

        /** lore 段用法文案正本(PanelSmokeCmd.USAGE 末段引用同源,防两处漂移)。 */
        const val USAGE =
            "lore list | lore global <n|null> | lore bind <n> [卡名] | lore enable on|off | " +
                "lore delete <n> | lore import <名> | lore active"

        /** 列表行的书名截断上限(书文件名来自导入文件,行宽防线;超长截断加省略号)。 */
        const val ROW_NAME_MAX_CHARS = 24

        // ── 解析 ─────────────────────────────────────────────────────────────

        /**
         * 解析 lore 段参数("list"/"global 2"/"global null"/"bind 1 小美"/"enable
         * off");白名单外或参数缺失归 [Usage](永不抛异常/返回 null)。子命令大小写
         * 不敏感;`<n>` 序号解析成正整数(0/负数/非数字拒绝,上界执行时按最新列表
         * 大小回越界 echo),`null` 字面量大小写不敏感,剥引号容错与
         * [XrPanelCtxCmd] 同款。
         */
        fun parse(raw: String): XrPanelLoreCmd {
            val arg = raw.trim()
            val head = arg.substringBefore(' ').trim().lowercase()
            val rest = arg.substringAfter(' ', "").trim()
            return when (head) {
                "list" -> if (rest.isEmpty()) List else Usage("lore list 不带参数($USAGE)")
                "global" -> parseGlobal(rest)
                "bind" -> parseBind(rest)
                "enable" -> parseEnable(rest)
                "delete" -> requiredIndex("delete", rest) { Delete(it) }
                "import" -> parseImport(rest)
                "active" -> if (rest.isEmpty()) Active else Usage("lore active 不带参数($USAGE)")
                else -> Usage("lore: 未知子命令 '${PanelSmokeCmd.echoSafe(arg)}'($USAGE)")
            }
        }

        /** global 解析:`null` 字面量 = 清全局(解绑写法);其余须为正整数序号。 */
        private fun parseGlobal(rest: String): XrPanelLoreCmd {
            val token = stripWrappingQuotes(rest)
            if (token.isEmpty()) return Usage("lore global: 缺 <n|null>($USAGE)")
            if (token.equals("null", ignoreCase = true)) return Global(null)
            val n = token.toIntOrNull()
            if (n == null || n < 1) {
                return Usage("lore global: 序号需为正整数或 null '${PanelSmokeCmd.echoSafe(rest)}'($USAGE)")
            }
            return Global(n)
        }

        /** bind 解析:序号必填(正整数);余段整段 = 卡名(可选,剥引号后空 = 当前激活卡)。 */
        private fun parseBind(rest: String): XrPanelLoreCmd {
            if (rest.isEmpty()) return Usage("lore bind: 缺 <n>($USAGE)")
            val indexToken = rest.substringBefore(' ').trim()
            val n = stripWrappingQuotes(indexToken).toIntOrNull()
            if (n == null || n < 1) {
                return Usage("lore bind: 序号需为正整数 '${PanelSmokeCmd.echoSafe(indexToken)}'($USAGE)")
            }
            val cardPart = stripWrappingQuotes(rest.substringAfter(' ', "").trim())
            return Bind(n, cardPart.ifBlank { null })
        }

        /** enable 解析:on/off 二值(大小写不敏感),其余拒绝。 */
        private fun parseEnable(rest: String): XrPanelLoreCmd = when (rest.lowercase()) {
            "on" -> Enable(true)
            "off" -> Enable(false)
            else -> Usage("lore enable: 需 on 或 off '${PanelSmokeCmd.echoSafe(rest)}'($USAGE)")
        }

        /** import 解析:文件名 = 首个空白后的整段余行(文件名可含空格),剥引号。 */
        private fun parseImport(rest: String): XrPanelLoreCmd {
            val name = stripWrappingQuotes(rest)
            if (name.isEmpty()) return Usage("lore import: 缺 <名>($USAGE)")
            return Import(name)
        }

        /** delete 共用:序号 token 必填且为正整数。 */
        private fun requiredIndex(op: String, rest: String, build: (Int) -> XrPanelLoreCmd): XrPanelLoreCmd {
            val token = stripWrappingQuotes(rest)
            val n = token.toIntOrNull()
            if (n == null || n < 1) return Usage(indexMessage(op, rest))
            return build(n)
        }

        /** 序号参数错误消息(token 经 echoSafe 脱敏;粘贴滑手不落明文)。 */
        private fun indexMessage(op: String, rest: String): String =
            "lore $op: 序号需为正整数 '${PanelSmokeCmd.echoSafe(rest)}'($USAGE)"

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

        // ── 行文本(listRow 正本;世界书页与冒烟共用同一份口径)────────────────

        /**
         * 书列表行:`<序号>. <书名>(N 条,来源徽标) ←全局 ←当前卡绑定`。
         * 书名 = 落盘文件名(全局/绑定操作与 char list「书=」徽标共用的稳定标识,
         * LorebookLibrary.save 消毒产物);来源徽标 = Entry.source 原样
         * (embedded=卡导入自动提取/imported=SAF·收件箱导入,不参与注入)。
         * 双标记按库当前态回填;[index] = 1 起序号(global/bind/delete 的 `<n>`
         * 口径一致)。
         */
        fun listRow(
            index: Int,
            fileName: String,
            entryCount: Int,
            source: String,
            global: Boolean,
            boundActive: Boolean,
        ): String {
            val trimmed = if (fileName.length > ROW_NAME_MAX_CHARS) {
                fileName.take(ROW_NAME_MAX_CHARS) + "…"
            } else {
                fileName
            }
            return "$index. $trimmed($entryCount 条,$source)" +
                (if (global) " ←全局" else "") +
                (if (boundActive) " ←当前卡绑定" else "")
        }

        // ── 回显构造(入参一律已脱敏:自由文本经 PanelSmokeCmd.echoSafe/截断)────

        /**
         * 执行接受回显(list/global/bind/enable/delete/import 七个子命令通用):
         * 读经宿主内存读缝、写经库落盘+会话热应用,同步回显只报「已接受」,完成
         * 结果随异步缝回显到 logcat/lastNotice(与 ctx/save 的异步提交同款口径)。
         */
        fun acceptedEcho(op: String): String =
            "lore $op: 已接受(异步执行,结果随下一条 XR_CMD 日志/state lastNotice 回显)"

        /** lore list 回显(rows=行文本,[listRow] 构造)。 */
        fun listEcho(rows: Collection<String>): String =
            if (rows.isEmpty()) {
                "lore list: 书库为空(世界书页 SAF 导入,或把书 json 放入收件箱后 lore import <名>)"
            } else {
                "lore list: 共 ${rows.size} 本\n" + rows.joinToString("\n")
            }

        /** 序号越界回显(执行时按最新书库大小回;[index] 为数字不涉脱敏)。 */
        fun targetNotFoundEcho(op: String, index: Int, size: Int): String =
            "lore $op: 序号 $index 越界(可用 1..$size;先 lore list 对序)"

        /** bind 显式卡名解析失败回显(token 经 echoSafe 脱敏,卡名是自由文本)。 */
        fun cardNotFoundEcho(token: String): String =
            "lore bind: 卡 '${PanelSmokeCmd.echoSafe(token)}' 不在卡库(char list 对名)"

        /** bind/unbind 未指定卡且无激活卡回显(操作没落任何东西)。 */
        fun cardRequiredEcho(): String =
            "lore: 未指定卡名且当前无激活卡(先 char activate 激活卡,或 lore bind <n> <卡名>)"

        // ── 生效书面(lore active / 页「生效书」行 / state lore 行共用口径)──────

        /**
         * 生效书一行(页与冒烟共用;口径 = [com.neethu.avatarcompanion.card
         * .LorebookLibrary.injectionFor]:总开关关闭 = 不注入;开 = 卡绑定 > 全局)。
         */
        fun activeLine(info: ActiveInfo): String = when {
            !info.enabled -> "总开关关,不注入(lore enable on 开启)"
            info.effectiveFile == null -> "无生效书(卡绑定与全局书均未设置)"
            else -> "生效书=${info.effectiveFile}(${info.effectiveEntries} 条," +
                "来源=${if (info.effectiveFromCard) "卡绑定>全局" else "全局"})"
        }

        /** lore active 回显(activeLine + 卡绑定/全局上下文,对拍用的完整口径)。 */
        fun activeEcho(info: ActiveInfo): String =
            "lore active: ${activeLine(info)}(总开关=${if (info.enabled) "on" else "off"};" +
                "卡绑定=${info.boundFile ?: "无"} 全局=${info.globalFile ?: "无"};" +
                "激活卡=${info.activeCardFile ?: "无"})"

        // ── 写操作完成回显(执行侧 XrCompanionHost 调;applied = 会话热应用与否)──

        /** 热应用结果后缀([applied] = 写后有活会话且已 applyTo 直写)。 */
        fun hotApplySuffix(applied: Boolean): String =
            if (applied) "会话已热应用" else "无会话:已持久化,重启/下次装配恢复"

        /** 总开关完成回显。 */
        fun enabledEcho(on: Boolean, applied: Boolean): String =
            "世界书总开关已${if (on) "开启" else "关闭"}(${hotApplySuffix(applied)})"

        /** 全局书完成回显([file] null = 清除,`lore global null` 的完成形态)。 */
        fun globalEcho(file: String?, applied: Boolean): String =
            if (file == null) "已清除全局书(${hotApplySuffix(applied)})"
            else "已设全局书「$file」(${hotApplySuffix(applied)})"

        /** 绑定完成回显([cardFile] = 实际绑定到的卡文件名)。 */
        fun boundEcho(bookFile: String, cardFile: String, applied: Boolean): String =
            "已绑定「$bookFile」→ 卡「$cardFile」(${hotApplySuffix(applied)})"

        /** 解绑完成回显([prev] = 原绑定书,null = 本就无绑定,零写动)。 */
        fun unboundEcho(cardFile: String, prev: String?, applied: Boolean): String =
            if (prev == null) "卡「$cardFile」本无书绑定"
            else "已解绑卡「$cardFile」(原绑定「$prev」;${hotApplySuffix(applied)})"

        /** 删除完成回显([diskRemoved] = 磁盘文件删除成功;false = 只清了索引引用)。 */
        fun deletedEcho(file: String, diskRemoved: Boolean, applied: Boolean): String =
            "已删除书「$file」(卡绑定/全局位引用一并清理" +
                (if (diskRemoved) "" else ";注意: 磁盘文件已不在,仅清理索引引用") +
                ";${hotApplySuffix(applied)})"
    }
}
