package org.cutefish.android

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/** Controles siempre visibles en la mitad inferior cuando el Fold está apoyado. */
class PortableControls(
    context: Context,
    private val screen: AnlandView,
    private val openSettings: () -> Unit
) : LinearLayout(context) {
    private var shift = false
    private var caps = false
    private lateinit var shiftKey: Button
    private lateinit var capsKey: Button
    private lateinit var ctrlKey: Button
    private lateinit var altKey: Button

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun background(color: Int, radius: Int = 10) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.rgb(25, 30, 42))
        setPadding(dp(6), dp(6), dp(6), dp(8))
        isFocusable = false

        val keyboard = LinearLayout(context).apply { orientation = VERTICAL }
        addView(keyboard, LayoutParams(LayoutParams.MATCH_PARENT, 0, 5f))

        fun row(block: LinearLayout.() -> Unit) {
            keyboard.addView(LinearLayout(context).apply {
                orientation = HORIZONTAL
                block()
            }, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        }

        fun LinearLayout.key(label: String, weight: Float = 1f, action: () -> Unit): Button {
            val button = Button(context).apply {
                text = label
                contentDescription = label
                isAllCaps = false
                isFocusable = false
                isFocusableInTouchMode = false
                textSize = 13f
                minWidth = 0; minimumWidth = 0
                minHeight = 0; minimumHeight = 0
                setPadding(0, 0, 0, 0)
                setTextColor(Color.rgb(25, 31, 45))
                background = background(Color.rgb(228, 234, 245))
                setOnClickListener { action() }
            }
            addView(button, LayoutParams(0, LayoutParams.MATCH_PARENT, weight).apply {
                setMargins(dp(2), dp(2), dp(2), dp(2))
            })
            return button
        }

        fun type(value: String) {
            val text = if (value.length == 1 && value[0].isLetter()) {
                if (shift.xor(caps)) value.uppercase() else value
            } else if (shift) {
                mapOf("1" to "!", "2" to "@", "3" to "#", "4" to "$",
                    "5" to "%", "6" to "^", "7" to "&", "8" to "*",
                    "9" to "(", "0" to ")", "-" to "_", "=" to "+",
                    "[" to "{", "]" to "}", "\\" to "|", ";" to ":",
                    "'" to "\"", "," to "<", "." to ">", "/" to "?",
                    "`" to "~")[value] ?: value
            } else value
            screen.sendText(text)
            if (shift) { shift = false; refresh() }
        }

        row {
            key("Esc") { screen.pressKey(KeyEvent.KEYCODE_ESCAPE) }
            key("`") { type("`") }
            for (digit in "1234567890") key(digit.toString()) { type(digit.toString()) }
            key("-") { type("-") }
            key("=") { type("=") }
            key("⌫", 1.6f) { screen.pressKey(KeyEvent.KEYCODE_DEL) }
        }
        row {
            key("Tab", 1.5f) { screen.pressKey(KeyEvent.KEYCODE_TAB) }
            for (letter in "qwertyuiop") key(letter.toString()) { type(letter.toString()) }
            key("[") { type("[") }
            key("]") { type("]") }
            key("\\") { type("\\") }
        }
        row {
            capsKey = key("Caps", 1.7f) { caps = !caps; refresh() }
            for (letter in "asdfghjkl") key(letter.toString()) { type(letter.toString()) }
            key(";") { type(";") }
            key("'") { type("'") }
            key("Enter", 1.7f) { screen.pressKey(KeyEvent.KEYCODE_ENTER) }
        }
        row {
            shiftKey = key("Shift", 1.8f) { shift = !shift; refresh() }
            for (letter in "zxcvbnm") key(letter.toString()) { type(letter.toString()) }
            key(",") { type(",") }
            key(".") { type(".") }
            key("/") { type("/") }
            key("↑") { screen.pressKey(KeyEvent.KEYCODE_DPAD_UP) }
            key("Shift", 1.5f) { shift = !shift; refresh() }
        }
        row {
            ctrlKey = key("Ctrl", 1.3f) {
                screen.setModifier(KeyEvent.KEYCODE_CTRL_LEFT,
                    !screen.isModifierActive(KeyEvent.KEYCODE_CTRL_LEFT))
                refresh()
            }
            altKey = key("Alt", 1.1f) {
                screen.setModifier(KeyEvent.KEYCODE_ALT_LEFT,
                    !screen.isModifierActive(KeyEvent.KEYCODE_ALT_LEFT))
                refresh()
            }
            key("Espacio", 5f) { type(" ") }
            key("←") { screen.pressKey(KeyEvent.KEYCODE_DPAD_LEFT) }
            key("↓") { screen.pressKey(KeyEvent.KEYCODE_DPAD_DOWN) }
            key("→") { screen.pressKey(KeyEvent.KEYCODE_DPAD_RIGHT) }
            key("Home", 1.4f) { screen.pressKey(KeyEvent.KEYCODE_MOVE_HOME) }
            key("End", 1.2f) { screen.pressKey(KeyEvent.KEYCODE_MOVE_END) }
            key("Ajustes", 1.7f) { openSettings() }
        }

        val touchpad = FrameLayout(context).apply {
            background = background(Color.rgb(51, 61, 81), 16)
            contentDescription = "Touchpad: un dedo mueve el puntero; dos dedos desplazan"
            addView(TextView(context).apply {
                text = "Touchpad  ·  1 dedo: puntero  ·  2 dedos: desplazar"
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(Color.rgb(198, 208, 228))
            }, FrameLayout.LayoutParams(-1, -1))
            setOnTouchListener { _: View, event: MotionEvent ->
                screen.onPortableTouchpadEvent(event)
            }
        }
        addView(touchpad, LayoutParams(LayoutParams.MATCH_PARENT, 0, 2f).apply {
            setMargins(dp(12), dp(5), dp(12), 0)
        })
        refresh()
    }

    fun refresh() {
        if (!::shiftKey.isInitialized) return
        for ((key, active) in listOf(
            shiftKey to shift, capsKey to caps,
            ctrlKey to screen.isModifierActive(KeyEvent.KEYCODE_CTRL_LEFT),
            altKey to screen.isModifierActive(KeyEvent.KEYCODE_ALT_LEFT)
        )) {
            key.background = background(if (active) Color.rgb(78, 101, 209)
                else Color.rgb(228, 234, 245))
            key.setTextColor(if (active) Color.WHITE else Color.rgb(25, 31, 45))
        }
    }
}
