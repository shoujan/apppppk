package com.httpgateway.dialer.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.httpgateway.dialer.BuildConfig
import com.httpgateway.protocol.CallAudioConclusion
import com.httpgateway.protocol.CallAudioFindings
import com.httpgateway.protocol.CallAudioTest
import com.httpgateway.protocol.CaptureAttempt
import com.httpgateway.protocol.CaptureResult
import com.httpgateway.protocol.PlaybackAttempt
import com.httpgateway.protocol.PlaybackResult
import com.httpgateway.protocol.RemoteHeard
import org.json.JSONArray
import org.json.JSONObject

/** The call audio test: armed for the next call, then its report. Holds no numbers or credentials. */
class CallAudioTestStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("call_audio_test", Context.MODE_PRIVATE)

    fun arm() = prefs.edit().putLong(KEY_ARMED_AT, System.currentTimeMillis()).apply()

    fun disarm() = prefs.edit().remove(KEY_ARMED_AT).apply()

    /** True once per [arm]; expires so a forgotten test doesn't take over a customer's call later. */
    fun takeArmed(): Boolean {
        val armedAt = prefs.getLong(KEY_ARMED_AT, 0)
        if (armedAt == 0L) return false
        disarm()
        return System.currentTimeMillis() - armedAt in 0..ARMED_FOR_MS
    }

    /** Stores what the helper measured; the questions to the user are still open. */
    fun saveMeasured(helperReport: JSONObject, callState: String?) {
        val report = JSONObject()
            .put("model", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("chip", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else Build.HARDWARE)
            .put("android", Build.VERSION.RELEASE)
            .put("build", Build.DISPLAY)
            .put("appVersion", BuildConfig.VERSION_NAME)
            // "audio_processing" = the handset stays silent; "active" = the phone refused that mode.
            .put("callState", callState ?: "unknown")
            .put(
                "canRestartAfterReboot",
                appContext.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED,
            )
            .put("measured", helperReport)
        prefs.edit().putString(KEY_REPORT, report.toString()).putBoolean(KEY_OPEN, true).apply()
    }

    /** True while a finished run still needs the user's answers. */
    fun needsAnswers(): Boolean = prefs.getBoolean(KEY_OPEN, false)

    fun saveAnswers(remoteSpoke: Boolean?, heard: RemoteHeard) {
        val report = report() ?: return
        report.put("remoteSpoke", remoteSpoke ?: JSONObject.NULL).put("remoteHeard", heard.name)
        val conclusion = conclude(report)
        report.put("verdict", conclusion.verdict.name)
            .put("hearing", conclusion.hearing)
            .put("speaking", conclusion.speaking)
        prefs.edit().putString(KEY_REPORT, report.toString()).putBoolean(KEY_OPEN, false).apply()
    }

    fun report(): JSONObject? = prefs.getString(KEY_REPORT, null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    /** For the health report: lower-case verdict of the last answered test. */
    fun verdict(): String? = report()?.optString("verdict")?.takeIf { it.isNotEmpty() }?.lowercase()

    private fun conclude(report: JSONObject): CallAudioConclusion {
        val measured = report.optJSONObject("measured") ?: JSONObject()
        return CallAudioTest.conclude(
            CallAudioFindings(
                completed = measured.optBoolean("completed"),
                captures = measured.optJSONArray("captures").objects().map {
                    CaptureAttempt(it.getString("source"), it.getInt("sampleRate"), CaptureResult.valueOf(it.getString("result")))
                },
                playbacks = measured.optJSONArray("playbacks").objects().map {
                    PlaybackAttempt(it.getInt("sampleRate"), PlaybackResult.valueOf(it.getString("result")))
                },
                captureDuringPlayback = measured.optJSONObject("captureDuringPlayback")
                    ?.let { CaptureResult.valueOf(it.getString("result")) },
                remoteSpoke = if (report.isNull("remoteSpoke")) null else report.getBoolean("remoteSpoke"),
                heard = RemoteHeard.valueOf(report.getString("remoteHeard")),
            ),
        )
    }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).map(::getJSONObject)

    private companion object {
        const val KEY_ARMED_AT = "armed_at"
        const val KEY_REPORT = "report"
        const val KEY_OPEN = "needs_answers"
        const val ARMED_FOR_MS = 5 * 60_000L
    }
}
