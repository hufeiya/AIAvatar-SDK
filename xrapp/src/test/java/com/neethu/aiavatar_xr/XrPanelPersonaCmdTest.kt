package com.neethu.aiavatar_xr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * panel liveness/motion/expr 三族冒烟解析与回显锁(阶段4 分片2,XrPanelPersonaCmd.kt):
 * liveness 字段白名单(XrLivenessLine 七字段正本对拍,本层不另造拼写表)/缺值
 * 拒绝、motion 无参子命令不带余段/idle null 清待机写法/动作 id 脱敏回显构造
 * (活执行体 XrMotionControl.resolveId 的行为锁在 XrMotionControlTest——本类
 * 不锁第二套解析,防双权威假信心)、expr set 权重缺省与 clamp 0~1 与非有限数
 * (NaN/Infinity)拒绝、全部 Usage 路径 message 含 echoSafe 形态(余段不回显)。
 * 纯 JVM,零 Android 依赖。
 */
class XrPanelPersonaCmdTest {

    private fun assertIsUsage(cmd: XrPanelPersonaCmd): XrPanelPersonaCmd.Usage {
        assertTrue("期望 Usage,实得 $cmd", cmd is XrPanelPersonaCmd.Usage)
        return cmd as XrPanelPersonaCmd.Usage
    }

    private fun assertIsUsage(msg: String, cmd: XrPanelPersonaCmd): XrPanelPersonaCmd.Usage {
        assertTrue("$msg(期望 Usage,实得 $cmd)", cmd is XrPanelPersonaCmd.Usage)
        return cmd as XrPanelPersonaCmd.Usage
    }

    // ── 顶层 parse:族分发与未知族 ─────────────────────────────────────────────

    @Test
    fun `parse routes three families and rejects unknown family`() {
        assertEquals(
            XrPanelPersonaCmd.Liveness.Get(XrLivenessLine.Field.BREATH),
            XrPanelPersonaCmd.parse("liveness", "get breath"))
        assertEquals(
            XrPanelPersonaCmd.Motion.List,
            XrPanelPersonaCmd.parse("motion", "list"))
        assertEquals(
            XrPanelPersonaCmd.Expr.Clear,
            XrPanelPersonaCmd.parse("expr", "clear"))
        // 族名大小写不敏感(PanelSmokeCmd 已折小写,本层仍防御性再折)
        assertEquals(XrPanelPersonaCmd.Motion.List, XrPanelPersonaCmd.parse("MOTION", "list"))
        assertIsUsage("未知族拒绝", XrPanelPersonaCmd.parse("persona", "list"))
        assertIsUsage("空族名拒绝", XrPanelPersonaCmd.parse("", "list"))
    }

    // ── liveness 族:字段白名单=XrLivenessLine 七字段正本 ───────────────────────

    @Test
    fun `liveness get resolves all seven fields via XrLivenessLine whitelist`() {
        for (field in XrLivenessLine.Field.entries) {
            assertEquals(
                "主名(key=${field.key})可解析",
                XrPanelPersonaCmd.Liveness.Get(field),
                XrPanelPersonaCmd.parse("liveness", "get ${field.key}"))
            assertEquals(
                "字段名大小写不敏感",
                XrPanelPersonaCmd.Liveness.Get(field),
                XrPanelPersonaCmd.parse("liveness", "get ${field.key.uppercase()}"))
        }
        // 别名表从宽(breath_amp/breathamp 都是 amp 的合法拼写,XrLivenessLine 正本)
        assertEquals(
            XrPanelPersonaCmd.Liveness.Get(XrLivenessLine.Field.BREATH_AMP),
            XrPanelPersonaCmd.parse("liveness", "get breath_amp"))
        assertEquals(
            XrPanelPersonaCmd.Liveness.Get(XrLivenessLine.Field.BLINK_IVL),
            XrPanelPersonaCmd.parse("liveness", "get BlinkIvl"))
    }

