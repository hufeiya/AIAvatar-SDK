package com.neethu.orchestrator.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack

/**
 * [PlaybackQueue] on a dedicated writer thread backed by [AudioTrack].
 *
 * Stop semantics match AIRI's playback manager: `stopAll` clears the waiting
 * queue and pauses+flushes the active track from the calling thread (instant
 * silence), after which the writer loop unwinds and reports the interruption.
 *
 * 空间音频 v1（docs/xr-openxr-feasibility.md §5）：[spatialEnabled] +
 * [spatialPose] 同时就位时按 `CHANNEL_OUT_STEREO` 建 track、写循环按块做
 * 等功率声像+距离衰减（[SpatialPan]）；任一缺席 = 现行单声道路径逐位不变。
 * PCM 语义不变——[PlaybackItem.pcm] 恒为 mono 16-bit，立体声化只发生在写入
 * 面（一 mono 帧 → 一 L/R 帧，不复制不丢弃，帧数口径不变）。
 */
class AudioTrackPlaybackQueue : PlaybackQueue {

    override var listener: PlaybackQueue.Listener? = null

    private val lock = Object()
    private val waiting = ArrayDeque<PlaybackItem>()

    private var writer: Thread? = null
    @Volatile private var stopRequested = false
    @Volatile private var released = false

    // ── 空间音频 v1（§5；xrapp 宿主在 XRFeatureFlags.XR_SPATIAL_AUDIO=true 时
    //    把本队列注入 AvatarSession(playbackQueue=)，并经主线程 tick 喂位姿。
    //    手机路径从不触碰这两个字段——false / 未喂位姿 = 现行单声道逐位不变）──

    /** 空间化总开关（装配期一次，不运行中翻转）；false = 恒走现行单声道路径。 */
    @Volatile var spatialEnabled: Boolean = false

    /**
     * 「虚拟人头相对用户头」的方位/距离快照（§5 原文：方位由主线程 tick 写入
     * `@Volatile` 字段）。主线程 tick 每次构造新的不可变 [SpatialPan.Pose]
     * 发布（整读整用，无撕裂）；写循环**每块**现读做声像。null = 尚未喂过，
     * 起 item 按现行单声道播（未定位不立体声化）。
     */
    @Volatile var spatialPose: SpatialPan.Pose? = null

    private object NoPlayback : ActivePlayback {
        override val item get() = throw IllegalStateException("no active playback")
        override fun positionSeconds() = 0f
    }

    private class TrackPlayback(
        override val item: PlaybackItem,
        val track: AudioTrack,
    ) : ActivePlayback {
        private val timestamp = AudioTimestamp()
        @Volatile var playRequestedAtNanos: Long? = null

        override fun positionSeconds(): Float {
            // The writer thread may release this track concurrently (natural end
            // or interrupt) while FaceDriver still holds us as `activePlayback`;
            // sampling a released track throws IllegalStateException on MIUI,
            // so fall back to "fully played" (viseme mouth closes) instead of
            // crashing the Choreographer.
            val frames = try {
                if (track.getTimestamp(timestamp)) {
                    val elapsedNs = System.nanoTime() - timestamp.nanoTime
                    timestamp.framePosition + elapsedNs * item.sampleRateHz / 1_000_000_000.0
                } else {
                    track.playbackHeadPosition.toDouble()
                }
            } catch (_: IllegalStateException) {
                return item.pcm.size.toFloat() / item.sampleRateHz
            }
            return (frames / item.sampleRateHz).toFloat()
                .coerceIn(0f, item.pcm.size.toFloat() / item.sampleRateHz)
        }
    }

    @Volatile private var activePlayback: ActivePlayback? = null

    override fun active(): ActivePlayback? = activePlayback?.takeIf { it !== NoPlayback }

    data class PlaybackStart(
        val playRequestedAtNanos: Long,
        val headObservedAtNanos: Long,
        val presentationEstimateNanos: Long?,
    )

    /** Observe a positive playback head without extrapolating the lip-sync clock. */
    fun observeStart(playback: ActivePlayback): PlaybackStart? {
        val current = activePlayback as? TrackPlayback ?: return null
        if (current !== playback) return null
        val playRequestedAt = current.playRequestedAtNanos ?: return null
        return try {
            if (current.track.playbackHeadPosition <= 0) return null
            val observedAt = System.nanoTime()
            val timestamp = AudioTimestamp()
            val presentationEstimate = if (current.track.getTimestamp(timestamp) &&
                timestamp.framePosition in 1L..current.item.pcm.size.toLong()
            ) {
                val estimatedAt = timestamp.nanoTime - timestamp.framePosition * 1_000_000_000L / current.item.sampleRateHz
                estimatedAt.takeIf { it >= playRequestedAt }
            } else null
            if (activePlayback === current) PlaybackStart(playRequestedAt, observedAt, presentationEstimate) else null
        } catch (_: IllegalStateException) {
            null
        }
    }

