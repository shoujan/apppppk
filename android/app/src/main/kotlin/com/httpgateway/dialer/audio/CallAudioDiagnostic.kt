package com.httpgateway.dialer.audio

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.httpgateway.protocol.BeepPattern
import com.httpgateway.protocol.CallAudioTest
import com.httpgateway.protocol.CaptureResult
import com.httpgateway.protocol.MediaStream
import com.httpgateway.protocol.PcmMeter
import com.httpgateway.protocol.PlaybackResult
import org.json.JSONArray
import org.json.JSONObject

/**
 * Measures, inside the shell-UID process and during a real call, whether this phone gives us the
 * remote party's audio and accepts ours. Opens audio exactly as [CallAudioEngine] does first, then
 * tries the alternatives a phone might need instead. Records loudness figures only, never audio.
 */
class CallAudioDiagnostic(private val context: Context?) {
    private var callId: String? = null
    private var report: JSONObject? = null

    @Volatile
    private var cancelled = false

    @Synchronized
    fun isRunning(): Boolean = callId != null

    /** Result of the last finished run in this process. */
    @Synchronized
    fun report(): JSONObject? = report

    @Synchronized
    fun start(callId: String) {
        check(this.callId == null) { "a call audio test is already running" }
        this.callId = callId
        report = null
        cancelled = false
        Thread({
            val result = JSONObject()
            runCatching { measure(result) }.onFailure {
                Log.w(TAG, "call audio test failed", it)
                result.put("completed", false).put("error", describe(it))
            }
            synchronized(this) {
                report = result
                this.callId = null
            }
        }, "callaudio-diagnostic").start()
    }

    @Synchronized
    fun cancel(callId: String? = null) {
        if (callId == null || callId == this.callId) cancelled = true
    }

    private fun measure(out: JSONObject) {
        out.put("completed", false)
        out.put("helperUid", Process.myUid())
        out.put("permissions", permissions())
        out.put("outputs", devices(AudioManager.GET_DEVICES_OUTPUTS))
        out.put("inputs", devices(AudioManager.GET_DEVICES_INPUTS))

        // Listen first, while the other person talks. Stop at the first way that yields sound.
        val captures = JSONArray().also { out.put("captures", it) }
        var working = CAPTURES.first()
        for (plan in CAPTURES) {
            if (cancelled) return
            val attempt = capture(plan, plan.millis)
            captures.put(attempt)
            if (attempt.getString("result") == CaptureResult.AUDIO.name) {
                working = plan
                break
            }
        }

        // Then beep into the call at both rates, capturing at the same time as a real call would.
        val playbacks = JSONArray().also { out.put("playbacks", it) }
        for ((rate, beeps) in listOf(MediaStream.SAMPLE_RATE to 1, CallAudioTest.FALLBACK_RATE to 2)) {
            if (cancelled) return
            var during: JSONObject? = null
            val listener = Thread { during = capture(working, BEEP_MILLIS) }.apply { start() }
            playbacks.put(play(rate, beeps))
            listener.join(BEEP_MILLIS + 3_000)
            if (!out.has("captureDuringPlayback")) during?.let { out.put("captureDuringPlayback", it) }
            if (rate == MediaStream.SAMPLE_RATE) pause(700)
        }
        out.put("completed", !cancelled)
    }

