package org.cutefish.android

import android.app.*
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class SessionService : Service() {
    enum class State { STOPPED, STARTING, RUNNING, STOPPING, FAILED }

    companion object {
        private val executor = Executors.newSingleThreadExecutor()
        private val main = Handler(Looper.getMainLooper())
        var state = State.STOPPED
            private set
        var observer: ((State) -> Unit)? = null

        /** Última causa de fallo ("título del paso: mensaje"); la muestra la actividad con reintento. */
        var lastFailure: String? = null
            private set

        /** Manager de la sesión activa, para los informes de la UI (fotograma / foco de audio). */
        @Volatile private var active: SessionManager? = null
        fun notifyFirstFrame() { active?.notifyFirstFrame() }
        fun notifyAudioFocus(granted: Boolean) { active?.notifyAudioFocus(granted) }

        // Sondas del motor AAudio estáticas: no dependen de ninguna instancia.
        // @JvmStatic es obligatorio: sin él JNI buscaría
        // Java_org_cutefish_android_SessionService_00024Companion_audioProbe,
        // y audio.cpp define el símbolo de la clase externa.
        @JvmStatic external fun audioProbe(): Boolean
        @JvmStatic external fun audioChannels(): Int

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
    private val deviceStatus by lazy { AndroidDeviceStatus(this, File(filesDir, "desktop/run/android-status")) }
    private var destroyed = false

    @Volatile private var manager: SessionManager? = null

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
        lastFailure = null
        val diagnostic = BuildConfig.DEBUG && intent?.getBooleanExtra("diagnostics", false) == true
        if (!diagnostic) {
            desktop.debian.startNetworkTracking()
            trackingDebianNetwork = true
            deviceStatus.start()
            statusStarted = true
        }
        val path = File(filesDir, "display_daemon.sock").absolutePath
        executor.execute {
            val result = runCatching {
                if (diagnostic) diagnosticSession(path) else session(path)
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

    /** Ruta de diagnóstico (solo debug): prueba de transporte, no es una sesión. */
    private fun diagnosticSession(path: String) {
        check(openDaemon(path))
        checkProtocol(path)
        closeDaemon()
        check(openDaemon(path))
        System.loadLibrary("transport_test")
        val line = checkTransport(path)
        check(line == 0) { "transport.cpp:$line" }
        Log.i("Cutefish", "Transport OK: buffer, generation, fence, PRESENTED")
        closeDaemon()
        check(openDaemon(path))
    }

    /**
     * Sesión real: los 16 pasos vía [SessionManager]. El estado RUNNING se publica
     * de forma progresiva cuando el compositor existe (paso 8 OK), para que la
     * superficie sea visible, AnlandView se conecte como consumidor y fluyan los
     * fotogrames que confirma el paso 10 (primer fotograma real).
     */
    private fun session(path: String) {
        val session = SessionManager(this, desktop, object : SessionManager.Hooks {
            // Receptores explícitos: la llamada sin calificar resolvería al miembro
            // del propio objeto (recursión infinita).
            override fun openDaemon(path: String) = this@SessionService.openDaemon(path)
            override fun closeDaemon() = this@SessionService.closeDaemon()
            override fun audioProbe() = SessionService.audioProbe()
            override fun audioChannels() = SessionService.audioChannels()
        })
        manager = session
        active = session
        session.onEvent = { event ->
            Log.i(SessionManager.TAG,
                "${event.id.number}/16 ${event.id.title}: ${event.status} — ${event.message}")
            if (event.id == StepId.COMPOSITOR && event.status == StepStatus.OK) {
                val child = session.compositorProcess
                main.post { if (!destroyed && state == State.STARTING) publish(State.RUNNING) }
                // Vigilante de salida: si el compositor muere, la sesión falla.
                thread(isDaemon = true) {
                    child?.waitFor()
                    main.post {
                        if (!destroyed && state == State.RUNNING) {
                            Log.e("Cutefish", "El compositor terminó")
                            lastFailure = "Cutefish compositor: el proceso terminó"
                            publish(State.FAILED)
                            stopSelf()
                        }
                    }
                }
            }
        }
        when (session.run()) {
            SessionManager.Result.OK -> Unit
            SessionManager.Result.FAILED -> {
                val failed = session.snapshot().lastOrNull {
                    it.status == StepStatus.FAILED || it.status == StepStatus.RETRY
                }
                lastFailure = failed?.let { "${it.id.title}: ${it.message}" }
                    ?: "fallo en el arranque de la sesión"
                throw IllegalStateException(lastFailure)
            }
            SessionManager.Result.ABORTED -> Log.i("Cutefish", "sesión abortada (servicio detenido)")
        }
    }

    private var starting = false
    private var trackingDebianNetwork = false
    private var statusStarted = false

    override fun onDestroy() {
        if (trackingDebianNetwork) desktop.debian.stopNetworkTracking()
        if (statusStarted) deviceStatus.stop()
        destroyed = true
        active = null
        manager?.stop() // Síncrono: despierta las esperas del worker.
        publish(State.STOPPING)
        executor.execute {
            desktop.stop()
            closeDaemon()
            main.post { if (state == State.STOPPING) publish(State.STOPPED) }
        }
        super.onDestroy()
    }
}
