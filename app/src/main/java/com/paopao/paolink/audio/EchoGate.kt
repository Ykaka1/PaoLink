package com.paopao.paolink.audio

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Speex 之后的残留回声压制（照搬 PaoPlay 1.0.37，零跑 8295 上微信回声明显变小）。
 *
 * 这台车 Speex 只消掉 6–14 dB（车机均衡、多个喇叭，喇叭放出来的已不是我们手上的原声），光看它消了多少判断不准。
 * 所以对方说话时（及说完后 [HANGOVER_MILLIS] 的余音）先学「喇叭→麦克风」的耦合，麦克风没比耦合预计的回声
 * 响 [DOUBLE_TALK] 倍就当回声压到 [ECHO_FLOOR]；司机同时说话时麦克风明显更响，放行。
 */
internal class EchoGate(sampleRate: Int, frameSamples: Int) {
    private val hangoverFrames = (HANGOVER_MILLIS * sampleRate / 1000 / frameSamples.coerceAtLeast(1)).coerceAtLeast(1)
    private val recentRef = DoubleArray(hangoverFrames)
    private var recentAt = 0
    private var farEndFrames = 0
    private var inRms = 0.0
    private var refPeak = 0.0
    /** 回声帧上「麦克风电平/对方电平」；学到之前为负。 */
    private var coupling = -1.0
    private var attenuation = 1.0
    private var target = 1.0
    private var farEndCount = 0
    private var gatedCount = 0
    private var reductionSum = 0.0

    fun before(frame: ShortArray, reference: ShortArray) {
        inRms = rms(frame)
        val refRms = rms(reference)
        farEndFrames = if (refRms >= FAR_END_RMS) hangoverFrames else (farEndFrames - 1).coerceAtLeast(0)
        recentRef[recentAt] = refRms
        recentAt = (recentAt + 1) % recentRef.size
        refPeak = recentRef.max()
    }

    /** 对方正在说话时返回 true。 */
    fun after(frame: ShortArray): Boolean {
        val farEnd = farEndFrames > 0
        if (!farEnd || inRms <= 0.0) {
            target = 1.0
            return farEnd
        }
        val outRms = rms(frame)
        val cancelled = outRms < inRms * ECHO_RATIO
        val ratio = inRms / refPeak.coerceAtLeast(1.0)
        if (cancelled) {
            coupling = if (coupling < 0) ratio else coupling + (ratio - coupling) * if (ratio < coupling) 0.3 else 0.05
        }
        val driverTalking = coupling >= 0 && ratio > coupling * DOUBLE_TALK
        target = if (cancelled || !driverTalking) ECHO_FLOOR else 1.0
        farEndCount++
        if (target < 1.0) gatedCount++
        reductionSum += 20 * log10(inRms / outRms.coerceAtLeast(1.0))
        return farEnd
    }

    fun apply(frame: ShortArray) {
        // 一两帧内压下去，放开也快，司机接话的第一个字不被吃掉。
        attenuation += (target - attenuation) * if (target < attenuation) 0.6 else 0.5
        if (attenuation < 0.999) {
            for (i in frame.indices) frame[i] = (frame[i] * attenuation).toInt().toShort()
        }
    }

    fun summary(): String? {
        if (farEndCount == 0) return null
        val message = "echo gate farEndFrames=$farEndCount gated=$gatedCount " +
            "cancellerDb=${String.format(java.util.Locale.ROOT, "%.1f", reductionSum / farEndCount)} " +
            "coupling=${String.format(java.util.Locale.ROOT, "%.3f", coupling)}"
        farEndCount = 0
        gatedCount = 0
        reductionSum = 0.0
        return message
    }

    private fun rms(samples: ShortArray): Double {
        if (samples.isEmpty()) return 0.0
        var sumSq = 0.0
        for (v in samples) sumSq += v.toDouble() * v
        return sqrt(sumSq / samples.size)
    }

    private companion object {
        const val FAR_END_RMS = 100.0
        const val HANGOVER_MILLIS = 450
        const val ECHO_RATIO = 0.7
        const val ECHO_FLOOR = 0.06
        const val DOUBLE_TALK = 3.0
    }
}
