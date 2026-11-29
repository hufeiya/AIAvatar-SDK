package com.neethu.aiavatar_xr

import com.neethu.avatarcompanion.liveness.MotionSettings

/**
 * 拟人感取值域与文案正本(阶段4 分片1,**纯 JVM**,XrLivenessLineTest 锁定):
 * - 七字段枚举([Field]),与 [MotionSettings] 七键(MotionSettings.kt:32-49 的
 *   `motion_*` prefs 键)一一对应——S2 的 `panel liveness get|set <字段> <值>`
 *   字段名解析与本正本同源,不另造第二套拼写表;
 * - parse/clamp 纯函数:开关字段 onOff 解析(大小写容错),数值字段 float 解析
 *   +取值域 clamp(幅度 0~2 / 频率 8~30 / 抖动 0~0.25 / 眨眼间隔 1~8,与
 *   [MotionSettings] 的取值域注释逐位一致)。XR 域是 FaceDriver 二次钳制域的
 *   **子集**(对拍基准见 [FACE_DRIVER_IVL_MIN]/[FACE_DRIVER_JITTER_MAX] 注释),
 *   故 clamp 后的值在 FaceDriver.kt 的 `coerceIn(0.5f,12f)`(kt:192)/
 *   `coerceIn(0f,1f)`(kt:182)处**不再被二次改写**——XrLivenessLineTest 有
 *   子集关系断言锁住这条兼容不变量;
 * - state 行与回显文案正本([stateLine]/[APPLIED_ECHO]):XR-STATE 的
 *   `liveness:` 行与 `panel liveness set` 的「已生效」回显都从本文件出,分片2
 *   (面板命令)与分片4(UI 行)只消费不改写。
 *
 * 纯 JVM:本文件不 import 任何 android.* 类型;[MotionSettings] 是纯 data class,
 * JVM 单测可直接构造(SharedPreferences 只出现在其读写包装函数签名里,本文件
 * 不触碰)。
 */
object XrLivenessLine {

    /**
     * 拟人感七字段(与 [MotionSettings] 构造参数一一对应;[key] = state 行与
     * `panel liveness` 命令的短名,主名 = 枚举小写)。解析大小写不敏感,短名
     * 与主名都是合法拼写(从宽:[parseField] 别名表)。
     */
    enum class Field(
        /** state 行键(`breath=on amp=1.00 …` 的等号左值)。 */
        val key: String,
        /** 取值域下界(数值字段;开关字段无意义,置 0)。 */
        val min: Float,
        /** 取值域上界(数值字段;开关字段无意义,置 0)。 */
        val max: Float,
        /** 合法拼写全集(小写;[parseField] 按此匹配)。 */
        val aliases: List<String>,
    ) {
        /** 呼吸开关(motion_breath_enabled,on/off)。 */
        BREATH("breath", 0f, 0f, listOf("breath")),
        /** 呼吸幅度倍率(motion_breath_amplitude,0~2,默认 1)。 */
        BREATH_AMP("amp", AMP_MIN, AMP_MAX, listOf("breathamp", "breath_amp", "amp")),
        /** 呼吸频率 次/分(motion_breath_rate_bpm,8~30,默认 15)。 */
        BREATH_RATE("rate", RATE_MIN, RATE_MAX, listOf("breathrate", "breath_rate", "rate")),
        /** 视线微动开关(motion_saccade_enabled,on/off)。 */
        SACCADE("saccade", 0f, 0f, listOf("saccade")),
        /** 视线抖动幅度(motion_saccade_jitter,0~0.25,默认 0.08)。 */
        JITTER("jitter", JITTER_MIN, JITTER_MAX, listOf("jitter", "saccadejitter", "saccade_jitter")),
        /** 眨眼开关(motion_blink_enabled,on/off)。 */
        BLINK("blink", 0f, 0f, listOf("blink")),
        /** 眨眼平均间隔秒(motion_blink_interval_s,1~8,默认 3.5)。 */
        BLINK_IVL("ivl", IVL_MIN, IVL_MAX, listOf("blinkivl", "blink_ivl", "ivl")),
        ;

        /** 开关字段(breath/saccade/blink)。 */
        val isSwitch: Boolean get() = this == BREATH || this == SACCADE || this == BLINK
    }

    // ── 取值域正本(与 avatar-companion MotionSettings KDoc 注释逐位一致)──────

    /** 呼吸幅度域(0~2;1 = 设计幅度)。 */
    const val AMP_MIN = 0f
    const val AMP_MAX = 2f

    /** 呼吸频率域(次/分,8~30)。 */
    const val RATE_MIN = 8f
    const val RATE_MAX = 30f

    /** 视线抖动域(世界单位,0~0.25)。 */
    const val JITTER_MIN = 0f
    const val JITTER_MAX = 0.25f

    /** 眨眼平均间隔域(秒,1~8)。 */
    const val IVL_MIN = 1f
    const val IVL_MAX = 8f

    // ── FaceDriver 二次钳制域对拍基准(只读常量,非本文件域)────────────────────

    /**
     * FaceDriver 对视线抖动的二次钳制上界(FaceDriver.kt:182
     * `saccade.jitterAmplitude = amplitude.coerceIn(0f, 1f)` 的 1f)。不变量:
     * [JITTER_MAX] ≤ 此值 → XR clamp 结果不再被 FaceDriver 改写(测试锁定)。
     */
    const val FACE_DRIVER_JITTER_MAX = 1f