    @Test
    fun `liveness set passes raw value through for executor XrLivenessLine parseValue`() {
        assertEquals(
            "开关值原样透传(大小写保留,解析正本在执行侧 parseValue)",
            XrPanelPersonaCmd.Liveness.Set(XrLivenessLine.Field.BREATH, "OFF"),
            XrPanelPersonaCmd.parse("liveness", "set breath OFF"))
        assertEquals(
            XrPanelPersonaCmd.Liveness.Set(XrLivenessLine.Field.BREATH_AMP, "1.5"),
            XrPanelPersonaCmd.parse("liveness", "set amp 1.5"))
        assertEquals(
            "越界值原样透传(clamp 与拒绝归执行侧,本层只管 token 位置与缺参)",
            XrPanelPersonaCmd.Liveness.Set(XrLivenessLine.Field.JITTER, "0.9"),
            XrPanelPersonaCmd.parse("liveness", "set jitter 0.9"))
        assertEquals(
            XrPanelPersonaCmd.Liveness.Set(XrLivenessLine.Field.BLINK_IVL, "3.5"),
            XrPanelPersonaCmd.parse("liveness", "set blink_ivl 3.5"))
        assertEquals(
            "值 token 剥成对引号容错",
            XrPanelPersonaCmd.Liveness.Set(XrLivenessLine.Field.BREATH, "on"),
            XrPanelPersonaCmd.parse("liveness", "set breath 'on'"))
    }

    @Test
    fun `liveness rejects whitelist external fields missing value and unknown sub`() {
        // 字段白名单外:get/set 双写法;可用清单含七字段短名
        val getMsg = assertIsUsage(XrPanelPersonaCmd.parse("liveness", "get weight")).message
        assertTrue("回显可用清单(get)", getMsg.contains("可用:"))
        for (field in XrLivenessLine.Field.entries) {
            assertTrue("可用清单缺字段 ${field.key}: $getMsg", getMsg.contains(field.key))
        }
        val setMsg = assertIsUsage(XrPanelPersonaCmd.parse("liveness", "set bogus 1")).message
        assertTrue("回显可用清单(set)", setMsg.contains("可用:"))
        // 缺值(含剥引号后为空)
        assertIsUsage(XrPanelPersonaCmd.parse("liveness", "set"))
        assertIsUsage("缺 <值>", XrPanelPersonaCmd.parse("liveness", "set breath"))
        assertIsUsage("值剥引号后为空仍算缺值", XrPanelPersonaCmd.parse("liveness", "set breath ''"))
        // 未知子命令/空段
        val unknownMsg = assertIsUsage(XrPanelPersonaCmd.parse("liveness", "bogus")).message
        assertTrue("段内 Usage 含 liveness 段用法文案", unknownMsg.contains(XrPanelPersonaCmd.LIVENESS_USAGE))
        assertIsUsage(XrPanelPersonaCmd.parse("liveness", ""))
    }

    @Test
    fun `liveness usage echoes keep echoSafe form so long tokens never leak`() {
        // 单个超长 token(≥USAGE_ECHO_MASK_LEN)只报长度不回显内容
        val longField = "verylongfieldnamexyz"
        val msg = assertIsUsage(XrPanelPersonaCmd.parse("liveness", "get $longField")).message
        assertTrue("不回显长 token 明文: $msg", !msg.contains(longField))
        assertTrue("回显遮罩形态", msg.contains("长${longField.length}字符不回显"))
        // 多词余段只留首词
        val multiMsg = assertIsUsage(XrPanelPersonaCmd.parse("liveness", "bogus two tokens here")).message
        assertTrue("保留首词结构词", multiMsg.contains("bogus"))
        assertFalse("余段不回显", multiMsg.contains("tokens here"))
    }

    // ── motion 族 ─────────────────────────────────────────────────────────────

    @Test
    fun `motion list stop state take no argument`() {
        assertEquals(XrPanelPersonaCmd.Motion.List, XrPanelPersonaCmd.parse("motion", "list"))
        assertEquals(XrPanelPersonaCmd.Motion.Stop, XrPanelPersonaCmd.parse("motion", "stop"))
        assertEquals(XrPanelPersonaCmd.Motion.State, XrPanelPersonaCmd.parse("motion", "state"))
        assertIsUsage("list 不带参", XrPanelPersonaCmd.parse("motion", "list extra"))
        val stopMsg = assertIsUsage(XrPanelPersonaCmd.parse("motion", "stop x")).message
        assertTrue(stopMsg.contains(XrPanelPersonaCmd.MOTION_USAGE))
        assertIsUsage(XrPanelPersonaCmd.parse("motion", "state x"))
        assertIsUsage("未知子命令", XrPanelPersonaCmd.parse("motion", "bogus"))
        assertIsUsage("空段", XrPanelPersonaCmd.parse("motion", ""))
    }

