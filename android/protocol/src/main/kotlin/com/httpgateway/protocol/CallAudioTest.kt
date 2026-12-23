package com.httpgateway.protocol

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Decides whether this phone can carry call audio, from what the shell helper measured during a
 * real call plus what the person on the other phone heard. No Android types, so it is unit-tested.
 */
enum class CaptureResult {
    /** The phone refused to open or start this source. */
    REFUSED,
    /** Opened, but delivered no samples. */
    NO_SAMPLES,
    /** Delivered digital silence only: typical when the phone hides call audio. */
    ONLY_ZEROS,
    /** Real samples, but nothing as loud as speech. */
    QUIET,
    AUDIO,
}

enum class PlaybackResult {
    NO_TELEPHONY_OUTPUT,
    REFUSED,
    /** Went to another output (e.g. the speaker) instead of the call. */
    MISROUTED,
    /** Routed to the call, but the phone did not consume the audio at real-time speed. */
    STALLED,
    /** The phone consumed it. Only the other phone can confirm it was heard. */
    PLAYED,
}

/** Single beeps are played at 16 kHz (what OpenLine uses), double beeps at 48 kHz. */
enum class RemoteHeard { BOTH, SINGLE_ONLY, DOUBLE_ONLY, CHOPPY, NOTHING, UNKNOWN }

enum class CallAudioVerdict { WORKS, NEEDS_CHANGE, BLOCKED, INCONCLUSIVE }

data class CaptureAttempt(val source: String, val sampleRate: Int, val result: CaptureResult)

data class PlaybackAttempt(val sampleRate: Int, val result: PlaybackResult)

data class CallAudioFindings(
    /** False when the call ended, or the helper stopped, before all steps ran. */
    val completed: Boolean,
    val captures: List<CaptureAttempt>,
    val playbacks: List<PlaybackAttempt>,
    /** Capture running at the same time as playback; null when it was not tried. */
    val captureDuringPlayback: CaptureResult?,
    /** Whether somebody talked on the other phone before the beeps; null when unanswered. */
    val remoteSpoke: Boolean?,
    val heard: RemoteHeard,
)

data class CallAudioConclusion(val verdict: CallAudioVerdict, val hearing: String, val speaking: String)

object CallAudioTest {
    const val SOURCE_DOWNLINK = "VOICE_DOWNLINK"
    const val SOURCE_CALL = "VOICE_CALL"
    const val FALLBACK_RATE = 48_000

    /** Loudest-second RMS that counts as speech on a phone line (16-bit scale). */
    const val SPEECH_RMS = 150.0

    fun conclude(f: CallAudioFindings): CallAudioConclusion {
        val (hearing, hearingText) = hearing(f)
        val (speaking, speakingText) = speaking(f)
        val both = listOf(hearing, speaking)
        val verdict = when {
            CallAudioVerdict.BLOCKED in both -> CallAudioVerdict.BLOCKED
            CallAudioVerdict.INCONCLUSIVE in both -> CallAudioVerdict.INCONCLUSIVE
            CallAudioVerdict.NEEDS_CHANGE in both -> CallAudioVerdict.NEEDS_CHANGE
            else -> CallAudioVerdict.WORKS
        }
        return CallAudioConclusion(verdict, hearingText, speakingText)
    }

    private fun hearing(f: CallAudioFindings): Pair<CallAudioVerdict, String> {
        val working = f.captures.filter { it.result == CaptureResult.AUDIO }
        val asIs = working.any { it.source == SOURCE_DOWNLINK && it.sampleRate == MediaStream.SAMPLE_RATE }
        return when {
            working.isNotEmpty() && f.captureDuringPlayback in setOf(CaptureResult.REFUSED, CaptureResult.NO_SAMPLES) ->
                CallAudioVerdict.NEEDS_CHANGE to "The caller can be heard, but not while the agent is talking."
            asIs -> CallAudioVerdict.WORKS to "The caller was captured the way OpenLine does it."
            working.isNotEmpty() -> CallAudioVerdict.NEEDS_CHANGE to
                "The caller was captured only with ${working.first().source} at ${working.first().sampleRate} Hz, which OpenLine does not use yet."
            f.captures.isEmpty() || !f.completed ->
                CallAudioVerdict.INCONCLUSIVE to "The call ended before listening was fully tested."
            f.captures.any { it.result == CaptureResult.QUIET } ->
                CallAudioVerdict.INCONCLUSIVE to "Only faint sound was captured. Repeat with somebody talking on the other phone."
            f.captures.any { it.result == CaptureResult.ONLY_ZEROS } && f.remoteSpoke != true ->
                CallAudioVerdict.INCONCLUSIVE to "Only silence was captured, and it isn't certain anybody was talking."
            else -> CallAudioVerdict.BLOCKED to "This phone does not give OpenLine the caller's voice."
        }
    }