    /**
     * FaceDriver 对眨眼间隔的二次钳制域(FaceDriver.kt:192
     * `microMotion.setBlinkIntervalMean(meanS.coerceIn(0.5f, 12f)`)。不变量:
     * [IVL_MIN] ≥ 下界且 [IVL_MAX] ≤ 上界 → 不再被二次改写(测试锁定)。
     */
    const val FACE_DRIVER_IVL_MIN = 0.5f
    const val FACE_DRIVER_IVL_MAX = 12f

    /** 热应用回显正本(§6.1 ①热应用类:写键+applyLivenessSettings 即时生效,不重建会话)。 */
    const val APPLIED_ECHO = "已生效(热应用,不重建会话)"

    // ── 解析(纯函数;null/Fail = 非法,调用方如实回显不静默兜底)───────────────

    /**
     * 字段名解析(大小写不敏感,trim 后按 [Field.aliases] 匹配主名与短名)。
     * @return 对应字段;null = 不认识(调用方回显词表,不静默兜底)。
     */
    fun parseField(raw: String): Field? {
        val k = raw.trim().lowercase()
        return Field.entries.firstOrNull { k in it.aliases }
    }

    /**
     * onOff 解析(开关字段;大小写容错,trim):on/true/1 = true,off/false/0 =
     * false;其余(含空串)null = 不认识。
     */
    fun parseOnOff(raw: String): Boolean? = when (raw.trim().lowercase()) {
        "on", "true", "1" -> true
        "off", "false", "0" -> false
        else -> null
    }

    /** 单字段值解析结果([Ok.updated] = 写入该字段后的完整设置)。 */
    sealed interface ValueParse {

        /** 成功;[clamped] = 原值越界已被收进域内(回显可附「已钳」事实)。 */
        data class Ok(val updated: MotionSettings, val clamped: Boolean) : ValueParse

        /** 失败([reason] 给回显;开关字段给非 onOff 文本/数值字段给非有限数等)。 */
        data class Fail(val reason: String) : ValueParse
    }

    /**
     * 把一个字段值写进当前设置([current] 为基准,copy 改单字段;纯函数,不改
     * [current]):开关字段走 [parseOnOff],数值字段 parse float + 取值域 clamp
     * ——**非有限值(NaN/Infinity)一律拒绝**(Float.parseFloat 认得这些字面量,
     * 不拒会把会话态写成 NaN 永久毁掉该通道)。Fail reason 里的原始值经
     * [PanelSmokeCmd.echoSafe] 脱敏(评审修复:reason 直落 logcat,`panel
     * liveness set amp <粘贴串>` 原样泄漏,§6.3「Key 不写日志」错误路径纪律)。
     */
    fun parseValue(current: MotionSettings, field: Field, raw: String): ValueParse {
        if (field.isSwitch) {
            val on = parseOnOff(raw)
                ?: return ValueParse.Fail(
                    "值 '${PanelSmokeCmd.echoSafe(raw)}' 不是开关值(合法: on/off/true/false/1/0)")
            return ValueParse.Ok(copyField(current, field, on), clamped = false)
        }
        val v = raw.trim().toFloatOrNull()
            ?: return ValueParse.Fail(
                "值 '${PanelSmokeCmd.echoSafe(raw)}' 不是数值(合法域: ${field.min}~${field.max})")
        if (!v.isFinite()) {
            return ValueParse.Fail(
                "值 '${PanelSmokeCmd.echoSafe(raw)}' 非有限数,已拒绝(合法域: ${field.min}~${field.max})")
        }
        val clamped = v < field.min || v > field.max
        return ValueParse.Ok(copyField(current, field, v.coerceIn(field.min, field.max)), clamped)
    }

    /** 单字段写入(copy 正本:开关三字段与数值四字段各一臂)。 */
    private fun copyField(m: MotionSettings, field: Field, on: Boolean): MotionSettings =
        when (field) {
            Field.BREATH -> m.copy(breathEnabled = on)
            Field.SACCADE -> m.copy(saccadeEnabled = on)
            Field.BLINK -> m.copy(blinkEnabled = on)
            else -> m
        }

    private fun copyField(m: MotionSettings, field: Field, v: Float): MotionSettings =
        when (field) {
            Field.BREATH_AMP -> m.copy(breathAmplitude = v)
            Field.BREATH_RATE -> m.copy(breathRateBpm = v)
            Field.JITTER -> m.copy(saccadeJitter = v)
            Field.BLINK_IVL -> m.copy(blinkIntervalS = v)
            else -> m
        }

    // ── 文案正本(state 行 / 回显)────────────────────────────────────────────

    /**
     * 七值串(state 行与 LIVENESS 日志共用;格式逐字段:`breath=on amp=%.2f
     * rate=%.1f saccade=on jitter=%.3f blink=on ivl=%.1f`)。
     */
    fun valuesLine(m: MotionSettings): String =
        "breath=${onOff(m.breathEnabled)} " +
            "amp=%.2f".format(m.breathAmplitude) + " " +
            "rate=%.1f".format(m.breathRateBpm) + " " +
            "saccade=${onOff(m.saccadeEnabled)} " +
            "jitter=%.3f".format(m.saccadeJitter) + " " +
            "blink=${onOff(m.blinkEnabled)} " +
            "ivl=%.1f".format(m.blinkIntervalS)

    /**
     * XR-STATE 的 liveness 行正本(`liveness: breath=on amp=1.00 rate=15.0
     * saccade=on jitter=0.080 blink=on ivl=3.5`);describeLiveness 消费。
     */
    fun stateLine(m: MotionSettings): String = "liveness: " + valuesLine(m)

    /** on/off 字面量(state 行开关段)。 */
    private fun onOff(b: Boolean) = if (b) "on" else "off"
}
