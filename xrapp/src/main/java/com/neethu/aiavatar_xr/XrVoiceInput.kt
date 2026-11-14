package com.neethu.aiavatar_xr

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import java.io.File

/**
 * PTT 按住说话的 MediaRecorder 封装(照抄 app 的 VoiceRecorder,
 * app/src/main/java/com/neethu/aiavatar_sdk/VoiceInput.kt:46-124,只去多语言
 * 文案表):AAC 编码、单声道 16 kHz、MPEG_4(.m4a)容器,落 cacheDir,识别完成后
 * 即删。m4a 是 OpenAI /audio/transcriptions 的官方格式之一(硅基流动同协议
 * 兼容)。
 *
 * PTT 语义(docs/xr-openxr-feasibility.md §5):echoCancellation=true 走
 * VOICE_COMMUNICATION 音源借平台通话链路的硬件 AEC/NS——头显扬声器离麦克风很
 * 近,TTS 出声时 MIC 源无回声抑制;半双工(播放期间忽略 PTT)仍是主防线。
 */
class XrVoiceInput(private val context: Context) {

    private val cacheDir = context.cacheDir
    private var recorder: MediaRecorder? = null
    private var outFile: File? = null

    val isRecording: Boolean get() = recorder != null

    /**
     * 自上次调用以来的峰值绝对幅度(0..32767;未在录=0,官方口径:setAudioSource
     * 之后即可调,首次调用返回 0)。免按说话档轮询喂给 [XrFreeDialogFsm] 做
     * 语音/静默判定;PTT 路径不读它,行为不变。
     */
    fun currentMaxAmplitude(): Int = recorder?.maxAmplitude ?: 0

    /**
     * 开始录音到新临时文件;麦克风被占/权限缺失等失败时抛 [IllegalStateException]
     * (调用方转成可观察错误,不静默)。
     */
    fun start(echoCancellation: Boolean = true): File {
        check(recorder == null) { "recorder already running" }
        val file = File(cacheDir, "xr_voice_input_${System.currentTimeMillis()}.m4a")
        val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        try {
            r.setAudioSource(
                if (echoCancellation) MediaRecorder.AudioSource.VOICE_COMMUNICATION
                else MediaRecorder.AudioSource.MIC
            )
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(16_000)
            r.setAudioEncodingBitRate(32_000)
            r.setAudioChannels(1)
            r.setOutputFile(file.absolutePath)
            r.prepare()
            r.start()
        } catch (t: Throwable) {
            r.release()
            file.delete()
            throw IllegalStateException("录音启动失败: ${t.message}", t)
        }
        recorder = r
        outFile = file
        return file
    }

    /**
     * 停止并返回录音文件;按住太短/无有效采样(stop() 抛 RuntimeException)
     * 返回 null 并清理现场。
     */
    fun stop(): File? {
        val r = recorder ?: return null
        recorder = null
        val file = outFile
        outFile = null
        return try {
            r.stop()
            file
        } catch (_: RuntimeException) {
            file?.delete()
            null
        } finally {
            r.release()
        }
    }

    /** 停止(如还在录)并删除产物(onDestroy 兜底,不留占麦的 recorder)。 */
    fun cancel() {
        stop()?.delete()
    }
}

/** 从文件扩展名推 ASR multipart 所需的 MIME(产物恒 m4a)。 */
fun mimeForFileName(name: String): String = when (File(name).extension.lowercase()) {
    "m4a", "mp4" -> "audio/mp4"
    "wav" -> "audio/wav"
    "mp3" -> "audio/mpeg"
    "amr" -> "audio/amr"
    "ogg", "opus" -> "audio/ogg"
    "webm" -> "audio/webm"
    "flac" -> "audio/flac"
    else -> "application/octet-stream"
}
