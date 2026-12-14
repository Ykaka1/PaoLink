package com.paopao.paolink.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.lang.reflect.Field
import java.lang.reflect.Method
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 接管 SDK 的车机麦克风录音（tools/build-sdk.sh 改的字节码：SDK 不再自己查询、建录音器，
 * CarAudioRecorder.run() 一开头就交给 [capture]）。
 *
 * SDK 打电话用「通话」音源单声道录，零跑 8295 这样录出来全是 0；单声道 16k 的参数查询还卡死过车机音频服务。
 * 所以和 PaoPlay 在这台车上验证过的一样，先用普通麦克风双声道录再合成单声道，打不开才退到单声道和 SDK 原来的音源。
 * 普通麦克风没有系统的回声消除和音量调节，自己补：先放大 8 倍 → Speex 回声消除+降噪 → 自动增益。
 */
object CarMic {
    const val TAG = "PaoLinkMic"
    private const val ECHO_TAIL_MILLIS = 250
    private const val ECHO_LEAD_NS = 30_000_000L
    private const val LEVEL_REPORT_MILLIS = 5_000

    /** 由 SDK 录音线程调用，总是返回 true（SDK 自己没建录音器，它原来的循环不能再跑）。出任何错都不能抛回 SDK。 */
    @JvmStatic
    fun capture(recorder: Any): Boolean {
        val sdk = try {
            SdkRecorder(recorder)
        } catch (error: Throwable) {
            Log.e(TAG, "SDK recorder layout changed; microphone unavailable", error)
            return true
        }
        try {
            Session(sdk).run()
        } catch (error: Throwable) {
            Log.e(TAG, "microphone capture failed", error)
        } finally {
            sdk.finish()
        }
        return true
    }

    /** SDK 录音器（闭源、未混淆）的字段，都按名字反射拿。 */
    private class SdkRecorder(private val target: Any) {
        private val type = target.javaClass
        private val running: Field = field("mIsRunning")
        private val record: Field = field("mAudioRecord")
        private val canceler: Field = field("mCanceler")
        private val callback: Any = field("mAudioCallback").get(target)!!
        private val deliver: Method = callback.javaClass.methods.first {
            it.name == "onCarCallDataCallback" && it.parameterTypes.size == 2
        }.apply { isAccessible = true }
        val sampleRate: Int
        val channel: Int
        val source: Int

        init {
            val config = field("mAudioConfig").get(target)!!
            sampleRate = config.javaClass.getMethod("getSampleRate").invoke(config) as Int
            channel = config.javaClass.getMethod("getChannel").invoke(config) as Int
            source = config.javaClass.getMethod("getSource").invoke(config) as Int
        }

        private fun field(name: String): Field = type.getDeclaredField(name).apply { isAccessible = true }

        val isRunning: Boolean get() = running.getBoolean(target)

        fun send(samples: ShortArray, count: Int) {
            deliver.invoke(callback, samples, count)
        }

        /** 等同 SDK 循环结束时的收尾。 */
        fun finish() {
            runCatching {
                (record.get(target) as? AudioRecord)?.release()
                record.set(target, null)
                (canceler.get(target) as? android.media.audiofx.AudioEffect)?.release()
                canceler.set(target, null)
            }
            runCatching { running.setBoolean(target, false) }
        }
    }

    private class Session(private val sdk: SdkRecorder) {
        private val rate = sdk.sampleRate
        /** 手机要的声道数：普通电话要 8k 双声道。都按单声道处理，要双声道时左右复制一份。 */
        private val outChannels = if (sdk.channel == AudioFormat.CHANNEL_IN_STEREO) 2 else 1
        private val frame = ShortArray(rate / 50)
        private var recorder: AudioRecord? = null
        private var captureChannels = 1
        private var echo: SpeexEcho? = null
        private var gain: MicGain? = null
        private val reference = ShortArray(rate / 50)
        private var clock: CaptureClock? = null
        private val gate = EchoGate(rate, rate / 50)

        fun run() {
            open()
            val current = recorder ?: run {
                Log.e(TAG, "no microphone could be opened")
                return
            }
            gain = MicGain()
            echo = SpeexEcho.create(frame.size, rate, ECHO_TAIL_MILLIS)
            clock = CaptureClock(rate)
            CallPlayback.start(rate)
            Log.i(TAG, "start rate=$rate out=$outChannels capture=$captureChannels sdkSource=${sdk.source} echo=${echo != null}")
            current.startRecording()
            val level = Level(rate * LEVEL_REPORT_MILLIS / 1000)
            val read = ShortArray(rate / 50 * captureChannels)
            var filled = 0
            try {
                while (sdk.isRunning) {
                    var count = current.read(read, 0, read.size)
                    if (count < 0) {
                        Log.e(TAG, "read failed code=$count")
                        break
                    }
                    if (count == 0) {
                        Thread.sleep(5)
                        continue
                    }
                    if (captureChannels == 2) count = downmix(read, count)
                    clock?.read(current, count)
                    level.offer(read, count)
                    var offset = 0
                    while (offset < count) {
                        val copied = minOf(frame.size - filled, count - offset)
                        read.copyInto(frame, filled, offset, offset + copied)
                        filled += copied
                        offset += copied
                        if (filled == frame.size) {
                            process(clock?.frameEndNs(offset, count))
                            send()
                            filled = 0
                        }
                    }
                    level.report(gain)?.let { message ->
                        Log.i(TAG, message)
                        gate.summary()?.let { Log.i(TAG, it) }
                    }
                }
            } finally {
                runCatching { current.stop() }
                current.release()
                recorder = null
                echo?.close()
                CallPlayback.stop()
                Log.i(TAG, "stop")
            }
        }

