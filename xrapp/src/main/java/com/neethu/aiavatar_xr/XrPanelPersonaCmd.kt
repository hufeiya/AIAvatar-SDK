package com.neethu.aiavatar_xr

/**
 * XR_CMD `panel liveness|motion|expr` 三族冒烟解析与回显正本(阶段4 分片2;
 * docs/xr-app-feature-port-plan.md §7 阶段4「拟人感、动作表情」冒烟矩阵的驱动
 * 通道):纯 JVM 零 Android 依赖,[XrPanelPersonaCmdTest] 锁定解析/白名单外拒绝/
 * 脱敏。与 [XrPanelLoreCmd]/[XrPanelCtxCmd]/[XrPanelCharCmd] 同款纪律——解析
 * 正本只有本类;动作 id 未命中/歧义的脱敏回显构造正本也在本类 companion(活
 * 执行体 [XrMotionControl] 消费);其余执行侧错误回显(拟人感取值域 Fail
 * reason、expr 手动表情回显)里的原始用户 token 一律经 [PanelSmokeCmd.echoSafe]
 * 脱敏(粘贴滑手的整段不落 logcat;本三族参数无 Key 面,脱敏纪律仍全路径生效)。
 *
 * 职责切分(三方同口径:PanelSmokeCmd.parse 三分支委托 ↔ 本类 ↔ 测试):
 * - [parse]:族名 + 段参数(如 ("liveness","get breath")/("motion","play wave"))
 *   → 命令对象;白名单外/缺参一律归 [Usage],PanelSmokeCmd.parse 把它先映射成
 *   [PanelSmokeCmd.Usage](ctx/char/lore 同款),回显统一走 PanelSmokeCmd.usageEcho;
 * - 执行侧(S3/S5 接线缝):liveness get/set 走 XrCompanionHost 拟人感缝,
 *   motion/expr 两族执行与挥手 one-shot 共用统一前置闸(modelSwitchBusy:初始
 *   加载窗口旗 + pipeline.busyReason 同源缝,MainActivity;**加载窗口内 motion
 *   与 expr 一律拒绝并如实回显**——expr 窗口内落 FaceDriver 会话态但其 morph
 *   写出经桥被窗口闸吞,FaceDriver sent 簿记照记,关窗后 dedup 抑制重写=手动
 *   表情静默丢失,故不落「接受但不生效」的假象);
 * - 全部引擎调用收口主线程(Filament 1.68.3 线程契约,stage3 §8.1 SIGABRT 前科)。
 *
 * 子命令表(白名单正本 [SUBS];`panel liveness|motion|expr` 整段由
 * PanelSmokeCmd.parse 首词委托进来):
 * ```
 * panel liveness get <字段>      读拟人感单字段(七字段白名单=XrLivenessLine.Field)
 * panel liveness set <字段> <值> 写拟人感单字段(值原样透传,执行侧经
 *                                XrLivenessLine.parseValue 解析+clamp,热应用)
 * panel motion list              动作目录(行文本正本 [motionListRow])
 * panel motion play <id>         播一次(loop=false;引擎接管恢复,宿主不手动补)
 * panel motion loop <id>         循环播放(loop=true)
 * panel motion stop              停止当前动作(fade 0.2s 回 idle/rest)
 * panel motion idle <id|null>    设待机(引擎立即起播/热切换/不打断在播);
 *                                `idle null` = 清待机(lore global null 同款
 *                                剥引号+大小写不敏感写法)
 * panel motion state             当前动作状态行(执行体 [XrMotionControl.describe]
 *                                正本,与动作页快照 stateLine 同源)
 * panel expr list                表情词表(行文本正本 [exprListRow];来源=模型词表|已知情绪)
 * panel expr set <名> [权重]     手动表情(权重缺省 1.0,解析 clamp 0~1;
 *                                非有限数 NaN/Infinity 一律拒绝)
 * panel expr clear               清除手动表情(回中性)
 * ```
 *
 * 跨契约注记:
 * - **与旧 play_anim 的双入口防漂移**:XrCommands.play_anim 保持「挂成 idle 循环」
 *   的旧语义不改(契约缺口原样,见其 KDoc);「播一遍归位/循环/停止/设待机」的
 *   新语义一律走本文件 motion 族,**不往 play_anim 回填新语义**。
 * - **手动表情仲裁唯一入口**:expr set/clear 执行 = session.faceDriver
 *   .applyManualExpression/clearManualExpression(EmotionBlender HOLD_NO_RESET,
 *   保持至替换/清除);禁直写 controller.setExpression 绕过仲裁(直写会被
 *   FaceDriver 静音帧 erase);AI 情绪在句子开播时刻经 EmotionChanged 覆盖,
 *   谁后到谁生效,本解析层不介入仲裁。
 * - **liveness 取值域正本**:字段白名单/解析/clamp 全在 [XrLivenessLine](分片1
 *   数值域正本,七字段与 avatar-companion MotionSettings 的 motion_* 七键一一
 *   对应);本层只管 token 位置与缺参,不发明第二套拼写表,也不在解析层 clamp
 *   数值(越界值原样透传,由执行侧 XrLivenessLine.parseValue 统一收口,回显可
 *   附「已钳」事实)。
 * - **动作 id 口径**:XR 侧 assets 相对路径(与 XR 装配挂载/exists 探针/
 *   listAnimations 直通);待机持久键复用手机同名 ai_idle_animation,但 XR 侧
 *   存**带 animations/ 前缀**的路径(与手机端不带前缀的 relativePath 口径差异
 *   两端 sandbox 独立,阶段4 无导入导出,不构成行为冲突;阶段5 若涉该键须按端
 *   内口径转换)。
 * - `<id>` 匹配正本 = 活执行体 [XrMotionControl.resolveId] 私有解析(大小写
 *   不敏感;精确全路径 > 精确文件名(去 .vrma)> 文件名唯一前缀,歧义/未命中
 *   回显候选清单不猜)——本类不持第二套解析(评审修复:此前的全路径前缀正本
 *   零生产调用且与活体语义分叉,已删,防双权威);未命中/歧义的**回显构造**
 *   正本在本类([motionIdNotFoundEcho]/[motionIdAmbiguousEcho],token 经
 *   echoSafe 脱敏),由 XrMotionControl 消费。
 */
