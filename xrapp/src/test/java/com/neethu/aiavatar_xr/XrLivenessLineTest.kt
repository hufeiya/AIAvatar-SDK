package com.neethu.aiavatar_xr

import com.neethu.avatarcompanion.liveness.MotionSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 拟人感取值域与文案正本锁定(XrLivenessLine;纯 JVM,MotionSettings 为纯
 * data class 直接构造)。FaceDriver 兼容域对拍基准:XrLivenessLine 里引用的
 * FACE_DRIVER_* 常量 = FaceDriver.kt:182 `coerceIn(0f,1f)` / kt:192
 * `coerceIn(0.5f,12f)` 的字面量副本(带行号注释),XR 域必须是其子集——
 * clamp 后的值过 FaceDriver 不再被二次改写。
 */
class XrLivenessLineTest {

    private val defaults = MotionSettings()

    // ── 七字段 parse:合法值 ─────────────────────────────────────────────────

    @Test
    fun `parseField 七主名全识别`() {
        assertEquals(XrLivenessLine.Field.BREATH, XrLivenessLine.parseField("breath"))
        assertEquals(XrLivenessLine.Field.BREATH_AMP, XrLivenessLine.parseField("breathAmp"))
        assertEquals(XrLivenessLine.Field.BREATH_RATE, XrLivenessLine.parseField("breathRate"))
        assertEquals(XrLivenessLine.Field.SACCADE, XrLivenessLine.parseField("saccade"))
        assertEquals(XrLivenessLine.Field.JITTER, XrLivenessLine.parseField("jitter"))
        assertEquals(XrLivenessLine.Field.BLINK, XrLivenessLine.parseField("blink"))
        assertEquals(XrLivenessLine.Field.BLINK_IVL, XrLivenessLine.parseField("blinkIvl"))
    }

    @Test
    fun `parseField 短名与大小写容错_未知字段拒绝`() {
        // state 行短名 = 命令字段名(分片2 panel liveness 同源)
        assertEquals(XrLivenessLine.Field.BREATH_AMP, XrLivenessLine.parseField("amp"))
        assertEquals(XrLivenessLine.Field.BREATH_RATE, XrLivenessLine.parseField("rate"))
        assertEquals(XrLivenessLine.Field.BLINK_IVL, XrLivenessLine.parseField("ivl"))
        // 大小写/空白容错
        assertEquals(XrLivenessLine.Field.BREATH_AMP, XrLivenessLine.parseField(" BreathAmp "))
        assertEquals(XrLivenessLine.Field.BLINK_IVL, XrLivenessLine.parseField("IVL"))
        assertNull(XrLivenessLine.parseField("nope"))
        assertNull(XrLivenessLine.parseField(""))
    }

    @Test
    fun `parseOnOff 大小写容错`() {
        assertTrue(XrLivenessLine.parseOnOff("on")!!)
        assertTrue(XrLivenessLine.parseOnOff("ON")!!)
        assertTrue(XrLivenessLine.parseOnOff("True")!!)
        assertTrue(XrLivenessLine.parseOnOff("1")!!)
        assertFalse(XrLivenessLine.parseOnOff("off")!!)
        assertFalse(XrLivenessLine.parseOnOff("OFF")!!)
        assertFalse(XrLivenessLine.parseOnOff("FALSE")!!)
        assertFalse(XrLivenessLine.parseOnOff("0")!!)
        assertNull(XrLivenessLine.parseOnOff("yes"))
        assertNull(XrLivenessLine.parseOnOff(""))
        assertNull(XrLivenessLine.parseOnOff("1.5"))
    }

    // ── 数值 parse:域内直通 / 越界 clamp / 非有限拒绝 ──────────────────────────

