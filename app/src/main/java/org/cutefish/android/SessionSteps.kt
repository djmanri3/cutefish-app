package org.cutefish.android

// Definición de los 16 pasos del arranque de sesión (ver session-manager/README.md).
// El manager los ejecuta en orden, cada uno con verificación real y reintento
// con retroceso exponencial. Nunca hay esperas fijas entre pasos: cada paso
// espera condiciones reales (socket, proceso vivo, primer fotograma) o falla.

enum class StepStatus { PENDING, RUNNING, OK, DEGRADED, RETRY, SKIPPED, FAILED }

enum class StepId(val number: Int, val title: String) {
    INSTALL(1, "Verificar instalación"),
    DAEMON(2, "Daemon Anland"),
    AUDIO_BRIDGE(3, "Puente de audio"),
    DEBIAN_ENV(4, "Entorno Debian"),
    RUNTIME_DIR(5, "XDG_RUNTIME_DIR"),
    DBUS(6, "D-Bus"),
    PIPEWIRE(7, "PipeWire"),
    COMPOSITOR(8, "Cutefish compositor"),
    DESKTOP_COMPONENTS(9, "Componentes Cutefish"),
    FIRST_FRAME(10, "Primer fotograma real"),
    STABILIZE(11, "Estabilización"),
    AUDIO_ROUTE(12, "Enrutado de audio"),
    CLIPBOARD(13, "Portapapeles"),
    INPUT(14, "Entrada"),
    BACKGROUND(15, "Política de segundo plano"),
    SHUTDOWN_READY(16, "Cierre limpio preparado"),
}

data class StepEvent(val id: StepId, val status: StepStatus, val message: String, val attempt: Int)

sealed class StepOutcome {
    abstract val message: String
    class Ok(override val message: String = "") : StepOutcome()
    class Degraded(override val message: String) : StepOutcome()
    class Skipped(override val message: String) : StepOutcome()
    class Retry(override val message: String) : StepOutcome()
    class Fail(override val message: String) : StepOutcome()
}
