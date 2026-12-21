package org.cutefish.android

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import kotlin.math.sqrt

/**
 * Modo gráfico de la sesión:
 * - [DRIVER]: prueba VirGL (GPU del dispositivo vía virgl_test_server) y usa
 *   GALLIUM_DRIVER=virpipe; si la sonda falla cae a software.
 * - [SYSTEM]: sin VirGL, GALLIUM_DRIVER=llvmpipe (software).
 * Se aplica al lanzar el compositor (entorno de proceso); cambiarlo exige
 * reiniciar la sesión.
 */
enum class GraphicsMode { DRIVER, SYSTEM }

/**
 * Modo de control táctil:
 * - [DIRECT]: evento absoluto (INPUT_TYPE_POINTER_MOTION), toca donde pulsas.
 * - [TOUCHPAD]: evento relativo (INPUT_TYPE_POINTER_RELATIVE); arrastrar mueve
 *   el puntero y tocar hace clic en la posición actual.
 * Se aplica en caliente (AnlandView.touchpad).
 */
enum class ControlMode { DIRECT, TOUCHPAD }

/**
 * Ajustes persistentes de la app (SharedPreferences; sin recompilar, requisito
 * de AGENT.md). El acceso a la memoria interna NO se persiste: es un permiso
 * en tiempo de ejecución (Environment.isExternalStorageManager()).
 *
 * La escala (DPI) del escritorio se aplica con `--scale` al lanzar el
 * compositor (1.0 = 96 DPI base; 2.0 = 192 DPI); cambiarla exige reiniciar
 * la sesión.
 */
object Settings {
    private const val MAX_RENDER_PIXELS = 3_000_000.0
    private const val FILE = "cutefish-settings"
    private const val KEY_GRAPHICS = "graphics_mode"
    private const val KEY_CONTROL = "control_mode"
    private const val KEY_SCALE = "desktop_scale"

    // Opciones de escala ofrecidas en la UI (factor = --scale del compositor).
    val scaleOptions = floatArrayOf(1.0f, 1.25f, 1.5f, 1.75f, 2.0f)

    private fun prefs(context: Context) =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun graphics(context: Context): GraphicsMode =
        parse<GraphicsMode>(prefs(context).getString(KEY_GRAPHICS, null)) ?: GraphicsMode.DRIVER

    fun setGraphics(context: Context, mode: GraphicsMode) {
        prefs(context).edit().putString(KEY_GRAPHICS, mode.name).apply()
    }

    fun control(context: Context): ControlMode =
        parse<ControlMode>(prefs(context).getString(KEY_CONTROL, null)) ?: ControlMode.DIRECT

    fun setControl(context: Context, mode: ControlMode) {
        prefs(context).edit().putString(KEY_CONTROL, mode.name).apply()
    }

    /** Factor de escala del escritorio (1.0 = 96 DPI); por defecto 1.0. */
    fun scale(context: Context): Float =
        prefs(context).getString(KEY_SCALE, null)?.toFloatOrNull()
            ?.takeIf { it in 1.0f..4.0f } ?: 1.0f

    fun setScale(context: Context, factor: Float) {
        prefs(context).edit().putString(KEY_SCALE, factor.toString()).apply()
    }

    /** Reduce el trabajo gráfico solo en pantallas cuya resolución supera 3 MP. */
    fun renderScale(context: Context): Float {
        val mode = context.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)?.mode ?: return 1f
        val pixels = mode.physicalWidth.toDouble() * mode.physicalHeight
        return sqrt((MAX_RENDER_PIXELS / pixels).coerceAtMost(1.0)).toFloat()
    }

    private inline fun <reified T : Enum<T>> parse(value: String?): T? =
        value?.let { runCatching { enumValueOf<T>(it) }.getOrNull() }
}