    @Test
    fun `数值域内直通且不标钳`() {
        fun ok(f: XrLivenessLine.Field, raw: String): MotionSettings {
            val r = XrLivenessLine.parseValue(defaults, f, raw) as XrLivenessLine.ValueParse.Ok
            assertFalse("${f.key}=$raw 域内不应标钳", r.clamped)
            return r.updated
        }
        assertEquals(1.0f, ok(XrLivenessLine.Field.BREATH_AMP, "1.0").breathAmplitude, 1e-6f)
        assertEquals(2.0f, ok(XrLivenessLine.Field.BREATH_AMP, "2").breathAmplitude, 1e-6f)
        assertEquals(8f, ok(XrLivenessLine.Field.BREATH_RATE, "8").breathRateBpm, 1e-6f)
        assertEquals(30f, ok(XrLivenessLine.Field.BREATH_RATE, "30").breathRateBpm, 1e-6f)
        assertEquals(0.25f, ok(XrLivenessLine.Field.JITTER, "0.25").saccadeJitter, 1e-6f)
        assertEquals(3.5f, ok(XrLivenessLine.Field.BLINK_IVL, "3.5").blinkIntervalS, 1e-6f)
    }

    @Test
    fun `越界值 clamp 进域并如实标钳`() {
        fun clamped(f: XrLivenessLine.Field, raw: String): MotionSettings {
            val r = XrLivenessLine.parseValue(defaults, f, raw) as XrLivenessLine.ValueParse.Ok
            assertTrue("${f.key}=$raw 越界应标钳", r.clamped)
            return r.updated
        }
        // 幅度上限 2(任务点名 amp→2.0 上限)
        assertEquals(2.0f, clamped(XrLivenessLine.Field.BREATH_AMP, "5").breathAmplitude, 1e-6f)
        assertEquals(0.0f, clamped(XrLivenessLine.Field.BREATH_AMP, "-1").breathAmplitude, 1e-6f)
        // 频率下限 8(任务点名 rate→8 下限)
        assertEquals(8.0f, clamped(XrLivenessLine.Field.BREATH_RATE, "3").breathRateBpm, 1e-6f)
        assertEquals(30.0f, clamped(XrLivenessLine.Field.BREATH_RATE, "99").breathRateBpm, 1e-6f)
        assertEquals(0.25f, clamped(XrLivenessLine.Field.JITTER, "0.5").saccadeJitter, 1e-6f)
        assertEquals(0.0f, clamped(XrLivenessLine.Field.JITTER, "-0.1").saccadeJitter, 1e-6f)
        assertEquals(8.0f, clamped(XrLivenessLine.Field.BLINK_IVL, "20").blinkIntervalS, 1e-6f)
        assertEquals(1.0f, clamped(XrLivenessLine.Field.BLINK_IVL, "0").blinkIntervalS, 1e-6f)
    }

    @Test
    fun `非有限值与非数字一律拒绝`() {
        for (bad in listOf("NaN", "Infinity", "-Infinity", "abc", "", "  ")) {
            for (f in listOf(
                XrLivenessLine.Field.BREATH_AMP,
                XrLivenessLine.Field.BREATH_RATE,
                XrLivenessLine.Field.JITTER,
                XrLivenessLine.Field.BLINK_IVL,
            )) {
                val r = XrLivenessLine.parseValue(defaults, f, bad)
                assertTrue("数值字段 '$f' 值 '$bad' 应拒绝,实得 $r",
                    r is XrLivenessLine.ValueParse.Fail)
            }
        }
    }

