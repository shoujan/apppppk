package com.httpgateway.protocol

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CallAudioTestTest {
    private val good = CallAudioFindings(
        completed = true,
        captures = listOf(CaptureAttempt(CallAudioTest.SOURCE_DOWNLINK, 16_000, CaptureResult.AUDIO)),
        playbacks = listOf(PlaybackAttempt(16_000, PlaybackResult.PLAYED), PlaybackAttempt(48_000, PlaybackResult.PLAYED)),
        captureDuringPlayback = CaptureResult.QUIET,
        remoteSpoke = true,
        heard = RemoteHeard.BOTH,
    )

    private fun verdict(f: CallAudioFindings) = CallAudioTest.conclude(f).verdict
    private fun captures(vararg r: CaptureResult) = r.map { CaptureAttempt(CallAudioTest.SOURCE_DOWNLINK, 16_000, it) }

    @Test
    fun `works only when both directions are proven`() {
        assertEquals(CallAudioVerdict.WORKS, verdict(good))
        assertEquals(CallAudioVerdict.INCONCLUSIVE, verdict(good.copy(heard = RemoteHeard.UNKNOWN)))
    }

    @Test
    fun `phone reporting playback is overruled by a silent far end`() {
        assertEquals(CallAudioVerdict.BLOCKED, verdict(good.copy(heard = RemoteHeard.NOTHING)))
    }

    @Test
    fun `silence is blocked only when somebody was talking`() {
        val zeros = good.copy(captures = captures(CaptureResult.ONLY_ZEROS))
        assertEquals(CallAudioVerdict.BLOCKED, verdict(zeros))
        assertEquals(CallAudioVerdict.INCONCLUSIVE, verdict(zeros.copy(remoteSpoke = false)))
        assertEquals(CallAudioVerdict.INCONCLUSIVE, verdict(zeros.copy(remoteSpoke = null)))
    }

    @Test
    fun `refused capture is blocked`() {
        assertEquals(CallAudioVerdict.BLOCKED, verdict(good.copy(captures = captures(CaptureResult.REFUSED), remoteSpoke = null)))
    }

    @Test
    fun `other rates and sources need a change`() {
        assertEquals(CallAudioVerdict.NEEDS_CHANGE, verdict(good.copy(heard = RemoteHeard.DOUBLE_ONLY)))
        assertEquals(CallAudioVerdict.NEEDS_CHANGE, verdict(good.copy(heard = RemoteHeard.CHOPPY)))
        val only48 = captures(CaptureResult.REFUSED) + CaptureAttempt(CallAudioTest.SOURCE_DOWNLINK, 48_000, CaptureResult.AUDIO)
        assertEquals(CallAudioVerdict.NEEDS_CHANGE, verdict(good.copy(captures = only48)))
        assertEquals(CallAudioVerdict.NEEDS_CHANGE, verdict(good.copy(captureDuringPlayback = CaptureResult.NO_SAMPLES)))
    }

    @Test
    fun `a call that ended early proves nothing negative`() {
        val cut = good.copy(completed = false, captures = emptyList(), playbacks = emptyList(), heard = RemoteHeard.NOTHING)
        assertEquals(CallAudioVerdict.INCONCLUSIVE, verdict(cut))
    }

    @Test
    fun `playback refused everywhere is blocked without an answer`() {
        val refused = listOf(PlaybackAttempt(16_000, PlaybackResult.NO_TELEPHONY_OUTPUT))
        assertEquals(CallAudioVerdict.BLOCKED, verdict(good.copy(playbacks = refused, heard = RemoteHeard.UNKNOWN)))
    }

    @Test
    fun `meter tells silence, noise and speech apart`() {
        fun measure(level: Int, count: Int = 16_000): CaptureResult {
            val pcm = ShortArray(count) { (sin(2 * PI * 300 * it / 16_000) * level).toInt().toShort() }
            return PcmMeter(16_000).apply { add(pcm, count) }.result()
        }
        assertEquals(CaptureResult.NO_SAMPLES, measure(0, 0))
        assertEquals(CaptureResult.ONLY_ZEROS, measure(0))
        assertEquals(CaptureResult.QUIET, measure(20))
        assertEquals(CaptureResult.AUDIO, measure(3_000))
        assertEquals(CaptureResult.AUDIO, measure(3_000, 12_000))
    }

    @Test
    fun `stalled and misrouted playback are not counted as played`() {
        assertEquals(PlaybackResult.MISROUTED, CallAudioTest.playbackResult(false, 100, 100))
        assertEquals(PlaybackResult.STALLED, CallAudioTest.playbackResult(true, 100, 20))
        assertEquals(PlaybackResult.PLAYED, CallAudioTest.playbackResult(true, 100, 95))
    }

    @Test
    fun `beep groups differ at any chunk size`() {
        fun beeps(rate: Int, perGroup: Int): Int {
            val pattern = BeepPattern(rate, perGroup)
            val all = (0 until 150).flatMap { ShortArray(rate / 100).also(pattern::fill).toList() } // one 1.5 s group
            return all.chunked(rate / 50).map { c -> c.any { abs(it.toInt()) > 6_000 } }
                .zipWithNext().count { (a, b) -> !a && b } + 1 // the first beep starts at frame 0
        }
        assertEquals(1, beeps(16_000, 1))
        assertEquals(2, beeps(48_000, 2))
        assertTrue(ShortArray(16).also(BeepPattern(16_000, 1)::fill)[0].toInt() == 0)
    }
}