    init {
        startWriter()
    }

    override fun enqueue(item: PlaybackItem) {
        if (released) return
        synchronized(lock) {
            waiting.addLast(item)
            lock.notifyAll()
        }
    }

    override fun stopAll(reason: String) {
        stopAndFlush()
    }

    private fun stopAndFlush(expected: PlaybackItem? = null): Boolean {
        synchronized(lock) {
            waiting.clear()
            stopRequested = true
            lock.notifyAll()
        }
        // Pause and discard the active track's queued audio on the calling thread.
        val current = activePlayback as? TrackPlayback ?: return false
        return try {
            current.track.pause()
            current.track.flush()
            expected === current.item && current.track.playState == AudioTrack.PLAYSTATE_PAUSED
        } catch (_: IllegalStateException) {
            false
        }
    }

    override fun release() {
        releaseWithTrackCut(null)
    }

    /** Report whether the expected track acknowledged pause and flush. */
    fun releaseWithTrackCut(expected: PlaybackItem?): Boolean {
        val confirmed = stopAndFlush(expected)
        released = true
        writer?.interrupt()
        return confirmed
    }

    private fun startWriter() {
        writer = Thread({
            writeLoop()
        }, "avatar-playback").apply {
            priority = Thread.MAX_PRIORITY - 1
            start()
        }
    }

    private fun writeLoop() {
        while (!released) {
            val item: PlaybackItem?
            var stopSeen = false
            synchronized(lock) {
                while (waiting.isEmpty() && !stopRequested && !released) {
                    try {
                        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                        (lock as Object).wait()
                    } catch (_: InterruptedException) {
                        // release() interrupts the writer as its shutdown signal
                        // (released is set first). An uncaught InterruptedException
                        // here is a FATAL crash on avatar-playback (seen live when
                        // a config rebuild closed the session mid-wait) — unwind quietly.
                        return
                    }
                }
                stopSeen = stopRequested
                item = waiting.removeFirstOrNull()
            }
            when {
                item != null -> playItem(item)
                stopSeen -> {
                    synchronized(lock) { stopRequested = false }
                    listener?.onPlaybackInterrupted(null)
                }
                else -> Unit // released
            }
        }
    }

    private fun playItem(item: PlaybackItem) {
        // 通道数按 item 起播瞬间定死（整段必须一致，中途换配置会撕裂流）：
        // 开关 on 且位姿已喂 → 立体声按块声像；否则现行单声道。增益在写循环
        // 内每块重读 @Volatile 位姿（§5「写循环里每一块按方位角做声像」）。
        val stereo = spatialEnabled && spatialPose != null
        val track = createTrack(item.sampleRateHz, stereo) ?: run {
            listener?.onPlaybackEnded(item) // treat as failed-silent end
            return
        }
        val playback = TrackPlayback(item, track)
        activePlayback = playback
        listener?.onPlaybackStarted(item)

        val chunkFrames = 4096
        // 立体声块缓冲/增益表整 item 复用（单声道路径不分配，保持现状零开销）
        val stereoBlock = if (stereo) ShortArray(chunkFrames * 2) else null
        val panGains = if (stereo) FloatArray(2) else null

        var interrupted = false
        try {
            playback.playRequestedAtNanos = System.nanoTime()
            track.play()
            val pcm = item.pcm
            var offset = 0
            while (offset < pcm.size) {
                if (stopRequested || released) {
                    interrupted = true
                    break
                }
                val n = minOf(chunkFrames, pcm.size - offset)
                val written = if (stereo) {
                    writeStereoBlock(track, pcm, offset, n, stereoBlock!!, panGains!!)
                } else {
                    track.write(pcm, offset, n, AudioTrack.WRITE_BLOCKING)
                }
                if (written < 0) break
                // 单声道：write 计数 = 帧。立体声：write 计数 = short，而一 mono
                // 帧 → 一 L/R 帧（不复制不丢弃）→ playbackHead 的帧数口径不变，
                // 口型时钟（positionSeconds）不受影响（§5 原文约束）。立体声
                // write 返回恒偶（帧=4 字节），奇数只可能是通道错配，按失败断。
                if (stereo && (written and 1) != 0) break
                offset += if (stereo) written shr 1 else written
            }
            if (!interrupted) {
                // WRITE_BLOCKING returning only means the PCM reached the track's
                // internal buffer (~0.1-0.3s at 16 kHz) — stop()+release() right
                // away destroys the track with that tail still unplayed, clipping
                // the sentence's last syllable. Let the head drain to the end first.
                drainPlayback(track, item)
                if (stopRequested || released) interrupted = true
            }
            if (!interrupted) {
                track.stop() // everything played by now; stop is lifecycle bookkeeping
            }
        } catch (_: IllegalStateException) {
            // Track already torn down by stopAll — treat as interrupted.
            interrupted = true
        } finally {
            try {
                track.release()
            } catch (_: IllegalStateException) {
            }
            activePlayback = null
        }

        if (interrupted) {
            listener?.onPlaybackInterrupted(item)
            synchronized(lock) {
                waiting.clear()
                stopRequested = false
            }
        } else {
            listener?.onPlaybackEnded(item)
        }
    }

