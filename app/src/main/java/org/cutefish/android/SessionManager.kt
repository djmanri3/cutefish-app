package org.cutefish.android

import android.content.Context
import android.system.Os
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Ejecuta los 16 pasos de arranque (contrato en session-manager/README.md y
 * [SessionSteps]) sobre un único hilo worker. Política: verificación real o el
 * paso no pasa; no hay esperas fijas entre pasos, solo esperas con plazo sobre
 * condiciones reales (socket, proceso vivo, latch de fotograma, contador de
 * audio). [stop] cancela de forma síncrona: despierta las esperas externas y
 * el worker devuelve [Result.ABORTED] sin registrar más eventos.
 */
class SessionManager(
    private val context: Context,
    private val desktop: Desktop,
    private val hooks: Hooks,
) {
    /** Frontera JNI, propiedad de [SessionService]. */
    interface Hooks {
        fun openDaemon(path: String): Boolean
        fun closeDaemon()
        fun audioProbe(): Boolean
        fun audioChannels(): Int
    }

    enum class Result { OK, FAILED, ABORTED }

    companion object {
        const val TAG = "CutefishSession"
        private const val MAX_ATTEMPTS = 3
        private const val LOG_LIMIT = 512 * 1024L
        private val REQUIRED_ENV = listOf(
            "HOME", "TMPDIR", "XDG_RUNTIME_DIR", "LANG", "XDG_SESSION_TYPE",
            "XDG_CURRENT_DESKTOP", "XDG_SESSION_DESKTOP", "WAYLAND_DISPLAY",
            "QT_QPA_PLATFORM", "GDK_BACKEND", "ANLAND_SOCKET", "ANLAND_AUDIO",
        )
    }

    private val lock = ReentrantLock()

    /** Señal de espera: la despiertan los informes de la UI y [stop]. */
    private val gate = lock.newCondition()

    @Volatile private var stopped = false
    private var shutdownHook: Thread? = null

    /** Proceso del compositor lanzado; lo observa el vigilante de salida del servicio. */
    @Volatile var compositorProcess: Process? = null
        private set

    private val logFile = File(context.filesDir, "session.log")
    private val history = mutableListOf<StepEvent>()

    @Volatile private var firstFrame = false
    @Volatile private var audioFocus = false

    /** Recibe cada evento de paso en el hilo del manager. */
    var onEvent: ((StepEvent) -> Unit)? = null

    // ---- Informes externos de la UI (AnlandView vía SessionService) ----

    fun notifyFirstFrame() {
        lock.lock()
        try { firstFrame = true; gate.signalAll() } finally { lock.unlock() }
    }

    fun notifyAudioFocus(granted: Boolean) {
        lock.lock()
        try { audioFocus = granted; gate.signalAll() } finally { lock.unlock() }
    }

    /** Cancelación síncrona del servicio: despierta esperas; no se publica nada más. */
    fun stop() {
        lock.lock()
        try { stopped = true; gate.signalAll() } finally { lock.unlock() }
    }

    fun snapshot(): List<StepEvent> = synchronized(history) { history.toList() }

    // ---- Bucle principal ----

    fun run(): Result {
        val steps = listOf<Pair<StepId, () -> StepOutcome>>(
            StepId.INSTALL to ::stepInstall,
            StepId.DAEMON to ::stepDaemon,
            StepId.AUDIO_BRIDGE to ::stepAudioBridge,
            StepId.DEBIAN_ENV to ::stepDebianEnv,
            StepId.RUNTIME_DIR to ::stepRuntimeDir,
            StepId.DBUS to ::stepDbus,
            StepId.PIPEWIRE to ::stepPipeWire,
            StepId.COMPOSITOR to ::stepCompositor,
            StepId.DESKTOP_COMPONENTS to ::stepDesktopComponents,
            StepId.FIRST_FRAME to ::stepFirstFrame,
            StepId.STABILIZE to ::stepStabilize,
            StepId.AUDIO_ROUTE to ::stepAudioRoute,
            StepId.CLIPBOARD to { StepOutcome.Skipped(
                "la UI bidireccional es fase 9; el canal CLIPBOARD del daemon y el backend ya operan (fase 4)") },
            StepId.INPUT to { StepOutcome.Skipped(
                "el enrutado táctil/puntero está activo vía AnlandView (fases 4–5); gestos, teclado físico y clic derecho se refinan en fase 9") },
            StepId.BACKGROUND to ::stepBackground,
            StepId.SHUTDOWN_READY to ::stepShutdownReady,
        )
        for ((id, step) in steps) {
            if (stopped) return Result.ABORTED
            var attempt = 1
            while (true) {
                log("paso ${id.number} (${id.title}) — intento $attempt")
                val outcome = try {
                    step()
                } catch (t: Throwable) {
                    if (stopped) return Result.ABORTED
                    Log.e(TAG, "paso ${id.name} con excepción", t)
                    StepOutcome.Fail("excepción: ${t.message ?: t.javaClass.simpleName}")
                }
                // Un stop() durante el paso aborta sin registrar el resultado.
                if (stopped) return Result.ABORTED
                record(StepEvent(id, statusOf(outcome), outcome.message, attempt))
                when (outcome) {
                    is StepOutcome.Ok, is StepOutcome.Degraded, is StepOutcome.Skipped -> break
                    is StepOutcome.Fail -> return Result.FAILED
                    is StepOutcome.Retry -> {
                        if (attempt >= MAX_ATTEMPTS) return Result.FAILED
                        if (!backoff(attempt)) return Result.ABORTED
                        attempt++
                    }
                }
            }
        }
        log("sesión lista: 16 pasos completados")
        return Result.OK
    }

    /** Retroceso exponencial (1 s, 2 s) entre reintentos; false si [stop] lo interrumpió. */
    private fun backoff(attempt: Int): Boolean {
        val deadline = System.currentTimeMillis() + (1000L shl (attempt - 1))
        while (!stopped && System.currentTimeMillis() < deadline) {
            lock.lock()
            try {
                if (stopped) return false
                gate.await(200, TimeUnit.MILLISECONDS)
            } finally {
                lock.unlock()
            }
        }
        return !stopped
    }

    /** Espera con plazo sobre una condición real; false al agotarse el plazo o con stop(). */
    private fun awaitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        lock.lock()
        try {
            while (true) {
                if (stopped) return false
                if (condition()) return true
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0) return false
                gate.await(remaining.coerceAtMost(250), TimeUnit.MILLISECONDS)
            }
        } finally {
            lock.unlock()
        }
    }

    // ---- Pasos ----

    private fun stepInstall(): StepOutcome = try {
        desktop.prepare()
        val problems = desktop.verify()
        if (problems.isEmpty()) StepOutcome.Ok("payload extraído y verificado")
        else StepOutcome.Retry("payload incompleto: ${problems.joinToString("; ")}")
    } catch (t: Throwable) {
        StepOutcome.Retry("preparación fallida: ${t.message ?: t.javaClass.simpleName}")
    }

    private fun stepDaemon(): StepOutcome {
        val path = File(context.filesDir, "display_daemon.sock")
        return try {
            when {
                !hooks.openDaemon(path.absolutePath) -> StepOutcome.Retry("openDaemon() rechazado por el JNI")
                !path.exists() -> StepOutcome.Retry("socket ${path.name} aún no existe")
                else -> StepOutcome.Ok("daemon vivo, socket presente")
            }
        } catch (t: Throwable) {
            StepOutcome.Retry("daemon no disponible: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun stepAudioBridge(): StepOutcome {
        desktop.audioEnabled = hooks.audioProbe()
        return if (desktop.audioEnabled) StepOutcome.Ok("motor AAudio verificado (salida silenciosa S16LE 2 ch)")
        else StepOutcome.Degraded("motor AAudio no disponible; la sesión continúa sin audio")
    }

    private fun stepDebianEnv(): StepOutcome {
        val env = desktop.environment()
        val missing = REQUIRED_ENV.filter { env[it].isNullOrEmpty() }
        if (missing.isNotEmpty()) return StepOutcome.Fail("entorno sin claves requeridas: ${missing.joinToString()}")
        val problems = mutableListOf<String>()
        for (key in listOf("XKB_CONFIG_ROOT", "FONTCONFIG_FILE", "__EGL_VENDOR_LIBRARY_FILENAMES")) {
            val f = File(env.getValue(key))
            if (!f.exists() || !f.canRead()) problems += "$key inaccesible (${f.path})"
        }
        fun writable(dir: File, key: String) {
            if (!dir.isDirectory) { problems += "$key no es directorio (${dir.path})"; return }
            val probe = File(dir, ".cutefish-write-probe")
            try {
                probe.writeText("ok")
                probe.delete()
            } catch (t: Throwable) {
                problems += "$key no escribible (${t.message ?: t.javaClass.simpleName})"
            }
        }
        writable(File(env.getValue("HOME")), "HOME")
        writable(File(env.getValue("TMPDIR")), "TMPDIR")
        if (problems.isNotEmpty()) return StepOutcome.Retry(problems.joinToString("; "))
        return try {
            desktop.debian.prepare(env)
            StepOutcome.Ok("Debian y APT listos en el terminal")
        } catch (e: Exception) {
            Log.e(TAG, "No se pudo preparar Debian", e)
            StepOutcome.Degraded("Debian no disponible: ${e.message}")
        }
    }

    private fun stepRuntimeDir(): StepOutcome {
        val dir = desktop.runtimeDir()
        return try {
            dir.mkdirs()
            Os.chmod(dir.path, 448) // 0700
            val probe = File(dir, ".cutefish-runtime-probe")
            probe.writeText("ok")
            val readable = probe.readText() == "ok"
            probe.delete()
            if (readable) StepOutcome.Ok("XDG_RUNTIME_DIR listo (${dir.path}, 0700)")
            else StepOutcome.Retry("XDG_RUNTIME_DIR no verificable (lectura fallida)")
        } catch (t: Throwable) {
            StepOutcome.Retry("XDG_RUNTIME_DIR: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun stepDbus(): StepOutcome {
        val socket = File(desktop.runtimeDir(), "bus")
        socket.delete()
        return try {
            val child = desktop.launch("dbus-daemon", "--nofork", "--nopidfile",
                "--config-file=${File(context.filesDir, "desktop/session-bus.conf").path}",
                "--address=unix:path=${socket.path}")
            val ready = awaitUntil(8000) { socket.exists() || !child.isAlive }
            when {
                !ready -> StepOutcome.Retry("timeout esperando el bus de sesión")
                !child.isAlive -> StepOutcome.Retry("dbus-daemon terminó: ${desktop.recentOutput().takeLast(400)}")
                else -> StepOutcome.Ok("bus D-Bus de sesión disponible en ${socket.path}")
            }
        } catch (t: Throwable) {
            StepOutcome.Retry("no se pudo arrancar D-Bus: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun stepPipeWire(): StepOutcome {
        val run = desktop.runtimeDir()
        for ((name, socket) in listOf("pipewire" to "pipewire-0", "pipewire-pulse" to "pulse/native")) {
            val child = desktop.launch(name)
            if (!awaitUntil(8000) { !child.isAlive || File(run, socket).exists() } || !child.isAlive)
                return StepOutcome.Degraded("$name no disponible: ${desktop.recentOutput().takeLast(400)}")
        }
        desktop.launch("wireplumber", "-p", "policy")
        return StepOutcome.Ok("PipeWire y PulseAudio escuchan en sockets privados")
    }

    private fun stepCompositor(): StepOutcome {
        val socket = File(desktop.runtimeDir(), "cutefish-0")
        return try {
            // Modo gráfico (Settings): DRIVER prueba VirGL (virpipe); SYSTEM omite
            // el servidor y el compositor arranca con llvmpipe (environment()).
            val driver = Settings.graphics(context) == GraphicsMode.DRIVER
            desktop.gpuEnabled = driver && runCatching {
                val server = desktop.startGpu()
                if (!awaitUntil(3000) { desktop.gpuSocket.exists() || !server.isAlive } || !server.isAlive)
                    return@runCatching false
                desktop.gpuEnabled = true
                val probe = desktop.launch("gpu-probe")
                val ready = probe.waitFor(10, TimeUnit.SECONDS) && probe.exitValue() == 0
                if (!ready) {
                    probe.destroyForcibly()
                    server.destroy()
                }
                ready
            }.getOrDefault(false)
            log("modo gráfico: ${if (driver) "drivers (VirGL)" else "sistema (software)"}; " +
                "gpuEnabled=${desktop.gpuEnabled}")
            // Escala (DPI, Settings): --scale del compositor (1.0 = 96 DPI base).
            val scale = (Settings.scale(context) * Settings.renderScale(context)).coerceAtLeast(1.0f)
            val scaleArgs = if (scale > 1.0f) listOf("--scale", scale.toString()) else emptyList()
            val child = desktop.launch("cutefish-compositor", "--backend", "anland",
                "--socket", "cutefish-0", "--no-xwayland", *scaleArgs.toTypedArray())
            compositorProcess = child
            log("compositor lanzado: cutefish-compositor --backend anland --socket cutefish-0 " +
                "--no-xwayland" + scaleArgs.joinToString(separator = " ", prefix = " "))
            // Sin reintento: un segundo lanzamiento sería incorrecto. Plazo 60 s.
            val ready = awaitUntil(60_000) { socket.exists() || !child.isAlive }
            when {
                !ready -> StepOutcome.Fail("timeout de 60 s esperando el socket Wayland ${socket.path}")
                !child.isAlive -> {
                    val detail = desktop.recentOutput().takeIf { it.isNotBlank() }?.let { ": $it" }.orEmpty()
                    StepOutcome.Fail("el compositor terminó antes de crear el socket (código ${child.exitValue()})$detail")
                }
                else -> StepOutcome.Ok("compositor vivo, socket Wayland ${socket.path}")
            }
        } catch (t: Throwable) {
            StepOutcome.Fail("lanzamiento fallido: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun stepDesktopComponents(): StepOutcome {
        val problems = desktop.verify()
        val child = compositorProcess
        val socket = File(desktop.runtimeDir(), "cutefish-0")
        return when {
            problems.isNotEmpty() -> StepOutcome.Fail("componentes del shell ausentes: ${problems.joinToString("; ")}")
            child == null -> StepOutcome.Fail("compositor no lanzado")
            !child.isAlive -> StepOutcome.Fail("el compositor murió: ${desktop.recentOutput()}")
            !socket.exists() -> StepOutcome.Fail("socket Wayland desaparecido")
            else -> StepOutcome.Ok("shell/menubar y shell/controlcenter presentes; compositor vivo con bus D-Bus")
        }
    }

    private fun stepFirstFrame(): StepOutcome {
        // Plazo 90 s; el timeout falla (reintentar triplicaría la espera).
        val ok = awaitUntil(90_000) { firstFrame }
        return when {
            ok -> try {
                // A socket file appears before the compositor accepts clients.
                // Wait for its first frame before connecting the appearance service.
                val services = desktop.launch("cutefish-services")
                if (awaitUntil(3000) { !services.isAlive })
                    StepOutcome.Degraded("cutefish-services terminó: ${desktop.recentOutput().takeLast(400)}")
                else StepOutcome.Ok("primer fotograma presentado; servicio de apariencia activo")
            } catch (e: Exception) {
                StepOutcome.Degraded("primer fotograma presentado; servicio de apariencia no disponible: ${e.message}")
            }
            else -> StepOutcome.Fail("timeout de 90 s esperando el primer fotograma real")
        }
    }

    private fun stepStabilize(): StepOutcome {
        val child = compositorProcess ?: return StepOutcome.Fail("compositor no lanzado")
        val socket = File(desktop.runtimeDir(), "cutefish-0")
        return when {
            child.waitFor(5, TimeUnit.SECONDS) ->
                StepOutcome.Fail("el compositor murió tras el primer fotograma: ${desktop.recentOutput()}")
            !socket.exists() -> StepOutcome.Fail("socket Wayland desaparecido durante la estabilización")
            else -> StepOutcome.Ok("compositor estable 5 s tras el primer fotograma")
        }
    }

    private fun stepAudioRoute(): StepOutcome {
        if (!desktop.audioEnabled) return StepOutcome.Degraded("sin ruta de audio porque AAudio no está disponible")
        // El contador nativo sube cuando el compositor conecta el AudioBridge del
        // daemon (fd de audio válido solo en estado ACTIVE). El audio es opcional
        // para el arranque: el timeout degrada en vez de fallar.
        val ok = awaitUntil(30_000) { hooks.audioChannels() > 0 }
        return when {
            ok -> StepOutcome.Ok("canal de audio conectado al compositor (foco UI: ${if (audioFocus) "otorgado" else "pendiente"})")
            else -> StepOutcome.Degraded("timeout de 30 s sin canal de audio conectado (el audio es opcional para el arranque)")
        }
    }

    private fun stepBackground(): StepOutcome {
        val notifications = context.getSystemService(android.app.NotificationManager::class.java)
        val channel = notifications.notificationChannels.any { it.id == "session" }
        return if (channel) StepOutcome.Ok("canal de notificación 'session' registrado; servicio en primer plano")
        else StepOutcome.Fail("foreground service sin canal de notificación")
    }

    private fun stepShutdownReady(): StepOutcome {
        return try {
            log("probe de persistencia de diagnóstico")
            if (!logFile.canWrite()) StepOutcome.Fail("session.log no escribible")
            else {
                if (shutdownHook == null) synchronized(this) {
                    if (shutdownHook == null) {
                        val hook = Thread { log("shutdown hook: cierre de sesión solicitado por la JVM") }
                        Runtime.getRuntime().addShutdownHook(hook)
                        shutdownHook = hook
                    }
                }
                StepOutcome.Ok("session.log persistente (${logFile.length()} bytes) y hook de cierre registrado")
            }
        } catch (t: Throwable) {
            StepOutcome.Fail("cierre limpio: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    // ---- Eventos y logging ----

    private fun statusOf(outcome: StepOutcome) = when (outcome) {
        is StepOutcome.Ok -> StepStatus.OK
        is StepOutcome.Degraded -> StepStatus.DEGRADED
        is StepOutcome.Skipped -> StepStatus.SKIPPED
        is StepOutcome.Retry -> StepStatus.RETRY
        is StepOutcome.Fail -> StepStatus.FAILED
    }

    private fun record(event: StepEvent) {
        synchronized(history) { history += event }
        log("${event.id.number}. ${event.id.title}: ${event.status}" +
            if (event.message.isNotBlank()) " — ${event.message}" else "")
        onEvent?.invoke(event)
    }

    /** Escribe en session.log (rota a session.log.1 al superar 512 KiB) y logcat. */
    private fun log(message: String) {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        Log.i(TAG, message)
        try {
            if (logFile.length() > LOG_LIMIT) logFile.renameTo(File(logFile.parentFile, "session.log.1"))
            logFile.appendText("[$stamp] $message\n")
        } catch (t: Throwable) {
            // Un fallo de E/S del log nunca aborta la sesión.
            Log.w(TAG, "session.log no disponible: ${t.message}")
        }
    }
}