    @Test
    fun `motion play loop require id and preserve case`() {
        assertIsUsage("play 缺 id", XrPanelPersonaCmd.parse("motion", "play"))
        assertIsUsage("loop 缺 id", XrPanelPersonaCmd.parse("motion", "loop"))
        assertIsUsage("id 剥引号后为空仍算缺", XrPanelPersonaCmd.parse("motion", "play ''"))
        val playMsg = assertIsUsage(XrPanelPersonaCmd.parse("motion", "play")).message
        assertTrue(playMsg.contains(XrPanelPersonaCmd.MOTION_USAGE))
        assertEquals(
            XrPanelPersonaCmd.Motion.Play("Wave"),
            XrPanelPersonaCmd.parse("motion", "play Wave"))
        assertEquals(
            "loop id 原样透传(匹配大小写不敏感在执行侧 resolveId)",
            XrPanelPersonaCmd.Motion.Loop("wave_02"),
            XrPanelPersonaCmd.parse("motion", "loop wave_02"))
        assertEquals(
            "id=首个空白后的整段余行(剥成对引号容错)",
            XrPanelPersonaCmd.Motion.Play("wave 01"),
            XrPanelPersonaCmd.parse("motion", "play 'wave 01'"))
    }

    @Test
    fun `motion idle accepts id and null literal clears pending idle`() {
        assertEquals(
            XrPanelPersonaCmd.Motion.SetIdle("wave"),
            XrPanelPersonaCmd.parse("motion", "idle wave"))
        assertEquals(
            "null 写法 = 清待机(null 透传)",
            XrPanelPersonaCmd.Motion.SetIdle(null),
            XrPanelPersonaCmd.parse("motion", "idle null"))
        assertEquals(
            "null 字面量大小写不敏感",
            XrPanelPersonaCmd.Motion.SetIdle(null),
            XrPanelPersonaCmd.parse("motion", "idle NULL"))
        assertEquals(
            "null 写法剥成对引号(lore global null 同款)",
            XrPanelPersonaCmd.Motion.SetIdle(null),
            XrPanelPersonaCmd.parse("motion", "idle 'null'"))
        assertIsUsage("idle 缺参(缺 <id|null>)", XrPanelPersonaCmd.parse("motion", "idle"))
        val msg = assertIsUsage(XrPanelPersonaCmd.parse("motion", "idle")).message
        assertTrue(msg.contains(XrPanelPersonaCmd.MOTION_USAGE))
    }

    @Test
    fun `motion id echoes carry candidates or available list with echoSafe token`() {
        // 回显构造正本由活执行体 XrMotionControl.unknownIdEcho 消费(解析行为锁
        // 在 XrMotionControlTest,防双权威假信心;此处锁脱敏与候选/可用清单形态)
        val amb = XrPanelPersonaCmd.motionIdAmbiguousEcho(
            "play", "wav", listOf("wave", "Wave_02"))
        assertTrue("歧义回显候选清单", amb.contains("wave"))
        assertTrue(amb.contains("Wave_02"))
        assertTrue("原 token 短词保留排障", amb.contains("'wav'"))
        val miss = XrPanelPersonaCmd.motionIdNotFoundEcho(
            "play", "averylongmideonename", listOf("wave", "spin"))
        assertTrue("未命中回显可用清单", miss.contains("wave") && miss.contains("spin"))
        assertFalse("长 token 不回显明文", miss.contains("averylongmideonename"))
        assertTrue("回显遮罩形态", miss.contains("长20字符不回显"))
        assertTrue("op 进回显前缀(motion play: …)", miss.contains("motion play:"))
    }

    // ── expr 族 ───────────────────────────────────────────────────────────────

