package org.cutefish.android

import android.app.*
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.util.concurrent.Executors

class SessionService : Service() {
    enum class State { STOPPED, STARTING, RUNNING, STOPPING, FAILED }

    companion object {
        private val executor = Executors.newSingleThreadExecutor()
        private val main = Handler(Looper.getMainLooper())
        var state = State.STOPPED
            private set
        var observer: ((State) -> Unit)? = null
        init { System.loadLibrary("cutefish") }

        private fun publish(next: State) {
            state = next
            Log.i("Cutefish", next.name)
            observer?.invoke(next)
        }
    }

    private external fun openDaemon(path: String): Boolean
    private external fun closeDaemon()
    private external fun checkTransport(path: String): Int
    private val desktop by lazy { Desktop(this) }
    private var destroyed = false

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(
            "session", "Sesión de Cutefish", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        startForeground(1, Notification.Builder(this, "session")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Cutefish").setContentText("Servicio de pantalla Anland")
            .setContentIntent(open).setOngoing(true).build())
        publish(State.STARTING)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (state != State.STARTING || starting) return START_NOT_STICKY
        starting = true
        val diagnostic = BuildConfig.DEBUG && intent?.getBooleanExtra("diagnostics", false) == true
        val path = File(filesDir, "display_daemon.sock").absolutePath
        executor.execute {
            val result = runCatching {
                check(openDaemon(path))
                if (diagnostic) {
                    checkProtocol(path)
                    closeDaemon()
                    check(openDaemon(path))
                    System.loadLibrary("transport_test")
                    val line = checkTransport(path)
                    check(line == 0) { "transport.cpp:$line" }
                    Log.i("Cutefish", "Transport OK: buffer, generation, fence, PRESENTED")
                    closeDaemon()
                    check(openDaemon(path))
                } else {
                    desktop.prepare()
                    val child = desktop.launch("cutefish-compositor", "--backend", "anland",
                        "--socket", "cutefish-0", "--no-xwayland")
                    kotlin.concurrent.thread(isDaemon = true) {
                        child.waitFor()
                        main.post { if (!destroyed) { publish(State.FAILED); stopSelf() } }
                    }
                }
            }
            result.exceptionOrNull()?.let { Log.e("Cutefish", "Error de Anland", it) }
            main.post {
                if (!destroyed) {
                    if (result.isSuccess) publish(State.RUNNING)
                    else {
                        publish(State.FAILED)
                        stopSelf()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private var starting = false

    override fun onDestroy() {
        destroyed = true
        val failed = state == State.FAILED
        if (!failed) publish(State.STOPPING)
        executor.execute {
            desktop.stop()
            closeDaemon()
            main.post { if (state == State.STOPPING) publish(State.STOPPED) }
        }
        super.onDestroy()
    }
}