    @SuppressLint("MissingPermission")
    private fun capture(plan: CapturePlan, millis: Long): JSONObject {
        val out = JSONObject().put("source", plan.name).put("sampleRate", plan.rate)
        var record: AudioRecord? = null
        try {
            val minBuf = AudioRecord.getMinBufferSize(plan.rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val builder = AudioRecord.Builder()
                .setAudioSource(plan.source)
                .setAudioFormat(format(plan.rate, AudioFormat.CHANNEL_IN_MONO))
                .setBufferSizeInBytes(maxOf(minBuf, plan.rate / 25) * 4)
            if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) builder.setContext(context)
            record = builder.build()
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "recording did not start" }

            val meter = PcmMeter(plan.rate)
            val buffer = ShortArray(plan.rate / 50)
            val end = SystemClock.elapsedRealtime() + millis
            var routed = 0
            var silenced = false
            // Non-blocking reads: some phones open the source and then never deliver a frame.
            while (!cancelled && SystemClock.elapsedRealtime() < end) {
                val n = record.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
                if (n < 0) {
                    out.put("readError", n)
                    break
                }
                if (n > 0) meter.add(buffer, n) else Thread.sleep(10)
                record.routedDevice?.let { routed = it.type }
                if (record.activeRecordingConfiguration?.isClientSilenced == true) silenced = true
            }
            val result = meter.result()
            return out.put("result", result.name)
                .put("samples", meter.samples)
                .put("nonZeroSamples", meter.nonZero)
                .put("peak", meter.peak)
                .put("loudestSecondRms", Math.round(meter.loudestSecondRms))
                .put("routedType", routed)
                .put("silencedByAndroid", silenced)
        } catch (e: Exception) {
            return out.put("result", CaptureResult.REFUSED.name).put("error", describe(e))
        } finally {
            record?.let { r ->
                runCatching { r.stop() }
                r.release()
            }
        }
    }

    private fun play(rate: Int, beepsPerGroup: Int): JSONObject {
        val out = JSONObject().put("sampleRate", rate).put("beeps", beepsPerGroup)
        val telephony = devicesStatic(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
            ?: return out.put("result", PlaybackResult.NO_TELEPHONY_OUTPUT.name)
        var track: AudioTrack? = null
        try {
            val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val builder = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(format(rate, AudioFormat.CHANNEL_OUT_MONO))
                .setBufferSizeInBytes(maxOf(minBuf, rate / 25 * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) builder.setContext(context)
            track = builder.build()
            out.put("preferredDeviceAccepted", track.setPreferredDevice(telephony))
            track.play()

            val pattern = BeepPattern(rate, beepsPerGroup)
            val chunk = ShortArray(rate / 50)
            var offset = chunk.size
            var routed = 0
            val started = SystemClock.elapsedRealtime()
            while (!cancelled && SystemClock.elapsedRealtime() - started < BEEP_MILLIS) {
                if (offset == chunk.size) {
                    pattern.fill(chunk)
                    offset = 0
                }
                val n = track.write(chunk, offset, chunk.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                if (n < 0) {
                    out.put("writeError", n)
                    break
                }
                offset += n
                if (n == 0) Thread.sleep(5)
                track.routedDevice?.let { routed = it.type }
                // Never beep out loud on the handset.
                if (routed != 0 && routed != AudioDeviceInfo.TYPE_TELEPHONY) break
            }
            val elapsed = SystemClock.elapsedRealtime() - started
            // The first second is start-up time on some phones, so it isn't expected to be played.
            val expected = (elapsed - 1_000).coerceAtLeast(1) * rate / 1_000
            val played = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            val result = if (out.has("writeError")) {
                PlaybackResult.STALLED
            } else {
                CallAudioTest.playbackResult(routed == AudioDeviceInfo.TYPE_TELEPHONY, expected, played)
            }
            return out.put("result", result.name)
                .put("routedType", routed)
                .put("playedFrames", played)
                .put("expectedFrames", expected)
                .put("underruns", track.underrunCount)
        } catch (e: Exception) {
            return out.put("result", PlaybackResult.REFUSED.name).put("error", describe(e))
        } finally {
            track?.let { t ->
                runCatching {
                    t.pause()
                    t.flush()
                }
                t.release()
            }
        }
    }

    private fun permissions(): JSONObject {
        val out = JSONObject()
        for (name in listOf("CAPTURE_AUDIO_OUTPUT", "MODIFY_PHONE_STATE", "RECORD_AUDIO")) {
            val granted = runCatching {
                context?.checkPermission("android.permission.$name", Process.myPid(), Process.myUid()) ==
                    PackageManager.PERMISSION_GRANTED
            }
            out.put(name, granted.getOrNull() ?: "unknown")
        }
        return out
    }

    private fun devices(flags: Int): JSONArray {
        val out = JSONArray()
        for (device in devicesStatic(flags)) {
            out.put(
                JSONObject()
                    .put("type", device.type)
                    .put("telephony", device.type == AudioDeviceInfo.TYPE_TELEPHONY)
                    .put("sampleRates", JSONArray(device.sampleRates.toList())),
            )
        }
        return out
    }

    /** Same hidden call the audio engine relies on; a phone without it reports no devices. */
    private fun devicesStatic(flags: Int): List<AudioDeviceInfo> = runCatching {
        val method = AudioManager::class.java.getDeclaredMethod("getDevicesStatic", Int::class.javaPrimitiveType)
        method.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        (method.invoke(null, flags) as Array<AudioDeviceInfo>).toList()
    }.onFailure { Log.w(TAG, "getDevicesStatic unavailable", it) }.getOrDefault(emptyList())

    private fun format(rate: Int, channelMask: Int): AudioFormat = AudioFormat.Builder()
        .setSampleRate(rate)
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setChannelMask(channelMask)
        .build()

    private fun pause(millis: Long) {
        val end = SystemClock.elapsedRealtime() + millis
        while (!cancelled && SystemClock.elapsedRealtime() < end) Thread.sleep(50)
    }

    private fun describe(error: Throwable): String =
        "${error.javaClass.simpleName}: ${error.message.orEmpty()}".take(200)

    private class CapturePlan(val name: String, val source: Int, val rate: Int, val millis: Long)

    private companion object {
        const val TAG = "CallAudioDiagnostic"
        const val BEEP_MILLIS = 6_000L

        val CAPTURES = listOf(
            CapturePlan(CallAudioTest.SOURCE_DOWNLINK, MediaRecorder.AudioSource.VOICE_DOWNLINK, MediaStream.SAMPLE_RATE, 8_000),
            CapturePlan(CallAudioTest.SOURCE_DOWNLINK, MediaRecorder.AudioSource.VOICE_DOWNLINK, CallAudioTest.FALLBACK_RATE, 4_000),
            CapturePlan(CallAudioTest.SOURCE_CALL, MediaRecorder.AudioSource.VOICE_CALL, MediaStream.SAMPLE_RATE, 4_000),
        )
    }
}