    @Test
    fun `Fail_reason 内原始值经 echoSafe 脱敏_短值原样保留排障`() {
        // 评审修复:Fail reason 直落 logcat(logOk 直出),`panel liveness set
        // amp <粘贴串>` 的原文不得原样进 reason(§6.3「Key 不写日志」错误路径)
        val longPaste = "sk-verylongpastedkey123"
        val fail = XrLivenessLine.parseValue(defaults, XrLivenessLine.Field.BREATH_AMP, longPaste)
            as XrLivenessLine.ValueParse.Fail
        assertFalse("长粘贴不落明文: ${fail.reason}", fail.reason.contains(longPaste))
        assertTrue("遮罩形态: ${fail.reason}", fail.reason.contains("长23字符不回显"))
        val switchFail = XrLivenessLine.parseValue(defaults, XrLivenessLine.Field.BREATH, longPaste)
            as XrLivenessLine.ValueParse.Fail
        assertFalse("开关臂长粘贴不落明文: ${switchFail.reason}",
            switchFail.reason.contains(longPaste))
        // 短值原样保留(排障可读,既有形态不破)
        val shortFail = XrLivenessLine.parseValue(defaults, XrLivenessLine.Field.BREATH_AMP, "abc")
            as XrLivenessLine.ValueParse.Fail
        assertTrue("短值原样: ${shortFail.reason}", shortFail.reason.contains("'abc'"))
        // 非有限拒绝臂同样脱敏(超长溢出字面量 parseFloat 认得=Infinity)
        val overflow = "1e999999999999999999"
        val nanFail = XrLivenessLine.parseValue(defaults, XrLivenessLine.Field.BREATH_AMP, overflow)
            as XrLivenessLine.ValueParse.Fail
        assertTrue("非有限拒绝臂命中: ${nanFail.reason}", nanFail.reason.contains("非有限数,已拒绝"))
        assertFalse("非有限臂长字面量不落明文: ${nanFail.reason}", nanFail.reason.contains(overflow))
    }

    @Test
    fun `开关字段 onOff 写入_类型不匹配拒绝`() {
        val on = XrLivenessLine.parseValue(defaults, XrLivenessLine.Field.BREATH, "on")
            as XrLivenessLine.ValueParse.Ok
        assertTrue(on.updated.breathEnabled)
        assertTrue(on.updated.saccadeEnabled) // 未写字段保持基准
        val off = XrLivenessLine.parseValue(defaults, XrLivenessLine.Field.SACCADE, "OFF")
            as XrLivenessLine.ValueParse.Ok
        assertFalse(off.updated.saccadeEnabled)
        assertTrue(off.updated.breathEnabled)
        // 非 onOff 文本与浮点串都拒绝(1.5 不是开关值)
        assertTrue(XrLivenessLine.parseValue(defaults, XrLivenessLine.Field.BREATH, "maybe")
            is XrLivenessLine.ValueParse.Fail)
        assertTrue(XrLivenessLine.parseValue(defaults, XrLivenessLine.Field.BLINK, "1.5")
            is XrLivenessLine.ValueParse.Fail)
        // 开关字段给了数值文本(1/0)按 on/off 容错
        assertTrue((XrLivenessLine.parseValue(defaults, XrLivenessLine.Field.BLINK, "1")
            as XrLivenessLine.ValueParse.Ok).updated.blinkEnabled)
    }

    @Test
    fun `parse 不改基准对象`() {
        XrLivenessLine.parseValue(defaults, XrLivenessLine.Field.BREATH_AMP, "2")
        assertEquals(1.0f, defaults.breathAmplitude, 1e-6f)
    }

    // ── state 行正本(七值逐字段)──────────────────────────────────────────────

    @Test
    fun `stateLine 默认值正本`() {
        assertEquals(
            "liveness: breath=on amp=1.00 rate=15.0 saccade=on jitter=0.080 blink=on ivl=3.5",
            XrLivenessLine.stateLine(defaults),
        )
    }

    @Test
    fun `stateLine 七值逐字段格式化`() {
        val m = MotionSettings(
            breathEnabled = false,
            breathAmplitude = 0.5f,
            breathRateBpm = 30f,
            saccadeEnabled = false,
            saccadeJitter = 0.25f,
            blinkEnabled = false,
            blinkIntervalS = 8f,
        )
        val line = XrLivenessLine.stateLine(m)
        assertEquals(
            "liveness: breath=off amp=0.50 rate=30.0 saccade=off jitter=0.250 blink=off ivl=8.0",
            line,
        )
        // 逐字段键断言(行格式稳定性独立于整串比较)
        assertTrue(line.startsWith("liveness: "))
        assertTrue(line.contains("breath=off"))
        assertTrue(line.contains("amp=0.50"))
        assertTrue(line.contains("rate=30.0"))
        assertTrue(line.contains("saccade=off"))
        assertTrue(line.contains("jitter=0.250"))
        assertTrue(line.contains("blink=off"))
        assertTrue(line.contains("ivl=8.0"))
    }

