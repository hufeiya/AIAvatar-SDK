package com.neethu.aiavatar_xr

/**
 * XR_CMD `panel ctx` 上下文冒烟族解析与回显正本(分片1;docs/xr-app-feature-
 * port-plan.md §8 冒烟矩阵 ctx 段的驱动通道):纯 JVM 零 Android 依赖,
 * [XrPanelCtxCmdTest] 锁定解析/白名单外拒绝/脱敏。与 [PanelSmokeCmd] 同款纪律
 * ——解析正本只有本类,回显构造收口在 companion,用法错误里「收到」的原始片段
 * 经 [PanelSmokeCmd.echoSafe] 脱敏(粘贴滑手的整段不落 logcat)。
 *
 * 职责切分(三方同口径:PanelSmokeCmd.parse 委托 ↔ 本类 ↔ 测试):
 * - [parse]:ctx 段参数(如 "list"/"switch 3")→ 命令对象;白名单外/缺参一律
 *   归 [Usage];
 * - 执行侧在 MainActivity(contextAction 缝:读走 XrCompanionHost IO 读缝、写走
 *   认领+重建链)与 UiPanelContextPage(手指操作同一条缝);`<n|id>` 的目标解析
 *   正本在 [XrContextRows.resolveTarget](运行时按最新列表序号解析,不缓存)。
 *
 * 子命令表(白名单正本 [SUBS];`panel ctx` 整段由 PanelSmokeCmd.parse 首词
 * 委托进来):
 * ```
 * panel ctx list                上下文列表(id 前缀+消息数+当前标记)
 * panel ctx new                 新建上下文
 * panel ctx switch <n|id>       切换上下文(数字=列表序号 1 起,或完整 id)
 * panel ctx delete <n|id>       删除上下文(Room 行删除不可逆)
 * panel ctx view [条数]         查看当前上下文最近 N 条历史(默认 6,上限 20)
 * ```
 */
sealed class XrPanelCtxCmd {

    /** 上下文列表(读;行文本构造正本 [XrContextRows.listRow])。 */
    data object List : XrPanelCtxCmd()

    /** 新建上下文(写;无会话不认领状态机,重建延迟到下次装配)。 */
    data object New : XrPanelCtxCmd()

    /** 切换上下文(写;[target] = 数字序号 token 或完整 id,解析在执行侧)。 */
    data class Switch(val target: String) : XrPanelCtxCmd()

    /** 删除上下文(写;Room 行删除不可逆,[target] 同 [Switch])。 */
    data class Delete(val target: String) : XrPanelCtxCmd()

    /** 查看当前上下文最近 [count] 条历史(读;role+截断内容)。 */
    data class View(val count: Int) : XrPanelCtxCmd()

    /** 白名单外/参数缺失:拒绝(message=具体原因,回显经 PanelSmokeCmd.usageEcho)。 */
    data class Usage(val message: String) : XrPanelCtxCmd()

    /** 子命令名(执行侧接受回显用;Usage 无名)。 */
    val op: String
        get() = when (this) {
            List -> "list"
            New -> "new"
            is Switch -> "switch"
            is Delete -> "delete"
            is View -> "view"
            is Usage -> ""
        }

