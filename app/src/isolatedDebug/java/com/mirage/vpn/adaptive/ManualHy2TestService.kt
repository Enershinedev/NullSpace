package com.mirage.vpn.adaptive

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import com.mirage.vpn.core.Hysteria2Engine
import com.mirage.vpn.data.SocksCredentials
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** Disposable parent for the isolated ARM64 test. No VPN permission or remote endpoint. */
class ManualHy2TestService : Service() {
    private val scope = CoroutineScope(Dispatchers.IO)
    private val engine by lazy { Hysteria2Engine(this) }
    private var socksPort = 0
    private val control = Messenger(Handler(Looper.getMainLooper()) { msg ->
        if (msg.sendingUid == Process.myUid()) {
            when (msg.what) {
                1 -> Process.killProcess(Process.myPid())
                2 -> {
                    val reply = msg.replyTo
                    scope.launch {
                        val ready = runCatching {
                            engine.start("""{"server":"127.0.0.1:1","auth":"synthetic","tls":{"sni":"entry.example"}}""", socksPort).getOrThrow()
                            engine.awaitReady(checkNotNull(engine.socksAuth), 4_000)
                        }.isSuccess
                        reply.send(Message.obtain(null, if (ready) 1 else 0))
                    }
                }
            }
        }
        true
    })

    override fun onBind(intent: Intent): IBinder {
        check(packageName == "com.mirage.vpn.isolated")
        check(android.app.Application.getProcessName() == "$packageName:manualHy2Test")
        val port = intent.getIntExtra("port", 0)
        require(port in 1..65535)
        engine.socksAuth = SocksCredentials(
            port, requireNotNull(intent.getStringExtra("user")), requireNotNull(intent.getStringExtra("password")),
        )
        socksPort = port
        return control.binder
    }

    override fun onDestroy() {
        scope.cancel()
        runBlocking(Dispatchers.IO) { engine.release() }
        super.onDestroy()
    }
}