    private fun speaking(f: CallAudioFindings): Pair<CallAudioVerdict, String> = when (f.heard) {
        RemoteHeard.BOTH, RemoteHeard.SINGLE_ONLY ->
            CallAudioVerdict.WORKS to "The other phone heard audio sent the way OpenLine does it."
        RemoteHeard.DOUBLE_ONLY ->
            CallAudioVerdict.NEEDS_CHANGE to "The other phone heard only the $FALLBACK_RATE Hz audio; OpenLine sends ${MediaStream.SAMPLE_RATE} Hz."
        RemoteHeard.CHOPPY ->
            CallAudioVerdict.NEEDS_CHANGE to "Audio reached the other phone, but broken up."
        RemoteHeard.NOTHING ->
            if (f.completed) {
                CallAudioVerdict.BLOCKED to "The other phone heard nothing: this phone does not put OpenLine's audio into the call."
            } else {
                CallAudioVerdict.INCONCLUSIVE to "The call ended before speaking was fully tested."
            }
        RemoteHeard.UNKNOWN ->
            if (f.completed && f.playbacks.isNotEmpty() && f.playbacks.none { it.result == PlaybackResult.PLAYED }) {
                CallAudioVerdict.BLOCKED to "This phone refused to play audio into the call."
            } else {
                CallAudioVerdict.INCONCLUSIVE to "Nobody confirmed what the other phone heard."
            }
    }

    /** Compares the frames the device reports as played with real time. */
    fun playbackResult(routedToCall: Boolean, expectedFrames: Long, playedFrames: Long): PlaybackResult = when {
        !routedToCall -> PlaybackResult.MISROUTED
        playedFrames < expectedFrames * 7 / 10 -> PlaybackResult.STALLED
        else -> PlaybackResult.PLAYED
    }
}

/** Running loudness figures for one capture. Keeps no audio. */
class PcmMeter(private val sampleRate: Int) {
    var samples = 0L
        private set
    var nonZero = 0L
        private set
    var peak = 0
        private set
    var loudestSecondRms = 0.0
        private set

    private var windowSum = 0.0
    private var windowSamples = 0

    fun add(pcm: ShortArray, count: Int) {
        for (i in 0 until count) {
            val value = pcm[i].toInt()
            if (value != 0) nonZero++
            peak = maxOf(peak, abs(value))
            windowSum += value.toDouble() * value
            if (++windowSamples == sampleRate) closeWindow()
        }
        samples += count
    }

    fun result(): CaptureResult {
        // A trailing part-second counts once it is long enough to be meaningful.
        if (windowSamples >= sampleRate / 2) closeWindow()
        return when {
            samples == 0L -> CaptureResult.NO_SAMPLES
            nonZero == 0L -> CaptureResult.ONLY_ZEROS
            loudestSecondRms >= CallAudioTest.SPEECH_RMS -> CaptureResult.AUDIO
            else -> CaptureResult.QUIET
        }
    }

    private fun closeWindow() {
        loudestSecondRms = maxOf(loudestSecondRms, sqrt(windowSum / windowSamples))
        windowSum = 0.0
        windowSamples = 0
    }
}

/** Groups of one or two 1 kHz beeps, repeated every 1.5 s, that can be told apart by ear. */
class BeepPattern(private val sampleRate: Int, private val beepsPerGroup: Int) {
    private var frame = 0L

    fun fill(out: ShortArray) {
        val group = sampleRate * 3L / 2
        val slot = sampleRate * 35L / 100
        val beep = sampleRate / 5L
        val ramp = sampleRate / 200L
        for (i in out.indices) {
            val inGroup = frame % group
            val inSlot = inGroup % slot
            out[i] = if (inGroup / slot < beepsPerGroup && inSlot < beep) {
                val envelope = min(1.0, min(inSlot, beep - 1 - inSlot).toDouble() / ramp)
                (sin(2 * PI * TONE_HZ * inSlot / sampleRate) * AMPLITUDE * envelope).toInt().toShort()
            } else {
                0
            }
            frame++
        }
    }

    private companion object {
        const val TONE_HZ = 1_000
        const val AMPLITUDE = 12_000
    }
}
