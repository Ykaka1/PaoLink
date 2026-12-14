package com.paopao.paolink.audio

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 普通麦克风的音量（照搬 PaoPlay）：车机舱内麦克风比手机小几十 dB。先固定放大 [preGain] 倍再做回声消除和降噪
 * （太小的声音它们会误判），之后把说话声往 [targetRms] 拉，最多再放大 [maxGain] 倍。接近底噪的帧不改增益，
 * 停顿时不会把车里的噪声抬上来。
 */
internal class MicGain(
    private val preGain: Double = 8.0,
    private val targetRms: Double = 3_000.0,
    private val maxGain: Double = 8.0,
) {
    private var gain = 1.0
    val totalGain: Double get() = preGain * gain
    private var noiseFloor = -1.0

    fun preamplify(frame: ShortArray) = scale(frame, preGain)

    /** [hold]：这一帧主要是对方声音的回声，不拿它调增益（否则残留回声被拉大几十倍）。 */
    fun process(frame: ShortArray, hold: Boolean = false) {
        if (frame.isEmpty()) return
        var sumSq = 0.0
        var peak = 0
        for (sample in frame) {
            val v = sample.toInt()
            sumSq += v.toDouble() * v
            peak = maxOf(peak, abs(v))
        }
        val rms = sqrt(sumSq / frame.size)
        // 底噪往下立刻跟，往上每秒约 10%。
        noiseFloor = if (noiseFloor < 0 || rms < noiseFloor) rms else noiseFloor * NOISE_RISE
        if (!hold && rms >= maxOf(MIN_SPEECH_RMS, noiseFloor * SPEECH_OVER_NOISE)) {
            val desired = (targetRms / rms).coerceIn(1.0, maxGain)
            // 大声时快降，小声时慢升，免得一个轻字把下一个字放炸。
            gain += (desired - gain) * if (desired < gain) 0.5 else 0.05
        }
        scale(frame, if (peak > 0) minOf(gain, LIMIT / peak) else gain)
    }

    private fun scale(frame: ShortArray, factor: Double) {
        if (factor == 1.0) return
        for (i in frame.indices) frame[i] = (frame[i] * factor).toInt().coerceIn(-32_768, 32_767).toShort()
    }

    private companion object {
        const val LIMIT = 30_000.0
        const val MIN_SPEECH_RMS = 200.0
        const val SPEECH_OVER_NOISE = 2.0
        const val NOISE_RISE = 1.002
    }
}
