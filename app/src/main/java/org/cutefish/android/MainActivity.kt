package org.cutefish.android

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.*
import android.widget.*

class MainActivity : Activity() {
    private lateinit var screen: AnlandView
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.DEBUG && intent.getBooleanExtra("diagnostics", false)) {
            startActivity(Intent(this, DiagnosticsActivity::class.java))
            finish()
            return
        }
        val root = FrameLayout(this).apply { setBackgroundColor(Color.rgb(17,21,32)) }
        screen = AnlandView(this).apply {
            visibility = View.GONE
            onFrame = {
                Log.i("Cutefish", "Desktop PRESENTED")
                status.visibility = View.GONE
            }
            onFailure = { showError("Se perdió la conexión con Cutefish") }
        }
        root.addView(screen)
        status = TextView(this).apply {
            text = "Iniciando Cutefish…"
            textSize = 19f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        root.addView(status)
        if (!BuildConfig.DEBUG) status.isClickable = false
        setContentView(root)
    }

    private fun showError(message: String) {
        status.text = "$message · Toca para reintentar"
        status.visibility = View.VISIBLE
        status.setOnClickListener {
            if (SessionService.state == SessionService.State.FAILED)
                startForegroundService(Intent(this, SessionService::class.java))
            recreate()
        }
    }

    override fun onStart() {
        super.onStart()
        if (!::screen.isInitialized) return
        SessionService.observer = ::render
        if (SessionService.state == SessionService.State.STOPPED)
            startForegroundService(Intent(this, SessionService::class.java))
        render(SessionService.state)
    }

    private fun render(state: SessionService.State) {
        when (state) {
            SessionService.State.RUNNING -> screen.visibility = View.VISIBLE
            SessionService.State.FAILED -> showError("No se pudo iniciar el escritorio")
            else -> screen.visibility = View.GONE
        }
    }

    override fun onResume() {
        super.onResume()
        if (::screen.isInitialized && screen.visibility == View.VISIBLE) screen.resumeAudio()
    }

    override fun onPause() {
        if (::screen.isInitialized) screen.pauseAudio()
        super.onPause()
    }

    override fun onStop() {
        if (::screen.isInitialized) SessionService.observer = null
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) window.insetsController?.apply {
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsets.Type.systemBars())
        }
    }
}
