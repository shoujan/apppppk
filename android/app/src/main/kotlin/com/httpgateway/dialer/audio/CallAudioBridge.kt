package com.httpgateway.dialer.audio

import android.content.Context
import android.util.Log
import com.httpgateway.dialer.config.GatewayConfigStore
import com.httpgateway.dialer.shell.ShellClient
import com.httpgateway.dialer.shell.ShellLauncher
import com.httpgateway.dialer.telecom.CallRegistry
import com.httpgateway.dialer.transport.GatewayRuntime
import com.httpgateway.protocol.MediaStream
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * App side of call audio: tells the shell server which call to stream. Audio itself flows
 * directly between the shell server and the gateway; it never passes through this process.
 */
object CallAudioBridge {
    private const val TAG = "CallAudioBridge"
    private const val TEST_TIMEOUT_SECONDS = 60

    enum class Status { SETUP_REQUIRED, STOPPED, READY }

    private val worker = Executors.newSingleThreadExecutor { Thread(it, "callaudio-bridge") }

    @Volatile
    private var appContext: Context? = null

    /** Why the last call had no audio; null once a call streams. Sent in the health report. */
    @Volatile
    var lastError: String? = null
        private set

    /** Call taken over by the call audio test. Only touched on [worker]. */
    private var testedCallId: String? = null

    fun initialize(context: Context) {
        appContext = context.applicationContext
        worker.execute { ShellLauncher.ensureRunning(context.applicationContext) }
    }

    /** Blocking (local socket); call off the main thread. */
    fun status(context: Context): Status = when {
        ShellClient(context).isRunning() -> Status.READY
        !ShellLauncher.isPaired(context) -> Status.SETUP_REQUIRED
        else -> Status.STOPPED
    }

    fun restart(context: Context, onResult: (ShellLauncher.Result) -> Unit) {
        worker.execute {
            ShellClient(context).exit()
            Thread.sleep(300)
            onResult(ShellLauncher.ensureRunning(context.applicationContext))
        }
    }

    /** Call became ACTIVE: stream its audio. */
    fun onCallActive(callId: String) {
        val context = appContext ?: return
        worker.execute {
            if (testedCallId == callId) return@execute
            if (CallAudioTestStore(context).takeArmed()) testCall(context, callId) else streamCall(context, callId)
        }
    }

    private fun streamCall(context: Context, callId: String) {
        val config = GatewayConfigStore(context).load()
        if (config.wsUrl.isBlank() || config.deviceToken.isBlank()) return
        val launch = ShellLauncher.ensureRunning(context)
        if (launch != ShellLauncher.Result.Running) {
            Log.w(TAG, "call audio unavailable for $callId: $launch")
            reportError("helper not running: $launch")
            return
        }
        val reply = ShellClient(context).start(
            callId = callId,
            mediaUrl = MediaStream.deviceMediaUrl(config.wsUrl, callId),
            deviceId = config.deviceId,
            deviceToken = config.deviceToken,
        )
        Log.i(TAG, "start $callId -> $reply")
        reportError(errorIn(reply))
    }

    /** Runs the call audio test on this call, then hands the call to normal streaming. */
    private fun testCall(context: Context, callId: String) {
        val store = CallAudioTestStore(context)
        val launch = ShellLauncher.ensureRunning(context)
        val error = if (launch == ShellLauncher.Result.Running) {
            errorIn(ShellClient(context).diagnose(callId))
        } else {
            "helper not running: $launch"
        }
        if (error != null) {
            store.saveMeasured(JSONObject().put("completed", false).put("error", error), null)
            streamCall(context, callId)
            return
        }
        testedCallId = callId
        Thread({
            var callState: String? = null
            var report: JSONObject? = null
            for (second in 1..TEST_TIMEOUT_SECONDS) {
                Thread.sleep(1_000)
                CallRegistry.get(callId)?.let(CallRegistry::stateWireName)
                    ?.takeIf { it == "active" || it == "audio_processing" }?.let { callState = it }
                val reply = ShellClient(context).diagnosis() ?: continue
                if (reply.optBoolean("running")) continue
                report = reply.optJSONObject("report")
                break
            }
            store.saveMeasured(report ?: JSONObject().put("completed", false).put("error", "no result from the helper"), callState)
            worker.execute {
                if (testedCallId != callId) return@execute // the call has ended
                testedCallId = null
                streamCall(context, callId)
            }
        }, "callaudio-test").start()
    }

    private fun errorIn(reply: JSONObject?): String? = when {
        reply == null -> "no reply from the helper"
        reply.optBoolean("ok") -> null
        else -> reply.optString("error", "unknown error")
    }

    private fun reportError(error: String?) {
        if (error == lastError) return
        lastError = error
        GatewayRuntime.reportHealthSoon()
    }

    fun onCallEnded(callId: String) {
        val context = appContext ?: return
        worker.execute {
            if (testedCallId == callId) testedCallId = null
            ShellClient(context).stop(callId)
        }
    }
}
