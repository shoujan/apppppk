package com.httpgateway.dialer.audio

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import com.httpgateway.dialer.R
import com.httpgateway.dialer.transport.GatewayRuntime
import com.httpgateway.protocol.RemoteHeard

/** The screens of the call audio test: instructions, two questions after the call, the result. */
class CallAudioTestDialogs(private val activity: Activity) {
    private val store = CallAudioTestStore(activity)
    private var showing: AlertDialog? = null

    fun begin() {
        show(
            builder("Test call audio")
                .setMessage(
                    "Use a second phone that you can hold. After you tap Ready, call it from this app and answer it.\n\n" +
                        "1. Keep talking into the second phone until you hear beeps.\n" +
                        "2. Then listen to it: single beeps for 6 seconds, then double beeps for 6 seconds.\n" +
                        "3. Hang up after the double beeps and come back here. If you hear nothing, hang up after 40 seconds.\n\n" +
                        "This phone stays silent during the test. No audio is saved.",
                )
                .setPositiveButton("Ready") { _, _ -> store.arm() }
                .setNegativeButton("Cancel") { _, _ -> store.disarm() },
        )
    }

    /** Call regularly while the screen is open; asks once a test has finished. */
    fun askIfFinished() {
        if (showing?.isShowing == true || activity.isFinishing || !store.needsAnswers()) return
        val answers = arrayOf("Yes", "No")
        show(
            builder("Did somebody talk into the second phone before the beeps?")
                .setCancelable(false)
                .setItems(answers) { _, which -> askHeard(remoteSpoke = which == 0) },
        )
    }

    fun dismiss() {
        showing?.dismiss()
        showing = null
    }

    private fun askHeard(remoteSpoke: Boolean) {
        val options = listOf(
            "Single and double beeps, both clear" to RemoteHeard.BOTH,
            "Only the single beeps were clear" to RemoteHeard.SINGLE_ONLY,
            "Only the double beeps were clear" to RemoteHeard.DOUBLE_ONLY,
            "Beeps, but all broken up" to RemoteHeard.CHOPPY,
            "Nothing" to RemoteHeard.NOTHING,
            "I'm not sure" to RemoteHeard.UNKNOWN,
        )
        show(
            builder("What did you hear on the second phone?")
                .setCancelable(false)
                .setItems(options.map { it.first }.toTypedArray()) { _, which ->
                    store.saveAnswers(remoteSpoke, options[which].second)
                    GatewayRuntime.reportHealthSoon()
                    showResult()
                },
        )
    }

    private fun showResult() {
        val report = store.report() ?: return
        val title = when (store.verdict()) {
            "works" -> "Call audio works on this phone"
            "needs_change" -> "Call audio needs a code change for this phone"
            "blocked" -> "This phone blocks call audio"
            else -> "The test didn't settle it"
        }
        val silent = when (report.optString("callState")) {
            "audio_processing" -> ""
            else -> "\n\nThe phone may not have stayed silent: Android reported the call as \"${report.optString("callState")}\"."
        }
        show(
            builder(title)
                .setMessage("${report.optString("hearing")}\n\n${report.optString("speaking")}$silent")
                .setPositiveButton("Share report") { _, _ -> share(report.toString(2)) }
                .setNegativeButton("Close", null),
        )
    }

    private fun share(text: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        runCatching { activity.startActivity(Intent.createChooser(send, "Share report")) }
    }

    private fun builder(title: String) = AlertDialog.Builder(activity, R.style.Gw_Dialog).setTitle(title)

    private fun show(builder: AlertDialog.Builder) {
        showing = builder.show()
    }
}