    companion object {

        /** ctx 冒烟子命令白名单正本(PanelSmokeCmd 解析委托与测试对拍)。 */
        val SUBS = setOf("list", "new", "switch", "delete", "view")

        /** ctx 段用法文案正本(PanelSmokeCmd.USAGE 末段引用同源,防两处漂移)。 */
        const val USAGE =
            "ctx list | ctx new | ctx switch <n|id> | ctx delete <n|id> | ctx view [条数]"

        // ── 解析 ─────────────────────────────────────────────────────────────

        /**
         * 解析 ctx 段参数("list"/"switch 3"/"view 12");白名单外或参数缺失归
         * [Usage](永不抛异常/返回 null)。子命令大小写不敏感,目标 token 保留
         * 原样(id 大小写敏感),首尾成对引号剥离(与 PanelSmokeCmd 同款容错)。
         */
        fun parse(raw: String): XrPanelCtxCmd {
            val arg = raw.trim()
            val head = arg.substringBefore(' ').trim().lowercase()
            val rest = arg.substringAfter(' ', "").trim()
            return when (head) {
                "list" -> if (rest.isEmpty()) List else Usage("ctx list 不带参数($USAGE)")
                "new" -> if (rest.isEmpty()) New else Usage("ctx new 不带参数($USAGE)")
                "switch" -> targetOrUsage("switch", rest)
                "delete" -> targetOrUsage("delete", rest)
                "view" -> parseView(rest)
                else -> Usage("ctx: 未知子命令 '${PanelSmokeCmd.echoSafe(arg)}'($USAGE)")
            }
        }

        /** switch/delete 共用:目标 token 必填(剥引号后空 = 缺参)。 */
        private fun targetOrUsage(op: String, rest: String): XrPanelCtxCmd {
            val token = stripWrappingQuotes(rest)
            if (token.isEmpty()) return Usage("ctx $op: 缺 <n|id>($USAGE)")
            return if (op == "switch") Switch(token) else Delete(token)
        }

        /** view 解析:不带参 = 默认条数;数字越界/非数字拒绝。 */
        private fun parseView(rest: String): XrPanelCtxCmd {
            if (rest.isEmpty()) return View(XrContextRows.DEFAULT_VIEW_COUNT)
            val n = rest.toIntOrNull()
                ?: return Usage("ctx view: 条数需为整数 '${PanelSmokeCmd.echoSafe(rest)}'($USAGE)")
            if (n < 1 || n > XrContextRows.MAX_VIEW_COUNT) {
                return Usage("ctx view: 条数越界 1..${XrContextRows.MAX_VIEW_COUNT}($USAGE)")
            }
            return View(n)
        }

        /** 剥离首尾成对引号(adb 内外双层引号写法容错,与 PanelSmokeCmd 同款)。 */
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

        // ── 回显构造(入参一律已脱敏:目标 token 经 PanelSmokeCmd.echoSafe)────

        /**
         * 执行接受回显(list/new/switch/delete/view 五个子命令通用):读与写都
         * 经 IO 线程/重建链,同步回显只报「已接受」,完成结果随异步缝回显到
         * logcat/lastNotice(与 panel save 的异步提交同款口径)。
         */
        fun acceptedEcho(op: String): String =
            "ctx $op: 已接受(异步执行,结果随下一条 XR_CMD 日志/state lastNotice 回显)"

        /** ctx list 回显(rows=行文本,构造正本 [XrContextRows.listRow];调用方已构造)。 */
        fun listEcho(rows: Collection<String>): String =
            if (rows.isEmpty()) {
                "ctx list: 暂无上下文(ctx new 新建;首次对话会自动创建)"
            } else {
                "ctx list: 共 ${rows.size} 个\n" + rows.joinToString("\n")
            }

        /** ctx view 回显(lines=行文本,[contextId]=当前上下文 id)。 */
        fun viewEcho(lines: Collection<String>, contextId: String): String =
            if (lines.isEmpty()) {
                "ctx view: 当前上下文 ${XrContextRows.idPrefix(contextId)} 暂无历史消息"
            } else {
                "ctx view: 当前上下文 ${XrContextRows.idPrefix(contextId)} 最近 ${lines.size} 条\n" +
                    lines.joinToString("\n")
            }

        /**
         * `<n|id>` 目标解析失败回显([token] 不回显原文——序号错写/粘贴滑手的
         * 片段经 echoSafe 脱敏,纪律与用法错误回显一致)。
         */
        fun targetNotFoundEcho(op: String, token: String, listSize: Int): String =
            "ctx $op: 目标 '${PanelSmokeCmd.echoSafe(token)}' 未匹配" +
                "(数字=列表序号 1..$listSize,否则须为完整上下文 id)"
    }
}