        private fun send() {
            if (outChannels == 1) {
                sdk.send(frame.copyOf(), frame.size)
                return
            }
            val stereo = ShortArray(frame.size * 2)
            for (i in frame.indices) {
                stereo[2 * i] = frame[i]
                stereo[2 * i + 1] = frame[i]
            }
            sdk.send(stereo, stereo.size)
        }

        private fun process(frameEndNs: Long?) {
            val currentGain = gain ?: return
            currentGain.preamplify(frame)
            val canceller = echo
            var farEnd = false
            if (canceller != null && frameEndNs != null) {
                CallPlayback.read(reference, frameEndNs + ECHO_LEAD_NS)
                gate.before(frame, reference)
                if (!canceller.process(frame, reference)) {
                    canceller.close()
                    echo = null
                }
                farEnd = gate.after(frame)
            }
            currentGain.process(frame, hold = farEnd)
            if (echo != null) gate.apply(frame)
        }

        /**
         * 先普通麦克风双声道（零跑上唯一稳的组合）；被别的应用（容器里高德/百度唤醒词）占着就加入它那一路，
         * 再试单声道，最后才是 SDK 原来的音源（零跑上录出来是 0）。
         */
        private fun open() {
            recorder = create(MediaRecorder.AudioSource.MIC, 2)
            if (recorder != null) {
                captureChannels = 2
                return
            }
            val stereo = AudioFormat.CHANNEL_IN_STEREO
            val min = AudioRecord.getMinBufferSize(rate, stereo, AudioFormat.ENCODING_PCM_16BIT)
            recorder = SharedMic.open(
                MediaRecorder.AudioSource.MIC, rate, stereo,
                maxOf(min * 2, rate / 50 * 2 * 2 * 4), TAG,
            )
            if (recorder != null) {
                captureChannels = 2
                return
            }
            val attempts = listOf(
                MediaRecorder.AudioSource.MIC to 1,
                sdk.source to 1,
            ).distinct()
            for ((source, channels) in attempts) {
                recorder = create(source, channels)
                if (recorder != null) {
                    captureChannels = channels
                    if (source != MediaRecorder.AudioSource.MIC) Log.w(TAG, "fell back to SDK source=$source")
                    return
                }
            }
        }

        @SuppressLint("MissingPermission")
        private fun create(source: Int, channels: Int): AudioRecord? {
            val mask = if (channels == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
            val min = AudioRecord.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) {
                Log.w(TAG, "source=$source channels=$channels unsupported ($min)")
                return null
            }
            return try {
                AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(mask)
                            .build(),
                    )
                    .setBufferSizeInBytes(maxOf(min * 2, rate / 50 * 2 * channels * 4))
                    .build()
                    .let { record ->
                        if (record.state == AudioRecord.STATE_INITIALIZED) record else null.also { record.release() }
                    }
            } catch (error: Exception) {
                Log.w(TAG, "source=$source channels=$channels failed: ${error.message}")
                null
            }
        }

        /** 交错双声道合成单声道放在前面，返回单声道样点数。 */
        private fun downmix(pcm: ShortArray, count: Int): Int {
            val frames = count / 2
            for (i in 0 until frames) pcm[i] = ((pcm[2 * i] + pcm[2 * i + 1]) shr 1).toShort()
            return frames
        }
    }

    /** 每个录到的样点在 System.nanoTime 时钟上是什么时候听到的；没有录音时间戳时按 20ms 延迟估。 */
    private class CaptureClock(private val sampleRate: Int) {
        private val timestamp = android.media.AudioTimestamp()
        private var samplesRead = 0L
        private var lastReadEndNs = 0L

        fun read(recorder: AudioRecord, samples: Int) {
            samplesRead += samples
            val stamped = runCatching {
                recorder.getTimestamp(timestamp, android.media.AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
            }.getOrDefault(false)
            lastReadEndNs = if (stamped && timestamp.nanoTime > 0) {
                timestamp.nanoTime + (samplesRead - timestamp.framePosition) * 1_000_000_000L / sampleRate
            } else {
                System.nanoTime() - 20_000_000L
            }
        }

        /** 本次读到的 [readCount] 个样点里，第 [intoRead] 个结束时的录音时间。 */
        fun frameEndNs(intoRead: Int, readCount: Int): Long =
            lastReadEndNs - (readCount - intoRead).coerceAtLeast(0) * 1_000_000_000L / sampleRate
    }

    /** 普通麦克风放大前的峰值和均方根，每 5 秒打一行。 */
    private class Level(private val window: Int) {
        private var samples = 0
        private var peak = 0
        private var sumSq = 0.0

        fun offer(pcm: ShortArray, count: Int) {
            for (i in 0 until count) {
                val v = pcm[i].toInt()
                peak = maxOf(peak, abs(v))
                sumSq += v.toDouble() * v
            }
            samples += count
        }

        fun report(gain: MicGain?): String? {
            if (samples < window) return null
            val message = "level peak=$peak rms=${sqrt(sumSq / samples).toInt()} " +
                "gain=${gain?.let { String.format(java.util.Locale.ROOT, "%.1f", it.totalGain) } ?: "none"}"
            samples = 0
            peak = 0
            sumSq = 0.0
            return message
        }
    }
}
