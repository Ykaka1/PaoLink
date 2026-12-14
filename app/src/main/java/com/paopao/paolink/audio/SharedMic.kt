package com.paopao.paolink.audio

import android.annotation.SuppressLint
import android.app.Application
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Build
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * 别的应用正开着同一路麦克风时，加入它的录音会话一起录。
 *
 * 零跑 8295 的音频驱动同一个音源只让开一次（日志 `The source(1) has been occupied`）：容器里高德/百度的
 * 唤醒词一直开着普通麦克风，我们再开一个就建不出来，只能退到通话音源，录出来全是 0，对方听不到。
 * 用对方的会话号建录音器，系统会复用已经开着的那一路，两边都有声（2026-12-06 实车：8k/16k/24k/48k 都行）。
 * 会话号设置是隐藏接口；在容器里本来就放开了，容器外靠 HiddenApiBypass。
 */
internal object SharedMic {
    private const val TAG = "SharedMic"

    @SuppressLint("MissingPermission")
    fun open(source: Int, sampleRate: Int, channelMask: Int, bufferBytes: Int, tag: String = TAG): AudioRecord? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        val sessions = try {
            val audio = application()?.getSystemService(AudioManager::class.java) ?: return null
            audio.activeRecordingConfigurations
                .filter { it.clientAudioSource == source && it.clientAudioSessionId > 0 }
                .map { it.clientAudioSessionId }
                .distinct()
        } catch (error: Throwable) {
            Log.w(tag, "shared microphone: cannot list recordings", error)
            return null
        }
        if (sessions.isEmpty()) {
            Log.i(tag, "shared microphone: nobody else is recording source=$source")
            return null
        }
        for (session in sessions) {
            val recorder = try {
                val builder = AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(channelMask)
                            .build(),
                    )
                    .setBufferSizeInBytes(bufferBytes)
                setSessionId(builder, session)
                builder.build()
            } catch (error: Throwable) {
                Log.w(tag, "shared microphone: session=$session failed: $error")
                continue
            }
            if (recorder.state == AudioRecord.STATE_INITIALIZED) {
                Log.i(tag, "shared microphone: joined session=$session source=$source rate=$sampleRate")
                return recorder
            }
            recorder.release()
            Log.w(tag, "shared microphone: session=$session did not initialize")
        }
        return null
    }

    private fun setSessionId(builder: AudioRecord.Builder, session: Int) {
        try {
            AudioRecord.Builder::class.java.getMethod("setSessionId", Int::class.javaPrimitiveType)
                .invoke(builder, session)
        } catch (_: NoSuchMethodException) {
            HiddenApiBypass.invoke(AudioRecord.Builder::class.java, builder, "setSessionId", session)
        }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun application(): Application? = runCatching {
        Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as Application?
    }.getOrNull()
}