sealed class XrPanelPersonaCmd {

    /**
     * liveness 拟人感族(get/set 七字段;字段白名单与值解析正本在
     * [XrLivenessLine],本族只管 token 位置与缺参)。
     */
    sealed class Liveness : XrPanelPersonaCmd() {

        /** get <字段>:读拟人感单字段(执行侧按当前设置回值,Key 无涉)。 */
        data class Get(val field: XrLivenessLine.Field) : Liveness()

        /**
         * set <字段> <值>:写拟人感单字段([value] **原样透传**——执行侧经
         * XrLivenessLine.parseValue(current, field, value) 解析+clamp+拒绝,
         * 取值域/clamp/热应用回显正本都在 XrLivenessLine,本层不预判合法性)。
         */
        data class Set(val field: XrLivenessLine.Field, val value: String) : Liveness()
    }

    /**
     * motion 动作族(目录/播一次/循环/停止/设待机/状态;执行统一前置闸
     * modelSwitchBusy,一次动作宿主不手动补恢复——引擎 handleOneShotCompletion
     * 自行淡入 idle)。
     */
    sealed class Motion : XrPanelPersonaCmd() {

        /** list:动作目录(行文本正本 [motionListRow];XrCommands.listAnimIds 全集)。 */
        data object List : Motion()

        /** play <id>:播一次(loop=false;引擎接管,宿主不手动补恢复)。 */
        data class Play(val id: String) : Motion()

        /** loop <id>:循环播放(loop=true;会话打断会停,与 LLM 手势同一引擎槽)。 */
        data class Loop(val id: String) : Motion()

        /** stop:停止当前动作(fade 0.2s 回 idle/rest)。 */
        data object Stop : Motion()

        /**
         * idle <id|null>:设待机([id] = assets 动作 id;null = `idle null` 清
         * 待机写法——XR 语义=清持久键+立即重挂默认 IDLE_ASSET,不落 rest pose,
         * S3 执行体收口)。引擎立即起播/热切换/不打断在播动作。
         */
        data class SetIdle(val id: String?) : Motion()

        /** state:当前动作状态行(正本=XrMotionControl.describe;执行体与动作页共用)。 */
        data object State : Motion()
    }

    /**
     * expr 表情族(词表/手动表情/清除;执行 = FaceDriver 手动表情通道唯一入口,
     * 加载窗口内拒收——见类 KDoc「执行闸」注记)。
     */
    sealed class Expr : XrPanelPersonaCmd() {

        /** list:表情词表(行文本正本 [exprListRow];来源=模型词表|已知情绪)。 */
        data object List : Expr()

