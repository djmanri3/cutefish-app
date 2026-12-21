package org.cutefish.android

import android.content.Context
import android.icu.text.BreakIterator
import android.media.*
import android.os.SystemClock
import android.util.Log
import android.graphics.PixelFormat
import android.text.InputType
import android.view.KeyEvent
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AnlandView(context: Context) : SurfaceView(context), SurfaceHolder.Callback {
    private external fun create(surface: Surface, path: String, refresh: Int): Long
    private external fun pointer(handle: Long, x: Float, y: Float, action: Int)
    private external fun pointerRelative(handle: Long, dx: Float, dy: Float)
    private external fun scroll(handle: Long, dx: Float, dy: Float, wheel: Boolean)
    private external fun button(handle: Long, button: Int, pressed: Boolean)
    private external fun text(handle: Long, value: ByteArray)
    private external fun key(handle: Long, code: Int, count: Int)
    private external fun keyState(handle: Long, code: Int, pressed: Boolean)

    /** Modo touchpad: mover el dedo mueve el puntero (delta relativo), un toque
     * rápido = clic y una pulsación larga seguida de movimiento arrastra
     * (botón 272 mantenido mientras se mueve). */
    @Volatile var touchpad = false
    private var desktopInput: DesktopInputConnection? = null
    private val heldModifiers = mutableSetOf<Int>()
    private val hardwareKeys = mutableSetOf<Int>()
    private var mouseButtons = 0
    var onModifiersChanged: (() -> Unit)? = null

    fun isModifierActive(androidKey: Int): Boolean = synchronized(lock) {
        evdevKey(androidKey) in heldModifiers
    }

    fun setModifier(androidKey: Int, pressed: Boolean): Boolean {
        val code = evdevKey(androidKey) ?: return false
        if (code != KEY_CTRL && code != KEY_ALT) return false
        val accepted = synchronized(lock) {
            if (active == 0L) return@synchronized false
            if ((code in heldModifiers) != pressed) {
                keyState(active, code, pressed)
                if (pressed) heldModifiers.add(code) else heldModifiers.remove(code)
            }
            true
        }
        if (accepted) onModifiersChanged?.invoke()
        return accepted
    }

    fun releaseModifiers() {
        val changed = synchronized(lock) {
            if (heldModifiers.isEmpty()) return@synchronized false
            if (active != 0L) heldModifiers.forEach { keyState(active, it, false) }
            heldModifiers.clear()
            true
        }
        if (changed) onModifiersChanged?.invoke()
    }

    fun pressKey(androidKey: Int): Boolean {
        val code = evdevKey(androidKey) ?: return false
        desktopInput?.finishComposingText()
        return sendKey(code)
    }

    /** Envía texto UTF-8 directo a la ventana con foco del escritorio (vía el
     * compositor). Devuelve false si la sesión aún no está conectada, para que
     * el campo reintente el pendiente en la siguiente pulsación. */
    fun sendText(value: String): Boolean {
        if (value.isEmpty()) return true
        synchronized(lock) {
            if (active == 0L) return false
            sendDesktopTextLocked(value)
        }
        return true
    }

    override fun onCheckIsTextEditor() = !diagnostic

    override fun onCreateInputConnection(outAttrs: EditorInfo): BaseInputConnection? {
        if (diagnostic) return null
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        outAttrs.initialSelStart = 0
        outAttrs.initialSelEnd = 0

        return DesktopInputConnection().also { desktopInput = it }
    }

    private inner class DesktopInputConnection : BaseInputConnection(this@AnlandView, true) {
        private var shown = ""

        override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean =
            super.setComposingText(text, newCursorPosition) && mirror(editable?.toString().orEmpty())

        override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
            if (!mirror(text.toString())) return false
            super.commitText("", 1)
            shown = ""
            return true
        }

        override fun finishComposingText(): Boolean {
            val sent = mirror(editable?.toString().orEmpty())
            super.finishComposingText()
            editable?.clear()
            shown = ""
            return sent
        }

        fun finishBeforePointerClick() {
            if (editable.isNullOrEmpty()) return
            finishComposingText()
            context.getSystemService(InputMethodManager::class.java)?.restartInput(this@AnlandView)
        }

        override fun closeConnection() {
            super.closeConnection()
            if (desktopInput === this) desktopInput = null
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
            deleteText(beforeLength, afterLength, inCodePoints = false)

        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean =
            deleteText(beforeLength, afterLength, inCodePoints = true)

        private fun deleteText(before: Int, after: Int, inCodePoints: Boolean): Boolean {
            val pending = editable?.toString().orEmpty()
            if (pending.isEmpty() || before <= 0) return sendDeletion(before, after)
            val length = if (inCodePoints) pending.codePointCount(0, pending.length) else pending.length
            val local = minOf(length, before)
            var end = if (inCodePoints) pending.offsetByCodePoints(pending.length, -local) else length - local
            if (end > 0 && end < pending.length && Character.isSurrogatePair(pending[end - 1], pending[end])) {
                end--
            }
            return setComposingText(pending.substring(0, end), 1) && sendDeletion(before - local, after)
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            val code = evdevKey(event.keyCode) ?: return super.sendKeyEvent(event)
            if (code == KEY_CTRL || code == KEY_ALT)
                return setModifier(event.keyCode, event.action == KeyEvent.ACTION_DOWN)
            if (event.action != KeyEvent.ACTION_DOWN) return true
            if (code == KEY_BACKSPACE) return deleteText(1, 0, inCodePoints = true)
            if (code == KEY_ENTER) finishComposingText()
            return sendKey(code)
        }

        private fun mirror(next: String): Boolean {
            if (next == shown) return true
            var shared = shown.commonPrefixWith(next).length
            val deletions = if (shared == shown.length) {
                0
            } else {
                // Una corrección del IME sustituye solo el final que ya ve Linux.
                val characters = BreakIterator.getCharacterInstance()
                characters.setText(shown)
                if (!characters.isBoundary(shared)) shared = characters.preceding(shared)
                var boundary = characters.following(shared)
                var count = 0
                while (boundary != BreakIterator.DONE) {
                    count++
                    boundary = characters.next()
                }
                count
            }
            synchronized(lock) {
                if (active == 0L) return false
                if (deletions > 0) key(active, KEY_BACKSPACE, deletions)
                if (shared < next.length) sendDesktopTextLocked(next.substring(shared))
            }
            shown = next
            return true
        }
    }

    private fun sendDeletion(before: Int, after: Int): Boolean {
        val backward = sendKey(KEY_BACKSPACE, before)
        val forward = sendKey(KEY_DELETE, after)
        return backward && forward
    }

    private fun sendKey(code: Int, count: Int = 1): Boolean = synchronized(lock) {
        if (count <= 0) return@synchronized true
        if (active == 0L) return@synchronized false
        key(active, code, count)
        true
    }

    // Text from the Android IME normally uses Wayland text input. With Ctrl or
    // Alt latched, send physical keys so shortcuts such as Ctrl+C still work.
    private fun sendDesktopTextLocked(value: String) {
        if (heldModifiers.isEmpty()) {
            text(active, value.toByteArray(Charsets.UTF_8))
            return
        }
        for (character in value) {
            val code = shortcutKey(character)
            if (code == null) text(active, character.toString().toByteArray(Charsets.UTF_8))
            else key(active, code, 1)
        }
    }

    private fun shortcutKey(char: Char): Int? = when (char.lowercaseChar()) {
        'a' -> 30; 'b' -> 48; 'c' -> 46; 'd' -> 32; 'e' -> 18; 'f' -> 33
        'g' -> 34; 'h' -> 35; 'i' -> 23; 'j' -> 36; 'k' -> 37; 'l' -> 38
        'm' -> 50; 'n' -> 49; 'o' -> 24; 'p' -> 25; 'q' -> 16; 'r' -> 19
        's' -> 31; 't' -> 20; 'u' -> 22; 'v' -> 47; 'w' -> 17; 'x' -> 45
        'y' -> 21; 'z' -> 44; '1' -> 2; '2' -> 3; '3' -> 4; '4' -> 5
        '5' -> 6; '6' -> 7; '7' -> 8; '8' -> 9; '9' -> 10; '0' -> 11
        '/' -> 53
        else -> null
    }

    private fun evdevKey(androidKey: Int): Int? = when (androidKey) {
        KeyEvent.KEYCODE_ESCAPE -> 1
        KeyEvent.KEYCODE_DEL -> KEY_BACKSPACE
        KeyEvent.KEYCODE_ENTER -> KEY_ENTER
        KeyEvent.KEYCODE_FORWARD_DEL -> KEY_DELETE
        KeyEvent.KEYCODE_DPAD_UP -> 103
        KeyEvent.KEYCODE_DPAD_DOWN -> 108
        KeyEvent.KEYCODE_DPAD_LEFT -> 105
        KeyEvent.KEYCODE_DPAD_RIGHT -> 106
        KeyEvent.KEYCODE_TAB -> 15
        KeyEvent.KEYCODE_MOVE_HOME -> 102
        KeyEvent.KEYCODE_MOVE_END -> 107
        KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> KEY_CTRL
        KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> KEY_ALT
        KeyEvent.KEYCODE_SLASH -> 53
        KeyEvent.KEYCODE_SPACE -> 57
        KeyEvent.KEYCODE_SHIFT_LEFT -> 42
        KeyEvent.KEYCODE_SHIFT_RIGHT -> 54
        KeyEvent.KEYCODE_META_LEFT -> 125
        KeyEvent.KEYCODE_META_RIGHT -> 126
        KeyEvent.KEYCODE_CAPS_LOCK -> 58
        KeyEvent.KEYCODE_INSERT -> 110
        KeyEvent.KEYCODE_PAGE_UP -> 104
        KeyEvent.KEYCODE_PAGE_DOWN -> 109
        KeyEvent.KEYCODE_SYSRQ -> 99
        KeyEvent.KEYCODE_SCROLL_LOCK -> 70
        KeyEvent.KEYCODE_BREAK -> 119
        KeyEvent.KEYCODE_NUM_LOCK -> 69
        KeyEvent.KEYCODE_MINUS -> 12
        KeyEvent.KEYCODE_EQUALS -> 13
        KeyEvent.KEYCODE_LEFT_BRACKET -> 26
        KeyEvent.KEYCODE_RIGHT_BRACKET -> 27
        KeyEvent.KEYCODE_BACKSLASH -> 43
        KeyEvent.KEYCODE_SEMICOLON -> 39
        KeyEvent.KEYCODE_APOSTROPHE -> 40
        KeyEvent.KEYCODE_COMMA -> 51
        KeyEvent.KEYCODE_PERIOD -> 52
        KeyEvent.KEYCODE_GRAVE -> 41
        KeyEvent.KEYCODE_F1 -> 59
        KeyEvent.KEYCODE_F2 -> 60
        KeyEvent.KEYCODE_F3 -> 61
        KeyEvent.KEYCODE_F4 -> 62
        KeyEvent.KEYCODE_F5 -> 63
        KeyEvent.KEYCODE_F6 -> 64
        KeyEvent.KEYCODE_F7 -> 65
        KeyEvent.KEYCODE_F8 -> 66
        KeyEvent.KEYCODE_F9 -> 67
        KeyEvent.KEYCODE_F10 -> 68
        KeyEvent.KEYCODE_F11 -> 87
        KeyEvent.KEYCODE_F12 -> 88
        KeyEvent.KEYCODE_NUMPAD_0 -> 82
        KeyEvent.KEYCODE_NUMPAD_1 -> 79
        KeyEvent.KEYCODE_NUMPAD_2 -> 80
        KeyEvent.KEYCODE_NUMPAD_3 -> 81
        KeyEvent.KEYCODE_NUMPAD_4 -> 75
        KeyEvent.KEYCODE_NUMPAD_5 -> 76
        KeyEvent.KEYCODE_NUMPAD_6 -> 77
        KeyEvent.KEYCODE_NUMPAD_7 -> 71
        KeyEvent.KEYCODE_NUMPAD_8 -> 72
        KeyEvent.KEYCODE_NUMPAD_9 -> 73
        KeyEvent.KEYCODE_NUMPAD_DIVIDE -> 98
        KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> 55
        KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> 74
        KeyEvent.KEYCODE_NUMPAD_ADD -> 78
        KeyEvent.KEYCODE_NUMPAD_DOT -> 83
        KeyEvent.KEYCODE_NUMPAD_ENTER -> 96
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z ->
            intArrayOf(30,48,46,32,18,33,34,35,23,36,37,38,50,49,24,25,16,19,31,20,22,47,17,45,21,44)[androidKey - KeyEvent.KEYCODE_A]
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ->
            intArrayOf(11,2,3,4,5,6,7,8,9,10)[androidKey - KeyEvent.KEYCODE_0]
        else -> null
    }

    /** Teclas de un teclado USB/Bluetooth: conservar DOWN/UP para atajos y arrastre. */
    fun handleHardwareKey(event: KeyEvent): Boolean {
        if (diagnostic || event.keyCode == KeyEvent.KEYCODE_BACK) return false
        val code = when (event.keyCode) {
            KeyEvent.KEYCODE_CTRL_RIGHT -> 97
            KeyEvent.KEYCODE_ALT_RIGHT -> 100
            else -> evdevKey(event.keyCode)
        }
        if (code == null) {
            // Algunas distribuciones (p. ej. Ñ) no tienen KEYCODE evdev común.
            // Android ya conoce el carácter según el mapa del teclado conectado.
            val character = event.unicodeChar
            if (character <= 0 || !Character.isValidCodePoint(character) ||
                Character.isISOControl(character) ||
                event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) return false
            if (event.action == KeyEvent.ACTION_DOWN)
                return sendText(String(Character.toChars(character)))
            return event.action == KeyEvent.ACTION_UP
        }
        synchronized(lock) {
            if (active == 0L) return false
            when (event.action) {
                KeyEvent.ACTION_DOWN -> if (hardwareKeys.add(code)) keyState(active, code, true)
                KeyEvent.ACTION_UP -> if (hardwareKeys.remove(code)) keyState(active, code, false)
                else -> return false
            }
        }
        return true
    }

    fun releaseHardwareInput() = synchronized(lock) {
        if (active != 0L) {
            hardwareKeys.forEach { keyState(active, it, false) }
            for ((mask, code) in MOUSE_BUTTONS)
                if (mouseButtons and mask != 0) button(active, code, false)
        }
        hardwareKeys.clear()
        mouseButtons = 0
    }

    private fun isMouse(event: MotionEvent): Boolean =
        event.isFromSource(InputDevice.SOURCE_MOUSE) ||
            event.isFromSource(InputDevice.SOURCE_STYLUS)

    private fun mouseEvent(event: MotionEvent): Boolean {
        if (diagnostic || !isMouse(event)) return false
        synchronized(lock) {
            if (active == 0L || width == 0 || height == 0) return true
            pointer(active, event.x * holder.surfaceFrame.width() / width,
                event.y * holder.surfaceFrame.height() / height, -1)
            val buttons = if (event.actionMasked == MotionEvent.ACTION_CANCEL) 0 else event.buttonState
            for ((mask, code) in MOUSE_BUTTONS) {
                if ((mouseButtons and mask != 0) != (buttons and mask != 0))
                    button(active, code, buttons and mask != 0)
            }
            mouseButtons = buttons
            if (event.actionMasked == MotionEvent.ACTION_SCROLL) {
                val vertical = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                val horizontal = event.getAxisValue(MotionEvent.AXIS_HSCROLL)
                if (vertical != 0f || horizontal != 0f)
                    scroll(active, -horizontal * WHEEL_UNITS_PER_CLICK,
                        -vertical * WHEEL_UNITS_PER_CLICK, true)
            }
        }
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean =
        if (mouseEvent(event)) true else super.onGenericMotionEvent(event)

    override fun onHoverEvent(event: MotionEvent): Boolean =
        if (mouseEvent(event)) true else super.onHoverEvent(event)

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (isMouse(event)) return mouseEvent(event)
        if (diagnostic) return false
        if (touchpad) touchpadEvent(event) else directEvent(event)
        return true
    }

    /** El panel inferior del modo portátil comparte los gestos del touchpad. */
    fun onPortableTouchpadEvent(event: android.view.MotionEvent): Boolean {
        if (diagnostic) return false
        touchpadEvent(event)
        return true
    }

    private fun directEvent(event: android.view.MotionEvent) {
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                directLastX = event.x; directLastY = event.y
                directAnchorX = event.x; directAnchorY = event.y
                directScrolling = false
                directDrag = false
                directDownAt = SystemClock.uptimeMillis()
                moveDirectPointer(event)
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                val dx = event.x - directLastX
                val dy = event.y - directLastY
                directLastX = event.x; directLastY = event.y
                if (!directScrolling && !directDrag &&
                    SystemClock.uptimeMillis() - directDownAt >= HOLD_DRAG_MS) {
                    directDrag = true
                    synchronized(lock) { if (active != 0L) button(active, 272, true) }
                }
                if (directDrag) {
                    moveDirectPointer(event)
                    return
                }
                if (!directScrolling &&
                    kotlin.math.abs(event.x - directAnchorX) +
                    kotlin.math.abs(event.y - directAnchorY) > scrollSlop())
                    directScrolling = true
                if (directScrolling) sendScroll(dx, dy)
            }
            android.view.MotionEvent.ACTION_UP -> {
                if (directDrag) {
                    moveDirectPointer(event)
                    synchronized(lock) { if (active != 0L) button(active, 272, false) }
                } else if (!directScrolling) {
                    desktopInput?.finishBeforePointerClick()
                    synchronized(lock) {
                        if (active != 0L) {
                            pointer(active, event.x * holder.surfaceFrame.width() / width,
                                event.y * holder.surfaceFrame.height() / height, -1)
                            button(active, 272, true)
                            button(active, 272, false)
                        }
                    }
                }
            }
            android.view.MotionEvent.ACTION_CANCEL -> if (directDrag) {
                synchronized(lock) { if (active != 0L) button(active, 272, false) }
                directDrag = false
            }
        }
    }

    private var directAnchorX = 0f
    private var directAnchorY = 0f
    private var directLastX = 0f
    private var directLastY = 0f
    private var directScrolling = false
    private var directDrag = false
    private var directDownAt = 0L

    private fun moveDirectPointer(event: android.view.MotionEvent) = synchronized(lock) {
        if (active != 0L) pointer(active, event.x * holder.surfaceFrame.width() / width,
            event.y * holder.surfaceFrame.height() / height, -1)
    }

    private fun scrollSlop() = 12f * resources.displayMetrics.density

    private fun sendScroll(dx: Float, dy: Float) = synchronized(lock) {
        if (active != 0L) scroll(active, -dx / 4f, -dy / 4f, false)
    }

    // ---- Touchpad: deltas relativos crudos; tap rápido = clic en la posición actual;
    // pulsación larga (>= HOLD_DRAG_MS) + movimiento = arrastre (botón 272 mantenido) ----
    private var padAnchorX = 0f
    private var padAnchorY = 0f
    private var padLastX = 0f
    private var padLastY = 0f
    private var padDownAt = 0L
    private var padMoved = false
    private var padDrag = false
    private var padScroll = false
    private var padScrollX = 0f
    private var padScrollY = 0f

    private fun twoFingerX(event: android.view.MotionEvent) = (event.getX(0) + event.getX(1)) / 2f
    private fun twoFingerY(event: android.view.MotionEvent) = (event.getY(0) + event.getY(1)) / 2f

    private fun touchpadEvent(event: android.view.MotionEvent) {
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                padAnchorX = event.x; padAnchorY = event.y
                padLastX = event.x; padLastY = event.y
                padDownAt = SystemClock.uptimeMillis()
                padMoved = false
                padDrag = false
                padScroll = false
            }
            android.view.MotionEvent.ACTION_POINTER_DOWN -> if (event.pointerCount >= 2) {
                if (padDrag) {
                    synchronized(lock) { if (active != 0L) button(active, 272, false) }
                    padDrag = false
                }
                padScroll = true
                padMoved = true
                padScrollX = twoFingerX(event)
                padScrollY = twoFingerY(event)
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                if (padScroll) {
                    if (event.pointerCount >= 2) {
                        val x = twoFingerX(event)
                        val y = twoFingerY(event)
                        sendScroll(x - padScrollX, y - padScrollY)
                        padScrollX = x; padScrollY = y
                    }
                    return
                }
                val dx = event.x - padLastX
                val dy = event.y - padLastY
                padLastX = event.x; padLastY = event.y
                val slop = 16f * resources.displayMetrics.density
                if (!padMoved &&
                    kotlin.math.abs(event.x - padAnchorX) + kotlin.math.abs(event.y - padAnchorY) > slop)
                    padMoved = true
                // Sin movimiento previo y tras HOLD_DRAG_MS: empezar a arrastrar
                // (el botón queda pulsado en la posición actual del puntero).
                if (!padMoved && !padDrag && SystemClock.uptimeMillis() - padDownAt >= HOLD_DRAG_MS) {
                    padDrag = true
                    synchronized(lock) { if (active != 0L) button(active, 272, true) }
                }
                if ((padMoved || padDrag) && (dx != 0f || dy != 0f))
                    synchronized(lock) { if (active != 0L) pointerRelative(active, dx, dy) }
            }
            android.view.MotionEvent.ACTION_UP ->
                if (padDrag) {
                    // Fin del arrastre: soltar el botón 272.
                    synchronized(lock) { if (active != 0L) button(active, 272, false) }
                } else if (!padScroll && !padMoved && SystemClock.uptimeMillis() - padDownAt < 300) {
                    // Tap sin apenas movimiento y rápido: clic (botón 272) en la posición actual.
                    desktopInput?.finishBeforePointerClick()
                    synchronized(lock) {
                        if (active != 0L) { button(active, 272, true); button(active, 272, false) }
                    }
                }
            android.view.MotionEvent.ACTION_CANCEL -> {
                padMoved = true
                padScroll = false
                if (padDrag) {
                    padDrag = false
                    synchronized(lock) { if (active != 0L) button(active, 272, false) }
                }
            }
        }
    }

    private external fun next(handle: Long): Int
    private external fun acknowledge(handle: Long): Boolean
    private external fun cancel(handle: Long)
    private external fun destroy(handle: Long)
    private external fun testFrame(path: String, sound: Boolean, capture: Boolean): Boolean

    private external fun audioMode(handle: Long, focus: Boolean, mic: Boolean, route: Int)
    private external fun played(handle: Long): Long

    private val manager = context.getSystemService(AudioManager::class.java)!!
    @Volatile private var focused = false
    @Volatile private var microphone = false
    @Volatile private var route = 0
    private var request: AudioFocusRequest? = null
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(list: Array<AudioDeviceInfo>) = changed()
        override fun onAudioDevicesRemoved(list: Array<AudioDeviceInfo>) = changed()
        private fun changed() {
            route++
            updateAudio()
        }
    }

    private fun updateAudio() = synchronized(lock) {
        if (active != 0L) audioMode(active, focused, microphone, route)
    }

    fun setMicrophone(enabled: Boolean) {
        microphone = enabled && hasWindowFocus() &&
            context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        updateAudio()
    }

    fun resumeAudio(): Boolean {
        if (request != null) return focused
        val focus = AudioFocusRequest.Builder(if (diagnostic) AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
            else AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setOnAudioFocusChangeListener { change ->
                if (request != null) {
                    focused = change == AudioManager.AUDIOFOCUS_GAIN
                    if (change == AudioManager.AUDIOFOCUS_LOSS) pauseAudio() else updateAudio()
                }
            }.build()
        if (manager.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
        request = focus
        focused = true
        SessionService.notifyAudioFocus(true)
        updateAudio()
        return true
    }

    fun pauseAudio() {
        focused = false
        microphone = false
        SessionService.notifyAudioFocus(false)
        updateAudio()
        val previous = request
        request = null
        previous?.let { manager.abandonAudioFocusRequest(it) }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        manager.registerAudioDeviceCallback(devices, handler)
    }

    override fun onDetachedFromWindow() {
        manager.unregisterAudioDeviceCallback(devices)
        pauseAudio()
        super.onDetachedFromWindow()
    }

    fun testSound(capture: Boolean = false): Boolean {
        if (!BuildConfig.DEBUG || !diagnostic || !holder.surface.isValid || !resumeAudio()) return false
        setMicrophone(capture)
        if (capture && !microphone) {
            pauseAudio()
            return false
        }
        start(holder, true)
        return true
    }

    companion object {
        private val MOUSE_BUTTONS = arrayOf(
            MotionEvent.BUTTON_PRIMARY to 272, MotionEvent.BUTTON_SECONDARY to 273,
            MotionEvent.BUTTON_TERTIARY to 274, MotionEvent.BUTTON_BACK to 275,
            MotionEvent.BUTTON_FORWARD to 276)
        // Códigos evdev que espera Anland.
        private const val KEY_BACKSPACE = 14
        private const val KEY_ENTER = 28
        private const val KEY_DELETE = 111
        private const val KEY_CTRL = 29
        private const val KEY_ALT = 56
        // Pulsación mínima para empezar a arrastrar en modo touchpad.
        private const val HOLD_DRAG_MS = 300L
        // Igual que input::kAxisUnitsPerClick del compositor.
        private const val WHEEL_UNITS_PER_CLICK = 10f
        private val render = Executors.newSingleThreadExecutor()
        private val probe = Executors.newSingleThreadExecutor()
    }

    private val lock = Any()
    private var generation = 0
    private var active = 0L
    var diagnostic = false
    var onFrame: (() -> Unit)? = null
    var onFailure: (() -> Unit)? = null

    init {
        isFocusableInTouchMode = true
        holder.setFormat(PixelFormat.RGBA_8888)
        holder.addCallback(this)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val scale = Settings.renderScale(context)
        if (scale < 1f) holder.setFixedSize((w * scale).toInt(), (h * scale).toInt())
        else holder.setSizeFromLayout()
    }


    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        pauseAudio()
        retireSurface()
    }

    private fun retireSurface() {
        releaseModifiers()
        releaseHardwareInput()
        synchronized(lock) {
            generation++
            if (active != 0L) cancel(active)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) = start(holder, false)

    private fun start(holder: SurfaceHolder, sound: Boolean) {
        if (!diagnostic) resumeAudio()
        retireSurface()
        val token = generation
        val path = File(context.filesDir, "display_daemon.sock").absolutePath
        val refresh = (display.refreshRate * 1000).toInt()
        val test = BuildConfig.DEBUG && diagnostic
        val capture = sound && microphone
        val surface = holder.surface
        render.execute {
            val handle = synchronized(lock) {
                if (token != generation) return@execute
                create(surface, path, refresh).also { active = it; updateAudio() }
            }
            if (handle == 0L) {
                post {
                    if (token == generation) {
                        if (sound) pauseAudio()
                        onFailure?.invoke()
                    }
                }
                return@execute
            }
            try {
                val result = if (test) probe.submit<Boolean> {
                    testFrame(path, sound, capture).also { ok ->
                        if (!ok) synchronized(lock) {
                            if (token == generation && active == handle) cancel(handle)
                        }
                    }
                } else null
                var first = true
                while (true) {
                    when (next(handle)) {
                        -1 -> {
                            post { if (token == generation) onFailure?.invoke() }
                            break
                        }
                        1 -> {
                            if (result != null) {
                                // Keep the channel alive until the producer observes the post.
                                if (sound) {
                                    val deadline = SystemClock.elapsedRealtime() + 2000
                                    while (played(handle) < 9600 && SystemClock.elapsedRealtime() < deadline &&
                                        synchronized(lock) { token == generation }) SystemClock.sleep(5)
                                    Log.i("Cutefish", "AAudio consumed ${played(handle)} frames")
                                }
                                val confirmed = acknowledge(handle) && (!sound || played(handle) >= 9600) &&
                                    runCatching { result.get(4, TimeUnit.SECONDS) }.getOrDefault(false)
                                post {
                                    if (token == generation) {
                                        if (confirmed) onFrame?.invoke() else onFailure?.invoke()
                                    }
                                }
                                break
                            }
                            if (first) post { if (token == generation) onFrame?.invoke() }
                            first = false
                        }
                    }
                }
            } finally {
                synchronized(lock) { active = 0 }
                destroy(handle)
                if (sound) post { if (token == generation) pauseAudio() }
            }
        }
    }
}