    @Test
    fun `回显正本为热应用措辞`() {
        assertEquals("已生效(热应用,不重建会话)", XrLivenessLine.APPLIED_ECHO)
    }

    // ── 与 FaceDriver 二次钳制域的兼容对拍(不变量:XR 域 ⊆ FaceDriver 域)──────

    @Test
    fun `与FaceDriver兼容域对拍_blinkIvl下界不再被二次钳`() {
        // FaceDriver.kt:192 coerceIn(0.5f,12f);XR 域 [1,8] 必须落在其中
        assertTrue(
            "XR ivl 下界 ${XrLivenessLine.IVL_MIN} < FaceDriver 下界 " +
                XrLivenessLine.FACE_DRIVER_IVL_MIN,
            XrLivenessLine.IVL_MIN >= XrLivenessLine.FACE_DRIVER_IVL_MIN,
        )
        assertTrue(
            XrLivenessLine.IVL_MAX <= XrLivenessLine.FACE_DRIVER_IVL_MAX,
        )
        // 点名断言:blinkIvl=1 解析后原值直通,且在 FaceDriver (0.5,12) 界内
        // = FaceDriver 不会把它再钳到 0.5
        val one = XrLivenessLine.parseValue(defaults, XrLivenessLine.Field.BLINK_IVL, "1")
            as XrLivenessLine.ValueParse.Ok
        assertFalse("域内值不应标钳", one.clamped)
        assertEquals(1f, one.updated.blinkIntervalS, 1e-6f)
        assertTrue(
            one.updated.blinkIntervalS >= XrLivenessLine.FACE_DRIVER_IVL_MIN &&
                one.updated.blinkIntervalS <= XrLivenessLine.FACE_DRIVER_IVL_MAX,
        )
    }

    @Test
    fun `与FaceDriver兼容域对拍_jitter上界在0到1内`() {
        // FaceDriver.kt:182 coerceIn(0f,1f);XR 域 [0,0.25] 必须落在其中
        assertTrue(XrLivenessLine.JITTER_MIN >= 0f)
        assertTrue(XrLivenessLine.JITTER_MAX <= XrLivenessLine.FACE_DRIVER_JITTER_MAX)
        // 点名断言:jitter=0.25(clamp 上限)严格在 FaceDriver (0,1) 界内
        assertTrue(
            0f < XrLivenessLine.JITTER_MAX && XrLivenessLine.JITTER_MAX <
                XrLivenessLine.FACE_DRIVER_JITTER_MAX,
        )
        val top = XrLivenessLine.parseValue(defaults, XrLivenessLine.Field.JITTER, "0.25")
            as XrLivenessLine.ValueParse.Ok
        assertEquals(0.25f, top.updated.saccadeJitter, 1e-6f)
        assertTrue(top.updated.saccadeJitter <= XrLivenessLine.FACE_DRIVER_JITTER_MAX)
    }

    @Test
    fun `与MotionSettings默认值对拍_域常量覆盖默认`() {
        // 默认值必须各自落在自己域内(域改了忘改默认 = 装配即越界,这条先红)
        assertTrue(defaults.breathAmplitude in XrLivenessLine.AMP_MIN..XrLivenessLine.AMP_MAX)
        assertTrue(defaults.breathRateBpm in XrLivenessLine.RATE_MIN..XrLivenessLine.RATE_MAX)
        assertTrue(defaults.saccadeJitter in XrLivenessLine.JITTER_MIN..XrLivenessLine.JITTER_MAX)
        assertTrue(defaults.blinkIntervalS in XrLivenessLine.IVL_MIN..XrLivenessLine.IVL_MAX)
    }
}