        /**
         * set <名> [权重]:手动表情([name] 原样透传,执行侧按词表大小写不敏感
         * 解析;[weight] = 解析层已拒绝非有限数并 clamp 0~1 的强度,缺省 1.0)。
         */
        data class Set(val name: String, val weight: Float) : Expr()

        /** clear:清除手动表情(回中性)。 */
        data object Clear : Expr()
    }

    /** 白名单外/参数缺失:拒绝(message=具体原因,回显经 PanelSmokeCmd.usageEcho)。 */
    data class Usage(val message: String) : XrPanelPersonaCmd()

    /**
     * 表情词表来源(expr list 行徽标;模型词表=当前模型 morph 词表
     * FaceDriver.availableExpressions,已知情绪=AI 情绪词表 PromptTexts
     * .emotionNames 的 13 名,LLM 情绪 tag 同源)。
     */
    enum class ExprSource(val label: String) {
        /** 当前模型的 morph 词表(模型实有,名字=模型拼写)。 */
        MODEL("模型词表"),

        /** AI 情绪词表(已知情绪;模型无对应 morph 时 FaceDriver 按词表名应用)。 */
        KNOWN("已知情绪"),
    }

    companion object {

        /** 三族冒烟子命令白名单正本(PanelSmokeCmd.SUBS 三个成员的对拍正本)。 */
        val SUBS = setOf("liveness", "motion", "expr")

        /** liveness 段用法文案正本(段内 Usage 消息引用;PanelSmokeCmd.USAGE 总拼引用同源)。 */
        const val LIVENESS_USAGE = "liveness get <字段> | liveness set <字段> <值>"

        /** motion 段用法文案正本(同上)。 */
        const val MOTION_USAGE =
            "motion list | motion play <id> | motion loop <id> | motion stop | " +
                "motion idle <id|null> | motion state"

        /** expr 段用法文案正本(同上)。 */
        const val EXPR_USAGE = "expr list | expr set <名> [权重] | expr clear"

        /** 三族用法总拼(PanelSmokeCmd.USAGE 末段引用同源,防两处漂移)。 */
        const val USAGE = "$LIVENESS_USAGE | $MOTION_USAGE | $EXPR_USAGE"

        // ── 解析(三族正本唯一入口)────────────────────────────────────────────

        /**
         * 解析三族段参数([family] = liveness/motion/expr,大小写不敏感;[rest] =
         * PanelSmokeCmd.parse 剥掉族名后的余段)。白名单外或参数缺失归 [Usage]
         * (永不抛异常/返回 null)。子命令大小写不敏感;id/字段值/表情名等值
         * token 保留原样(匹配大小写不敏感在执行侧 XrMotionControl.resolveId),
         * 首尾成对引号剥离(lore import/lore global null 同款容错)。
         */
        fun parse(family: String, rest: String): XrPanelPersonaCmd = when (family.trim().lowercase()) {
            "liveness" -> parseLiveness(rest)
            "motion" -> parseMotion(rest)
            "expr" -> parseExpr(rest)
            else -> Usage("panel: 未知族 '${PanelSmokeCmd.echoSafe(family)}'($USAGE)")
        }

        /** liveness 族解析:get <字段> / set <字段> <值>(字段白名单=XrLivenessLine)。 */
        private fun parseLiveness(arg: String): XrPanelPersonaCmd {
            val head = arg.substringBefore(' ').trim().lowercase()
            val rest = arg.substringAfter(' ', "").trim()
            return when (head) {
                "get" -> {
                    val field = XrLivenessLine.parseField(rest)
                        ?: return Usage(
                            "liveness get: 字段白名单外 '${PanelSmokeCmd.echoSafe(rest)}'" +
                                "(可用: ${XrLivenessLine.Field.entries.joinToString("/") { it.key }})" +
                                "($LIVENESS_USAGE)")
                    Liveness.Get(field)
                }
                "set" -> {
                    val fieldToken = rest.substringBefore(' ').trim()
                    val field = XrLivenessLine.parseField(fieldToken)
                        ?: return Usage(
                            "liveness set: 字段白名单外 '${PanelSmokeCmd.echoSafe(fieldToken)}'" +
                                "(可用: ${XrLivenessLine.Field.entries.joinToString("/") { it.key }})" +
                                "($LIVENESS_USAGE)")
                    val value = stripWrappingQuotes(rest.substringAfter(' ', "").trim())
                    if (value.isEmpty()) {
                        return Usage("liveness set ${field.key}: 缺 <值>($LIVENESS_USAGE)")
                    }
                    Liveness.Set(field, value)
                }
                else -> Usage("liveness: 未知子命令 '${PanelSmokeCmd.echoSafe(arg)}'($LIVENESS_USAGE)")
            }
        }

        /** motion 族解析:无参子命令不带余段;id 类子命令 id=整段余行(剥引号)。 */
        private fun parseMotion(arg: String): XrPanelPersonaCmd {
            val head = arg.substringBefore(' ').trim().lowercase()
            val rest = arg.substringAfter(' ', "").trim()
            return when (head) {
                "list" -> if (rest.isEmpty()) Motion.List else Usage("motion list 不带参数($MOTION_USAGE)")
                "play" -> requiredId("play", rest) { Motion.Play(it) }
                "loop" -> requiredId("loop", rest) { Motion.Loop(it) }
                "stop" -> if (rest.isEmpty()) Motion.Stop else Usage("motion stop 不带参数($MOTION_USAGE)")
                "idle" -> parseIdle(rest)
                "state" -> if (rest.isEmpty()) Motion.State else Usage("motion state 不带参数($MOTION_USAGE)")
                else -> Usage("motion: 未知子命令 '${PanelSmokeCmd.echoSafe(arg)}'($MOTION_USAGE)")
            }
        }

        /** play/loop 共用:id 必填(剥引号后为空也算缺)。 */
        private fun requiredId(op: String, rest: String, build: (String) -> XrPanelPersonaCmd.Motion): XrPanelPersonaCmd {
            val id = stripWrappingQuotes(rest)
            if (id.isEmpty()) return Usage("motion $op: 缺 <id>($MOTION_USAGE)")
            return build(id)
        }

        /**
         * idle 解析:`null` 字面量 = 清待机(剥引号+大小写不敏感,lore global
         * null 同款);其余 = 整段余行作 assets 动作 id。
         */
        private fun parseIdle(rest: String): XrPanelPersonaCmd {
            val token = stripWrappingQuotes(rest)
            if (token.isEmpty()) return Usage("motion idle: 缺 <id|null>($MOTION_USAGE)")
            if (token.equals("null", ignoreCase = true)) return Motion.SetIdle(null)
            return Motion.SetIdle(token)
        }

        /** expr 族解析:list/clear 无参;set <名> [权重](权重缺省 1.0,clamp 0~1)。 */
        private fun parseExpr(arg: String): XrPanelPersonaCmd {
            val head = arg.substringBefore(' ').trim().lowercase()
            val rest = arg.substringAfter(' ', "").trim()
            return when (head) {
                "list" -> if (rest.isEmpty()) Expr.List else Usage("expr list 不带参数($EXPR_USAGE)")
                "set" -> parseExprSet(rest)
                "clear" -> if (rest.isEmpty()) Expr.Clear else Usage("expr clear 不带参数($EXPR_USAGE)")
                else -> Usage("expr: 未知子命令 '${PanelSmokeCmd.echoSafe(arg)}'($EXPR_USAGE)")
            }
        }

        /** expr set 解析:名=首个空白前 token;权重可选(非数值/非有限数拒绝,clamp 0~1)。 */
        private fun parseExprSet(rest: String): XrPanelPersonaCmd {
            val nameToken = rest.substringBefore(' ').trim()
            val name = stripWrappingQuotes(nameToken)
            if (name.isEmpty()) return Usage("expr set: 缺 <名>($EXPR_USAGE)")
            val weightPart = stripWrappingQuotes(rest.substringAfter(' ', "").trim())
            if (weightPart.isEmpty()) return Expr.Set(name, 1.0f)
            val w = weightPart.toFloatOrNull()
                ?: return Usage("expr set: 权重需为数值 '${PanelSmokeCmd.echoSafe(weightPart)}'($EXPR_USAGE)")
            // 非有限值拒绝(评审修复;与 XrLivenessLine.parseValue 同款纪律):
            // Float.parseFloat 认得 NaN/+NaN/-NaN/Infinity 字面量,而 Float.coerceIn
            // 对 NaN 两向比较皆 false 原样返回——不拒会把 Expr.Set(name, NaN) 直通
            // faceApply→FaceDriver→EmotionBlender,HOLD_NO_RESET 下该 morph 通道
            // 逐帧写 NaN 永久毁掉通道(「不拒会把会话态写成 NaN」同款理由)
            if (!w.isFinite()) {
                return Usage(
                    "expr set: 权重非有限数,已拒绝 '${PanelSmokeCmd.echoSafe(weightPart)}'" +
                        "($EXPR_USAGE)")
            }
            return Expr.Set(name, w.coerceIn(0f, 1f))
        }

        /** 剥离首尾成对引号(adb 内外双层引号写法容错,lore/char 同款)。 */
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

        // ── 行文本(motionListRow/exprListRow 正本;冒烟与动作页共用同一份口径)──

        /**
         * 动作目录行:`<序号>. <id> ←循环中 ←待机`。**id 不截断**——motion 行按
         * id 定位命令目标(lore/char 行按序号定位故可截名),截断会把 copy-able
         * 目标打残;行宽由前缀匹配兜底(输前几个字符+唯一前缀命中)。
         * [index] = 1 起序号(仅供展示对齐,命令目标以 id 为准)。
         */
        fun motionListRow(index: Int, id: String, looping: Boolean, idle: Boolean): String =
            "$index. $id" +
                (if (looping) " ←循环中" else "") +
                (if (idle) " ←待机" else "")

        /**
         * 表情词表行:`<名>(<来源>)`。来源徽标 = [ExprSource].label
         * (模型词表|已知情绪);名不截断(set 按名定位,同 motion 行理由)。
         */
        fun exprListRow(name: String, source: ExprSource): String = "$name(${source.label})"

        // ── 回显构造(自由 token 入参一律经 PanelSmokeCmd.echoSafe 脱敏)────────────
        // 动作状态行不在本类:`panel motion state` 回显与动作页快照 stateLine 共用
        // 活执行体 XrMotionControl.describe 正本(此前本类的「循环=X 待机=Y」版
        // 本零生产调用且与活体格式分叉,已删,防双权威)。

        /** liveness get 回显([value] = 执行侧按当前设置格式化的单字段读回)。 */
        fun livenessGetEcho(field: XrLivenessLine.Field, value: String): String =
            "liveness get ${field.key}: $value"

        /** motion list 回显(rows=[motionListRow] 构造)。 */
        fun motionListEcho(rows: Collection<String>): String =
            if (rows.isEmpty()) {
                "motion list: assets animations/ 目录为空(无动作可放)"
            } else {
                "motion list: 共 ${rows.size} 个\n" + rows.joinToString("\n")
            }

        /**
         * 动作 id 未命中回显(**活执行体消费的正本**:[XrMotionControl] 解析失败
         * 臂经此构造;token 经 echoSafe 脱敏,长粘贴不落 logcat;可用清单=目录
         * 全集原样,顿号分隔——assets 路径含空格,空格连接会把目录拆散)。
         */
        fun motionIdNotFoundEcho(op: String, token: String, available: Collection<String>): String =
            "motion $op: 没有匹配 '${PanelSmokeCmd.echoSafe(token)}' 的动作" +
                "(可用: ${available.joinToString("、").ifBlank { "(assets animations/ 为空)" }};" +
                "先 motion list 对名)"

        /**
         * 动作 id 前缀歧义回显(**活执行体消费的正本**:候选清单原样列出,不猜;
         * token 经 echoSafe 脱敏;顿号分隔同上)。
         */
        fun motionIdAmbiguousEcho(op: String, token: String, candidates: Collection<String>): String =
            "motion $op: 动作 id 前缀 '${PanelSmokeCmd.echoSafe(token)}' 有歧义" +
                "(候选: ${candidates.joinToString("、")};输更长前缀或先 motion list 对名)"

        /** expr list 回显(rows=[exprListRow] 构造)。 */
        fun exprListEcho(rows: Collection<String>): String =
            if (rows.isEmpty()) {
                "expr list: 词表为空(无会话或模型未装配,词表经执行缝注入)"
            } else {
                "expr list: 共 ${rows.size} 项\n" + rows.joinToString("\n")
            }

        // 注:expr 手动表情成功/失败回显与「词表外名字照常 apply」语义正本在
        // XrMotionControl.setExpression(回显里的表情名经 echoSafe 脱敏);执行统一
        // 前置闸拒绝 echo 正本 = XrMotionControl.GATE_MOTION_ECHO/GATE_EXPR_ECHO。
        // 本类不再持第二套(评审修复:原 exprNameNotFoundEcho/busyGateEcho 零生产
        // 调用且预设路径与活体不符——词表外名字不拒绝、闸 echo 文本另有正本,已删)。
    }
}