    @Test
    fun `expr set parses optional weight with default one and clamp to unit range`() {
        assertEquals(
            XrPanelPersonaCmd.Expr.Set("happy", 0.5f),
            XrPanelPersonaCmd.parse("expr", "set happy 0.5"))
        assertEquals(
            "权重缺省 1.0",
            XrPanelPersonaCmd.Expr.Set("happy", 1.0f),
            XrPanelPersonaCmd.parse("expr", "set happy"))
        assertEquals(
            "clamp 上界:2→1",
            XrPanelPersonaCmd.Expr.Set("happy", 1.0f),
            XrPanelPersonaCmd.parse("expr", "set happy 2"))
        assertEquals(
            "clamp 下界:-0.5→0",
            XrPanelPersonaCmd.Expr.Set("happy", 0.0f),
            XrPanelPersonaCmd.parse("expr", "set happy -0.5"))
        assertEquals(
            "边界值 0 与 1 原样",
            XrPanelPersonaCmd.Expr.Set("smug", 0f),
            XrPanelPersonaCmd.parse("expr", "set smug 0"))
        assertEquals(
            XrPanelPersonaCmd.Expr.Set("smug", 1f),
            XrPanelPersonaCmd.parse("expr", "set smug 1"))
        assertEquals(
            "名原样透传(执行侧按词表大小写不敏感解析)",
            XrPanelPersonaCmd.Expr.Set("HAPPY", 1.0f),
            XrPanelPersonaCmd.parse("expr", "set HAPPY"))
        assertEquals(
            "名剥成对引号",
            XrPanelPersonaCmd.Expr.Set("happy", 1.0f),
            XrPanelPersonaCmd.parse("expr", "set 'happy'"))
    }

    @Test
    fun `expr rejects missing name non numeric weight and extra args`() {
        assertIsUsage("set 缺 <名>", XrPanelPersonaCmd.parse("expr", "set"))
        val msg = assertIsUsage(XrPanelPersonaCmd.parse("expr", "set")).message
        assertTrue(msg.contains(XrPanelPersonaCmd.EXPR_USAGE))
        val weightMsg = assertIsUsage(XrPanelPersonaCmd.parse("expr", "set happy abc")).message
        assertTrue("权重非数值拒绝", weightMsg.contains("权重需为数值"))
        assertFalse("余段不回显", weightMsg.contains("set happy abc"))
        assertIsUsage("list 不带参", XrPanelPersonaCmd.parse("expr", "list extra"))
        assertIsUsage("clear 不带参", XrPanelPersonaCmd.parse("expr", "clear extra"))
        assertIsUsage("未知子命令", XrPanelPersonaCmd.parse("expr", "bogus"))
        assertIsUsage("空段", XrPanelPersonaCmd.parse("expr", ""))
        val unknownMsg = assertIsUsage(XrPanelPersonaCmd.parse("expr", "bogus two")).message
        assertTrue(unknownMsg.contains(XrPanelPersonaCmd.EXPR_USAGE))
    }

    @Test
    fun `expr set rejects non finite weights with usage and no expr command`() {
        // Float.parseFloat 认得 NaN/+NaN/-NaN/Infinity 字面量,而 coerceIn 对 NaN
        // 两向比较皆 false 原样返回——非有限值必须在解析层拒绝(XrLivenessLine
        // .parseValue 同款纪律),否则直通 FaceDriver/EmotionBlender 逐帧写 NaN
        for (bad in listOf("NaN", "+NaN", "-NaN", "Infinity", "-Infinity", "+Infinity", "1e999")) {
            val msg = assertIsUsage("非有限权重 '$bad' 拒绝", XrPanelPersonaCmd.parse("expr", "set happy $bad"))
                .message
            assertTrue("回显明示非有限拒绝: $msg", msg.contains("非有限数,已拒绝"))
            assertTrue("回显含 expr 段用法文案", msg.contains(XrPanelPersonaCmd.EXPR_USAGE))
        }
        // token 经 echoSafe 脱敏(长粘贴不落回显);短 token 原样保留排障
        val shortMsg = assertIsUsage(XrPanelPersonaCmd.parse("expr", "set happy NaN")).message
        assertTrue(shortMsg.contains("'NaN'"))
        val longMsg = assertIsUsage(
            XrPanelPersonaCmd.parse("expr", "set happy verylongweirdtokenxyz")).message
        assertTrue("回显遮罩形态", longMsg.contains("长21字符不回显"))
        // 相邻拼写(nan 大小写变体)parseFloat 不认,走「需为数值」拒绝臂
        val nanLower = assertIsUsage(XrPanelPersonaCmd.parse("expr", "set happy nan")).message
        assertTrue(nanLower.contains("权重需为数值"))
        // 非有限数不得伪装成 Expr.Set 成功解析
        assertFalse(
            XrPanelPersonaCmd.parse("expr", "set happy NaN") is XrPanelPersonaCmd.Expr.Set)
    }

