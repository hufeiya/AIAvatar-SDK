package com.neethu.aiavatar_xr

/**
 * 免按说话档的状态机(docs/xr-openxr-feasibility.md §6 P2「自由对话 + 半双工」
 * ≈1.5 人日 + §10 风险 13「头显扬声器的回声误触发收音 → 自由对话时加半双工」)。
 *
 * **纯 JVM**(无 Android 依赖):输入是宿主轮询喂进来的
 * 「峰值幅度 + 麦克风是否放行 + 时间戳」,输出是 [Action];时间一律由调用方
 * 显式传入(nowMs),不用系统时钟,单测确定可重放。
 *
 * 半双工兜底(风险 13 原文口径):
 * - **TTS SPEAKING 期间暂停收音**——宿主把 `micAllowed=false` 传进来(判定:
   phase==SPEAKING 或 PTT 正在录音),状态机若在录则立即停录**丢弃**(扬声器
   出声期录到的音频大概率混入回声,不可送 ASR);
 * - **恢复带防抖**——micAllowed 恢复后须连续安静 [Config.armDebounceMs] 才
   重新开麦(扬声器余音/提示音衰减窗口);送出/丢弃后再加 [Config.rearmCooldownMs]
   冷却,避免自家声音尾巴被当成新一轮。
 *
 * 数据源与判定:幅度 = `MediaRecorder.getMaxAmplitude()`(0..32767,
 * `XrVoiceInput.currentMaxAmplitude`;音源 VOICE_COMMUNICATION 借硬件 AEC/NS,
 * 与 PTT 同一条链路复用)。语音判定是**幅度阈值 + 滞回**的穷人 VAD:
 * 连续 [Config.speechConfirmSamples] 个采样 ≥ [Config.speechStartAmp] 才确认
 * 在说话;确认后幅度 < [Config.silenceAmp](滞回带内继续录)持续
 * [Config.silenceEndMs] 即收口送 ASR。阈值为桌面推定初值,**须真机佩戴调参**
 * (Config 参数可调,不改逻辑)。
 */
class XrFreeDialogFsm(val cfg: Config = Config()) {

    /** 全部参数集中一处(真机调参只动这里;时长 ms,幅度 0..32767)。 */
    data class Config(
        /** micAllowed 连续安静达此时长才开麦(恢复防抖,扬声器余音窗口)。 */
        val armDebounceMs: Long = 800,
        /** 幅度 ≥ 此值视为语音候选(VOICE_COMMUNICATION+NS 的桌面推定)。 */
        val speechStartAmp: Int = 3_500,
        /** 连续 N 个采样超阈才确认说话(默认 2,即 ~200ms@100ms 轮询)。 */
        val speechConfirmSamples: Int = 2,
        /** 滞回下限:确认语音后,幅度低于此值才计入静默(带内继续录)。 */
        val silenceAmp: Int = 1_800,
        /** 确认语音后静默达此时长 → 收口送 ASR(句尾判据)。 */
        val silenceEndMs: Long = 900,
        /** 开录后一直无语音达此时长 → 丢弃(不送静音文件给 ASR)。 */
        val noSpeechTimeoutMs: Long = 8_000,
        /** 有语音的单轮硬上限(到点即送,防长句无限录)。 */
        val maxUtteranceMs: Long = 15_000,
        /** 送出/丢弃后的重开麦冷却(自家声音尾巴 + ASR 上传窗口)。 */
        val rearmCooldownMs: Long = 1_200,
        /** 宿主轮询周期(仅文档口径;FSM 本身不感知轮询间隔)。 */
        val tickMs: Long = 100,
    ) {
        companion object {
            /** 宿主轮询周期取默认值(单一事实源,避免两边漂移)。 */
            val DEFAULT_TICK_MS: Long = Config().tickMs
        }
    }

    /** 状态机裁决(宿主按此执行录音动作;计数与状态由 FSM 记)。 */
    enum class Action {
        /** 什么都不做。 */
        NONE,
        /** 开录(宿主调 recorder.start;失败须回 [abort] 复位)。 */
        START,
        /** 停录并送 ASR(录到了语音)。 */
        SEND,
        /** 停录并丢弃(无语音超时 / 半双工暂停)。 */
        DISCARD,
    }