    /**
     * Block until every frame of [item] has left the speaker: poll the playback
     * head until it reaches the end of the PCM (a ~20 ms epsilon absorbs the
     * mixer's position granularity — inaudible), then return. The deadline is
     * generous but bounded so a wedged audio device can only delay the queue by
     * ~1.5 s, never hang it.
     */
    private fun drainPlayback(track: AudioTrack, item: PlaybackItem) {
        val totalFrames = item.pcm.size
        val epsilon = item.sampleRateHz / 50
        val firstHead = try {
            track.playbackHeadPosition
        } catch (_: IllegalStateException) {
            return
        }
        val remainingMs = (totalFrames - firstHead).coerceAtLeast(0) * 1000L / item.sampleRateHz
        val deadlineNs = System.nanoTime() + (remainingMs + 1_500) * 1_000_000L
        while (!stopRequested && !released) {
            val head = try {
                track.playbackHeadPosition
            } catch (_: IllegalStateException) {
                return
            }
            if (head >= totalFrames - epsilon || System.nanoTime() >= deadlineNs) return
            try {
                Thread.sleep(10)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    /**
     * 立体声块：mono 帧 `[offset, offset+frames)` 按当前方位铺成 L/R 帧写入
     * [track]。增益每块现读 [spatialPose]（§5 每块声像；极小概率在此间隙被
     * 清空 = 用居中缺省过渡，不崩）。一 mono 帧 → 一 L/R 帧，产出帧数与 mono
     * 相同 → playbackHead / drainPlayback / positionSeconds 口径全不变。
     * 返回 [AudioTrack.write] 的 **short** 计数（立体声下 ≠ 帧数，调用方折算）。
     */
    private fun writeStereoBlock(
        track: AudioTrack,
        pcm: ShortArray,
        offset: Int,
        frames: Int,
        block: ShortArray,
        gains: FloatArray,
    ): Int {
        val pose = spatialPose ?: SpatialPan.Pose.CENTER
        SpatialPan.gains(pose, gains)
        var o = 0
        for (i in 0 until frames) {
            val s = pcm[offset + i]
            // 增益 ∈ [0,1]（SpatialPan.gains 保证）→ 乘积不越 Short 界；coerce
            // 是对浮点边界的显式护栏。toInt() 向零取整，两侧对称无直流偏置。
            block[o++] = (s * gains[0]).toInt().coerceIn(-32768, 32767).toShort()
            block[o++] = (s * gains[1]).toInt().coerceIn(-32768, 32767).toShort()
        }
        return track.write(block, 0, frames * 2, AudioTrack.WRITE_BLOCKING)
    }

    /**
     * [stereo] = false 与空间化收口前**逐位一致**（CHANNEL_OUT_MONO、同参同序
     * 同缓冲公式）；true = §5 空间音频 v1 的 CHANNEL_OUT_STEREO——其余参数同
     * 公式。注：立体声帧 4 字节，同字节缓冲的时长减半（~0.1-0.3s → 减半），
     * WRITE_BLOCKING 节拍与 drain 的 20ms 轮询容差不受影响。
     */
    private fun createTrack(sampleRateHz: Int, stereo: Boolean): AudioTrack? = try {
        val channelMask =
            if (stereo) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRateHz,
            channelMask,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4096)
        AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
            AudioFormat.Builder()
                .setSampleRate(sampleRateHz)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(channelMask)
                .build(),
            minBuf * 2,
            AudioTrack.MODE_STREAM,
            AudioManager.AUDIO_SESSION_ID_GENERATE,
        )
    } catch (_: UnsupportedOperationException) {
        null
    }
}
