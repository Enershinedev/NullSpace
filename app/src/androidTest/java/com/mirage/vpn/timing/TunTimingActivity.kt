package com.mirage.vpn.timing

import android.app.Activity
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

/** Run as an Activity in the test APK, outside the target app's instrumentation process. */
class TunTimingActivity : Activity() {
    private var worker: Thread? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = runCatching {
            val uri = URI(intent.getStringExtra("url").orEmpty())
            require(uri.scheme == "https" && uri.host != null && uri.userInfo == null && uri.fragment == null)
            uri.toURL()
        }.getOrNull()
        if (url == null) {
            Log.d(TAG, "stage=INVALID_ENDPOINT")
            finish()
            return
        }
        val connectivity = getSystemService(ConnectivityManager::class.java)
        val originNs = SystemClock.elapsedRealtimeNanos()
        val delayMs = intent.getIntExtra("delay_ms", 0).coerceIn(0, 60_000)
        val requireFailure = intent.getBooleanExtra("require_failure", false)
        val deadlineNs = originNs + TimeUnit.MILLISECONDS.toNanos(delayMs + 60_000L)
        worker = Thread({
            try {
                Log.d(TAG, "stage=TUN_OBSERVER_STARTED atNs=$originNs uid=${android.os.Process.myUid()}")
                Thread.sleep(delayMs.toLong())
                // In recovery runs, require an observed interruption before reporting a response.
                var sawFailure = !requireFailure
                while (!Thread.currentThread().isInterrupted && SystemClock.elapsedRealtimeNanos() < deadlineNs) {
                    val network = connectivity.activeNetwork
                    val startedNs = SystemClock.elapsedRealtimeNanos()
                    val viaVpn = network != null &&
                        connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                    val response = if (viaVpn) {
                        try {
                            request(network.openConnection(url) as HttpsURLConnection)
                        } catch (_: IOException) {
                            false
                        } catch (_: SecurityException) {
                            false
                        }
                    } else false
                    val atNs = SystemClock.elapsedRealtimeNanos()
                    if (response && sawFailure && atNs <= deadlineNs &&
                        !Thread.currentThread().isInterrupted && connectivity.activeNetwork == network
                    ) {
                        Log.d(TAG, "stage=TUN_RESPONSE atNs=$atNs requestNs=$startedNs observerNs=$originNs")
                        return@Thread
                    }
                    if (!response && !sawFailure) {
                        sawFailure = true
                        Log.d(TAG, "stage=TUN_INTERRUPTION atNs=$atNs requestNs=$startedNs")
                    }
                    Thread.sleep(250L)
                }
                if (!Thread.currentThread().isInterrupted) {
                    Log.d(TAG, "stage=TUN_OBSERVER_TIMEOUT atNs=${SystemClock.elapsedRealtimeNanos()} observerNs=$originNs")
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                runOnUiThread { finish() }
            }
        }, "tun-timing").also { it.start() }
    }

    override fun onDestroy() {
        worker?.interrupt()
        super.onDestroy()
    }

    private fun request(connection: HttpsURLConnection): Boolean = try {
        connection.connectTimeout = 1_000
        connection.readTimeout = 1_000
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.setRequestProperty("Connection", "close")
        connection.responseCode == 204
    } finally {
        connection.disconnect()
    }

    private companion object {
        const val TAG = "NullSpaceTunTiming"
    }
}