    // ── 状态(全部宿主单线程读写)────────────────────────────────────────────
    private var recording = false
    private var recordStartMs = 0L
    private var speechRun = 0
    private var speechConfirmed = false
    private var silenceSinceMs: Long? = null
    private var pendingQuietSinceMs: Long? = null
    private var cooldownUntilMs = 0L

    /** 是否在录(宿主据此决定幅度读数与 PTT 抢麦)。 */
    val isRecording: Boolean get() = recording

    /** 本轮是否确认过语音(abort/执行方参考)。 */
    val hasSpeech: Boolean get() = speechConfirmed

    // ── 观测计数(state 快照用)────────────────────────────────────────────────
    var arms: Int = 0
        private set
    var sends: Int = 0
        private set
    var discards: Int = 0
        private set
    /** 其中因扬声器出声(半双工)暂停的次数(风险 13 观测口)。 */
    var speakerPauses: Int = 0
        private set

    /**
     * 每次轮询调一次。`amp` = 自上次调用以来的峰值幅度(未在录时宿主传 0,
     * 值不消费);`micAllowed=false` = 半双工不放行(SPEAKING / PTT 在录 /
     * 免按说话档关);`nowMs` 由宿主传入(单调时钟)。
     */
    fun evaluate(amp: Int, micAllowed: Boolean, nowMs: Long): Action {
        if (!micAllowed) {
            if (recording) {
                // 半双工硬边界:扬声器要出声,在录音频立即弃(混入回声,不可送)
                stopInternal()
                discards++
                speakerPauses++
                cooldownUntilMs = nowMs + cfg.rearmCooldownMs
                pendingQuietSinceMs = null
                return Action.DISCARD
            }
            pendingQuietSinceMs = null
            return Action.NONE
        }
        if (recording) {
            val loud = amp >= cfg.speechStartAmp
            if (loud) {
                speechRun++
                if (!speechConfirmed && speechRun >= cfg.speechConfirmSamples) {
                    speechConfirmed = true
                    silenceSinceMs = null
                }
                if (speechConfirmed) silenceSinceMs = null
            } else {
                speechRun = 0
                if (speechConfirmed && amp < cfg.silenceAmp) {
                    val since = silenceSinceMs ?: nowMs.also { silenceSinceMs = it }
                    if (nowMs - since >= cfg.silenceEndMs) return finishSend(nowMs)
                } else {
                    silenceSinceMs = null
                }
            }
            val recordedMs = nowMs - recordStartMs
            if (!speechConfirmed && recordedMs >= cfg.noSpeechTimeoutMs) return finishDiscard(nowMs)
            if (speechConfirmed && recordedMs >= cfg.maxUtteranceMs) return finishSend(nowMs)
            return Action.NONE
        }
        // 未在录且放行:冷却 → 安静计时 → 开麦
        if (nowMs < cooldownUntilMs) return Action.NONE
        val since = pendingQuietSinceMs
        if (since == null) {
            pendingQuietSinceMs = nowMs
            return Action.NONE
        }
        if (nowMs - since >= cfg.armDebounceMs) {
            pendingQuietSinceMs = null
            recording = true
            recordStartMs = nowMs
            speechRun = 0
            speechConfirmed = false
            silenceSinceMs = null
            arms++
            return Action.START
        }
        return Action.NONE
    }

    /**
     * 外部强停(PTT 抢麦 / 宿主 close / 开录失败复位)。true=此前在录
     * (宿主须自行 stop/丢文件);不带冷却——PTT 松手后的重新放行走常规防抖。
     */
    fun abort(): Boolean {
        val was = recording
        stopInternal()
        pendingQuietSinceMs = null
        return was
    }

    private fun stopInternal() {
        recording = false
        speechRun = 0
        speechConfirmed = false
        silenceSinceMs = null
    }

    private fun finishSend(nowMs: Long): Action {
        stopInternal()
        sends++
        cooldownUntilMs = nowMs + cfg.rearmCooldownMs
        return Action.SEND
    }

    private fun finishDiscard(nowMs: Long): Action {
        stopInternal()
        discards++
        cooldownUntilMs = nowMs + cfg.rearmCooldownMs
        return Action.DISCARD
    }

    /** state 快照一行(观测计数全在这里)。 */
    fun describe(): String =
        "rec=$recording speech=$speechConfirmed arms=$arms sends=$sends " +
            "discards=$discards(speakerPause=$speakerPauses)"
}