    @Test
    fun `expr list and clear parse with case insensitive op`() {
        assertEquals(XrPanelPersonaCmd.Expr.List, XrPanelPersonaCmd.parse("expr", "list"))
        assertEquals(XrPanelPersonaCmd.Expr.Clear, XrPanelPersonaCmd.parse("expr", "clear"))
        assertEquals(XrPanelPersonaCmd.Expr.Set("happy", 1.0f), XrPanelPersonaCmd.parse("EXPR", "SET happy"))
        assertEquals(XrPanelPersonaCmd.Expr.Clear, XrPanelPersonaCmd.parse("Expr", "Clear"))
    }

    // ── 行文本与回显正本(motionListRow/exprListRow/状态行)──────────────────────

    @Test
    fun `motionListRow renders index id and looping idle badges`() {
        assertEquals("1. wave", XrPanelPersonaCmd.motionListRow(1, "wave", looping = false, idle = false))
        assertEquals("2. wave ←循环中", XrPanelPersonaCmd.motionListRow(2, "wave", looping = true, idle = false))
        assertEquals("3. idle_01 ←待机", XrPanelPersonaCmd.motionListRow(3, "idle_01", looping = false, idle = true))
        assertEquals("4. spin ←循环中 ←待机", XrPanelPersonaCmd.motionListRow(4, "spin", looping = true, idle = true))
        assertEquals(
            "id 不截断(命令目标按 id 定位,截断会把目标打残)",
            "1. a_very_long_animation_file_name",
            XrPanelPersonaCmd.motionListRow(1, "a_very_long_animation_file_name", false, false))
    }

    @Test
    fun `exprListRow renders name with source label`() {
        assertEquals("happy(模型词表)",
            XrPanelPersonaCmd.exprListRow("happy", XrPanelPersonaCmd.ExprSource.MODEL))
        assertEquals("smug(已知情绪)",
            XrPanelPersonaCmd.exprListRow("smug", XrPanelPersonaCmd.ExprSource.KNOWN))
    }

    @Test
    fun `list echoes render count and empty fallbacks`() {
        val rows = listOf("1. wave ←循环中", "2. idle_01 ←待机")
        val motionEcho = XrPanelPersonaCmd.motionListEcho(rows)
        assertTrue(motionEcho.contains("motion list: 共 2 个"))
        assertTrue(motionEcho.contains(rows[0]))
        assertTrue("空目录兜底口径", XrPanelPersonaCmd.motionListEcho(emptyList())
            .contains("assets animations/ 目录为空"))
        val exprEcho = XrPanelPersonaCmd.exprListEcho(
            listOf("happy(模型词表)", "smug(已知情绪)"))
        assertTrue(exprEcho.contains("expr list: 共 2 项"))
        assertTrue("空词表兜底口径", XrPanelPersonaCmd.exprListEcho(emptyList()).contains("词表为空"))
    }

    @Test
    fun `list and get echoes compose by seam`() {
        // 受理/闸拒绝/词表未命中 echo 正本不在本类(评审修复:acceptEcho/
        // busyGateEcho/exprNameNotFoundEcho 零生产调用且与活体不符,已删):
        // 受理=同步回显正本在 XrMotionControl 各执行臂;闸拒绝 echo 正本 =
        // GATE_MOTION_ECHO/GATE_EXPR_ECHO(XrMotionControlTest 锁定);expr 词表
        // 外名字按合同照常 apply(不拒绝),名字脱敏回显在 setExpression
        assertTrue(XrPanelPersonaCmd.livenessGetEcho(XrLivenessLine.Field.BREATH, "on")
            .contains("liveness get breath: on"))
        assertTrue(
            XrPanelPersonaCmd.exprListEcho(emptyList()).contains("词表为空"))
    }
}
