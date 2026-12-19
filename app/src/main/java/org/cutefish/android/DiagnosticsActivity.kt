package org.cutefish.android

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.view.PixelCopy
import android.util.Log
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.*
import android.view.WindowInsets
import android.widget.*
import org.cutefish.android.SessionService.State

class DiagnosticsActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var action: Button
    private var mic: Button? = null
    private var sound: Button? = null
    private var preview: AnlandView? = null
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun rounded(color: String) = GradientDrawable().apply {
        setColor(Color.parseColor(color))
        cornerRadius = dp(26).toFloat()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val session = Intent(this, SessionService::class.java).putExtra("diagnostics", true)
        val root = ScrollView(this).apply {
            isFillViewport = true
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xffc7edff.toInt(), 0xffe6e5ff.toInt(), 0xfffce5f2.toInt()))
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(bars.left + dp(22), bars.top + dp(24), bars.right + dp(22), bars.bottom + dp(24))
                insets
            }
        }
        val column = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            orientation = LinearLayout.VERTICAL
        }
        fun label(text: String, size: Float, color: String) = TextView(this).apply {
            this.text = text
            textSize = size
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(color))
            setPadding(0, dp(6), 0, dp(6))
        }
        column.addView(label("C U T E F I S H   /   A N D R O I D", 12f, "#4753A4"))
        column.addView(label("Cutefish", 44f, "#202748"))
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = rounded("#DDFFFFFF")
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        status = label("", 21f, "#202748")
        card.addView(status)
        card.addView(label("Esta versión prueba el servicio de pantalla Anland. El escritorio y Debian aún no están incluidos.", 16f, "#535C76"))
        action = Button(this).apply {
            isAllCaps = false
            textSize = 16f
            background = rounded("#4859CA")
            setTextColor(Color.WHITE)
            setOnClickListener {
                isEnabled = false
                if (SessionService.state == State.RUNNING) stopService(session)
                else startForegroundService(session)
            }
        }
        if (BuildConfig.DEBUG) {
            val view = AnlandView(this).apply {
                diagnostic = true
                visibility = android.view.View.GONE
                onFailure = { status.text = "Falló la prueba de Anland" }
            }
            preview = view
            sound = Button(this).apply {
                text = "Probar audio · tono breve"
                isAllCaps = false
                setOnClickListener {
                    status.text = if (view.testSound()) "Probando audio…" else "Audio no disponible"
                }
            }
            view.onFrame = {
                val bitmap = Bitmap.createBitmap(80, 16, Bitmap.Config.ARGB_8888)
                PixelCopy.request(view, bitmap, { result ->
                    val colors = listOf(0x2744be, 0x3798ec, 0x37d4c0, 0xffc15c)
                    val ok = result == PixelCopy.SUCCESS && colors.withIndex().all { (i, rgb) ->
                        val actual = bitmap.getPixel(10 + 20 * i, 8)
                        listOf(0, 8, 16).all { shift ->
                            kotlin.math.abs(((actual shr shift) and 255) - ((rgb shr shift) and 255)) <= 2
                        }
                    }
                    bitmap.recycle()
                    Log.i("Cutefish", "Surface PixelCopy: $ok ($result)")
                    if (SessionService.state == State.RUNNING)
                        status.text = if (ok) "Anland activo" else "Falló la prueba de color"
                }, view.handler)
            }
            card.addView(view, LinearLayout.LayoutParams(MATCH_PARENT, dp(64)).apply { topMargin = dp(12) })
            card.addView(label("Prueba de color · EGL y Anland", 13f, "#535C76"))
            card.addView(sound)
            mic = Button(this).apply {
                text = "Probar tono y micrófono"
                isAllCaps = false
                setOnClickListener {
                    val permission = android.Manifest.permission.RECORD_AUDIO
                    if (checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED)
                        status.text = if (view.testSound(true)) "Probando micrófono…" else "Audio no disponible"
                    else requestPermissions(arrayOf(permission), 5)
                }
            }
            card.addView(mic)
        }
        card.addView(action, LinearLayout.LayoutParams(MATCH_PARENT, dp(54)).apply { topMargin = dp(20) })
        column.addView(card, LinearLayout.LayoutParams(
            minOf(dp(420), resources.displayMetrics.widthPixels - dp(44)), WRAP_CONTENT
        ).apply { topMargin = dp(24) })
        root.addView(column, MATCH_PARENT, WRAP_CONTENT)
        setContentView(root)
        if (savedInstanceState == null && SessionService.state == State.STOPPED)
            startForegroundService(session)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 5) status.text =
            if (results.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED)
                "Pulsa de nuevo para probar el micrófono"
            else "Micrófono desactivado"
    }

    override fun onStart() {
        super.onStart()
        SessionService.observer = ::render
        render(SessionService.state)
    }

    override fun onResume() {
        super.onResume()
        preview?.let { if (!it.diagnostic) it.resumeAudio() }
    }

    override fun onPause() {
        preview?.pauseAudio()
        super.onPause()
    }

    override fun onStop() {
        SessionService.observer = null
        super.onStop()
    }

    private fun render(state: State) {
        status.text = when (state) {
            State.STARTING -> "Iniciando Anland…"
            State.RUNNING -> "Anland activo"
            State.STOPPING -> "Cerrando Anland…"
            State.STOPPED -> "Anland detenido"
            State.FAILED -> "Falló el inicio de Anland"
        }
        preview?.visibility = if (state == State.RUNNING) android.view.View.VISIBLE else android.view.View.GONE
        mic?.isEnabled = state == State.RUNNING
        sound?.isEnabled = state == State.RUNNING
        action.isEnabled = state != State.STARTING && state != State.STOPPING
        action.text = when (state) {
            State.RUNNING -> "Detener servicio"
            State.FAILED -> "Reintentar"
            else -> "Iniciar servicio"
        }
    }
}
