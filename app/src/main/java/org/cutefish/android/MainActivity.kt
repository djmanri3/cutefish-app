package org.cutefish.android

import android.app.Activity
import android.app.AlertDialog
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.Log
import android.view.*
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.*

class MainActivity : Activity() {
    private lateinit var root: FrameLayout
    private lateinit var screen: AnlandView
    private lateinit var portableControls: PortableControls
    private val sensors by lazy { getSystemService(SensorManager::class.java) }
    private val hingeSensor by lazy { sensors?.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE) }
    private var hingeAngle = Float.NaN
    private var portableActive = false
    private val hingeListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val angle = event.values.firstOrNull() ?: return
            if (kotlin.math.abs(angle - hingeAngle) >= 1f || hingeAngle.isNaN()) {
                hingeAngle = angle
                updatePortableLayout()
            }
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }
    private lateinit var status: TextView
    private lateinit var sessionButton: Button
    private var desktopPresented = false
    private var openDesktopWhenReady = false
    private var panel: View? = null
    private var storageState: TextView? = null
    private var writer: EditText? = null
    private lateinit var keyboardBar: HorizontalScrollView
    private lateinit var inputModeButton: Button
    private lateinit var ctrlButton: Button
    private lateinit var altButton: Button
    private var controlGroup: RadioGroup? = null
    private var directControlId = View.NO_ID
    private var touchpadControlId = View.NO_ID

    /** Texto ya enviado al escritorio; solo se envía el sufijo nuevo. */
    private var sentText = ""

    // Con targetSdk 36 en Android 16+ el sistema ya no llama a onBackPressed():
    // el retroceso llega por el dispatcher. En versiones anteriores (o con el
    // back predictivo desactivado) sigue funcionando la ruta heredada abajo.
    private val backCallback = object : OnBackInvokedCallback {
        override fun onBackInvoked() { onBack() }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun rounded(color: String) = GradientDrawable().apply {
        setColor(Color.parseColor(color))
        cornerRadius = dp(26).toFloat()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.DEBUG && intent.getBooleanExtra("diagnostics", false)) {
            startActivity(Intent(this, DiagnosticsActivity::class.java))
            finish()
            return
        }
        // ADJUST_NOTHING: el teclado no redimensiona la ventana. Si la superficie
        // cambiara, AnlandView reconectaría el consumidor del daemon.
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        root = FrameLayout(this).apply { setBackgroundColor(Color.rgb(17,21,32)) }
        screen = AnlandView(this).apply {
            visibility = View.GONE
            touchpad = Settings.control(this@MainActivity) == ControlMode.TOUCHPAD
            onFrame = {
                Log.i("Cutefish", "Desktop PRESENTED")
                SessionService.notifyFirstFrame()
                if (SessionService.state == SessionService.State.RUNNING) {
                    desktopPresented = true
                    status.visibility = View.GONE
                    if (openDesktopWhenReady) {
                        openDesktopWhenReady = false
                        hidePanel()
                    }
                }
            }
            onFailure = {
                if (SessionService.state == SessionService.State.RUNNING)
                    showError("Se perdió la conexión con Cutefish")
            }
        }
        root.addView(screen)
        status = TextView(this).apply {
            text = "Cutefish detenido"
            textSize = 19f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        root.addView(status)
        panel = buildPanel()
        root.addView(panel)
        keyboardBar = buildKeyboardBar()
        screen.onModifiersChanged = {
            refreshKeyboardControls()
            if (::portableControls.isInitialized) portableControls.refresh()
        }
        portableControls = PortableControls(this, screen) { showPanel() }.apply {
            visibility = View.GONE
        }
        root.addView(portableControls, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, Gravity.BOTTOM))
        root.addView(keyboardBar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM
        ))
        root.setOnApplyWindowInsetsListener { _, insets ->
            val ime = insets.getInsets(WindowInsets.Type.ime())
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val params = keyboardBar.layoutParams as FrameLayout.LayoutParams
            val bottom = maxOf(ime.bottom, bars.bottom) + dp(8)
            if (params.bottomMargin != bottom || params.marginStart != bars.left + dp(8) ||
                params.marginEnd != bars.right + dp(8)) {
                params.bottomMargin = bottom
                params.marginStart = bars.left + dp(8)
                params.marginEnd = bars.right + dp(8)
                keyboardBar.layoutParams = params
            }
            val imeVisible = insets.isVisible(WindowInsets.Type.ime())
            if (!imeVisible && !portableActive) screen.releaseModifiers()
            keyboardBar.visibility = if (imeVisible && !panelVisible() && !portableActive)
                View.VISIBLE else View.GONE
            insets
        }
        root.addOnLayoutChangeListener { _, left, top, right, bottom,
            oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop)
                updatePortableLayout()
        }
        if (!BuildConfig.DEBUG) status.isClickable = false
        setContentView(root)
        if (Build.VERSION.SDK_INT >= 33)
            window.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback)
        // La pantalla de inicio con los ajustes aparece al abrir la app;
        // el teclado se invoca con el botón atrás.
        showPanel()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 7)
    }

    override fun onDestroy() {
        if (::screen.isInitialized) screen.releaseModifiers()
        if (::screen.isInitialized) screen.releaseHardwareInput()
        if (Build.VERSION.SDK_INT >= 33)
            window.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(backCallback)
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == 7) AndroidDeviceStatus.refreshActive()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (::screen.isInitialized && screen.visibility == View.VISIBLE && !panelVisible() &&
            event.device?.isVirtual == false && screen.handleHardwareKey(event)) return true
        return super.dispatchKeyEvent(event)
    }

    private fun buildKeyboardBar(): HorizontalScrollView {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        fun key(label: String, width: Int, action: () -> Unit): Button = Button(this).apply {
            text = label
            contentDescription = label
            textSize = 14f
            isAllCaps = false
            isFocusable = false
            isFocusableInTouchMode = false
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(0, 0, 0, 0)
            background = rounded("#EAF3FF")
            setTextColor(Color.rgb(27, 38, 68))
            setOnClickListener { action() }
            row.addView(this, LinearLayout.LayoutParams(dp(width), dp(44)).apply {
                marginEnd = dp(4)
            })
        }
        key("←", 46) { screen.pressKey(KeyEvent.KEYCODE_DPAD_LEFT) }
        key("↑", 46) { screen.pressKey(KeyEvent.KEYCODE_DPAD_UP) }
        key("↓", 46) { screen.pressKey(KeyEvent.KEYCODE_DPAD_DOWN) }
        key("→", 46) { screen.pressKey(KeyEvent.KEYCODE_DPAD_RIGHT) }
        key("Tab", 50) { screen.pressKey(KeyEvent.KEYCODE_TAB) }
        key("Home", 64) { screen.pressKey(KeyEvent.KEYCODE_MOVE_HOME) }
        key("End", 52) { screen.pressKey(KeyEvent.KEYCODE_MOVE_END) }
        ctrlButton = key("Ctrl", 54) {
            screen.setModifier(KeyEvent.KEYCODE_CTRL_LEFT,
                !screen.isModifierActive(KeyEvent.KEYCODE_CTRL_LEFT))
        }
        altButton = key("Alt", 48) {
            screen.setModifier(KeyEvent.KEYCODE_ALT_LEFT,
                !screen.isModifierActive(KeyEvent.KEYCODE_ALT_LEFT))
        }
        key("/", 44) { screen.sendText("/") }
        inputModeButton = key("", 112) { toggleControlMode() }
        key("Ajustes", 80) {
            hideKeyboard()
            screen.clearFocus()
            showPanel()
        }
        refreshKeyboardControls()
        return HorizontalScrollView(this).apply {
            visibility = View.GONE
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            background = rounded("#DD202A44")
            addView(row)
        }
    }

    private fun toggleControlMode() {
        val next = if (screen.touchpad) ControlMode.DIRECT else ControlMode.TOUCHPAD
        val id = if (next == ControlMode.DIRECT) directControlId else touchpadControlId
        if (id != View.NO_ID) controlGroup?.check(id) else applyControlMode(next)
    }

    private fun applyControlMode(mode: ControlMode) {
        Settings.setControl(this, mode)
        screen.touchpad = mode == ControlMode.TOUCHPAD
        refreshKeyboardControls()
    }

    private fun refreshKeyboardControls() {
        if (!::inputModeButton.isInitialized) return
        inputModeButton.text = if (screen.touchpad) "Touchpad" else "Táctil"
        for ((button, keyCode) in listOf(ctrlButton to KeyEvent.KEYCODE_CTRL_LEFT,
            altButton to KeyEvent.KEYCODE_ALT_LEFT)) {
            val active = screen.isModifierActive(keyCode)
            button.isActivated = active
            button.background = rounded(if (active) "#4859CA" else "#EAF3FF")
            button.setTextColor(if (active) Color.WHITE else Color.rgb(27, 38, 68))
        }
    }

    // ---- Pantalla de inicio (panel superpuesto; no destruye la superficie) ----

    private fun buildPanel(): View {
        val scroll = ScrollView(this).apply {
            visibility = View.GONE
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xffc7edff.toInt(), 0xffe6e5ff.toInt(), 0xfffce5f2.toInt()))
            // Con ADJUST_NOTHING la ventana no crece con el teclado: el padding
            // inferior con el inset del IMe mantiene el contenido sobre el teclado.
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                val ime = insets.getInsets(WindowInsets.Type.ime())
                v.setPadding(bars.left + dp(22), bars.top + dp(24), bars.right + dp(22),
                    maxOf(bars.bottom, ime.bottom) + dp(24))
                insets
            }
        }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun label(value: String, size: Float, color: String) = TextView(this).apply {
            this.text = value
            textSize = size
            setTextColor(Color.parseColor(color))
            setPadding(0, dp(6), 0, dp(6))
        }
        fun card(): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded("#DDFFFFFF")
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        fun below(card: LinearLayout) = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) }
        fun full(width: Int, height: Int) = LinearLayout.LayoutParams(width, height)

        column.addView(ImageView(this).apply {
            setImageResource(R.drawable.cutefish_logo)
            contentDescription = "Logotipo de Cutefish"
            scaleType = ImageView.ScaleType.FIT_START
        }, full(dp(128), dp(60)))
        column.addView(label("Ajustes", 30f, "#202748"))
        column.addView(label("Los ajustes se guardan en el dispositivo y se aplican sin recompilar", 14f, "#535C76"))

        // -- Acceso a la memoria interna --
        val memory = card()
        memory.addView(label("Memoria interna", 19f, "#202748"))
        storageState = label("", 14f, "#535C76").also { memory.addView(it) }
        memory.addView(Button(this).apply {
            text = "Conceder acceso"
            isAllCaps = false
            background = rounded("#4859CA")
            setTextColor(Color.WHITE)
            setOnClickListener {
                // El compositor y los procesos Debian corren como este mismo UID y
                // necesitan rutas crudas; SAF por URI no les sirve.
                startActivity(Intent(
                    android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                })
            }
        }, full(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(10) })
        column.addView(memory, below(memory))

        // -- Modo gráfico --
        val graphics = card()
        graphics.addView(label("Modo gráfico", 19f, "#202748"))
        val drivers = RadioButton(this).apply {
            text = "Drivers (VirGL · GPU del dispositivo)"
            id = View.generateViewId()
        }
        val system = RadioButton(this).apply {
            text = "Sistema (software · llvmpipe)"
            id = View.generateViewId()
        }
        val graphicsGroup = RadioGroup(this).apply { addView(drivers); addView(system) }
        graphics.addView(graphicsGroup)
        graphics.addView(label("Se aplica al reiniciar la sesión", 13f, "#535C76"))
        graphicsGroup.check(if (Settings.graphics(this) == GraphicsMode.DRIVER) drivers.id else system.id)
        graphicsGroup.setOnCheckedChangeListener { _, checked ->
            Settings.setGraphics(this, if (checked == drivers.id) GraphicsMode.DRIVER else GraphicsMode.SYSTEM)
        }
        column.addView(graphics, below(graphics))

        // -- Modo de control --
        val control = card()
        control.addView(label("Modo de control", 19f, "#202748"))
        val direct = RadioButton(this).apply {
            text = "Táctil directo (tocas donde actúa el puntero)"
            id = View.generateViewId()
        }
        val pad = RadioButton(this).apply {
            text = "Touchpad (mover = puntero; tocar = clic; mantener y mover = arrastrar)"
            id = View.generateViewId()
        }
        val controlGroup = RadioGroup(this).apply { addView(direct); addView(pad) }
        this.controlGroup = controlGroup
        directControlId = direct.id
        touchpadControlId = pad.id
        control.addView(controlGroup)
        control.addView(label("Se aplica al instante", 13f, "#535C76"))
        controlGroup.check(if (Settings.control(this) == ControlMode.DIRECT) direct.id else pad.id)
        controlGroup.setOnCheckedChangeListener { _, checked ->
            val mode = if (checked == direct.id) ControlMode.DIRECT else ControlMode.TOUCHPAD
            applyControlMode(mode)
        }
        column.addView(control, below(control))

        // -- Escala (DPI) del escritorio --
        val scale = card()
        scale.addView(label("Escala (DPI) del escritorio", 19f, "#202748"))
        val scaleButtons = Settings.scaleOptions.map { factor ->
            val dpi = (96 * factor).toInt()
            RadioButton(this).apply {
                text = "${(factor * 100).toInt()}% · $dpi DPI"
                id = View.generateViewId()
                tag = factor
            }
        }
        val scaleGroup = RadioGroup(this).apply { scaleButtons.forEach { addView(it) } }
        scale.addView(scaleGroup)
        scale.addView(label("Se aplica al reiniciar la sesión", 13f, "#535C76"))
        val savedScale = Settings.scale(this)
        scaleGroup.check(scaleButtons.firstOrNull { it.tag == savedScale }?.id
            ?: scaleButtons.first().id)
        scaleGroup.setOnCheckedChangeListener { _, checked ->
            Settings.setScale(this, scaleButtons.first { it.id == checked }.tag as Float)
        }
        column.addView(scale, below(scale))

        // -- Escribir en el escritorio --
        val write = card()
        write.addView(label("Escribir en el escritorio", 19f, "#202748"))
        writer = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            hint = "Toca aquí y escribe: el texto llega a la ventana con foco"
            textSize = 16f
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val next = s?.toString() ?: return
                    if (next.length >= sentText.length && next.startsWith(sentText)) {
                        val suffix = next.substring(sentText.length)
                        // Solo se avanza lo enviado de verdad; si la sesión aún
                        // no está conectada, el pendiente se reintenta al escribir.
                        if (suffix.isNotEmpty() && screen.sendText(suffix)) sentText = next
                    } else {
                        // Edición en medio o borrado: resincroniza sin enviar.
                        sentText = next
                    }
                }
            })
        }
        write.addView(writer, full(LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT))
        write.addView(Button(this).apply {
            text = "Borrar campo"
            isAllCaps = false
            background = rounded("#8A93C8")
            setTextColor(Color.WHITE)
            setOnClickListener { writer?.setText("") }
        }, full(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(10) })
        column.addView(write, below(write))

        sessionButton = Button(this).apply {
            isAllCaps = false
            background = rounded("#4859CA")
            setTextColor(Color.WHITE)
            setOnClickListener {
                when (SessionService.state) {
                    SessionService.State.STOPPED -> {
                        isEnabled = false
                        desktopPresented = false
                        openDesktopWhenReady = true
                        startForegroundService(Intent(this@MainActivity, SessionService::class.java))
                    }
                    SessionService.State.RUNNING -> {
                        isEnabled = false
                        openDesktopWhenReady = false
                        stopService(Intent(this@MainActivity, SessionService::class.java))
                    }
                    else -> Unit
                }
            }
        }
        column.addView(sessionButton, full(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply {
            topMargin = dp(16)
        })
        column.addView(Button(this).apply {
            text = "Volver al escritorio"
            isAllCaps = false
            background = rounded("#4859CA")
            setTextColor(Color.WHITE)
            setOnClickListener {
                if (SessionService.state == SessionService.State.RUNNING && desktopPresented) {
                    hidePanel()
                } else {
                    val message = if (SessionService.state == SessionService.State.STARTING ||
                        SessionService.state == SessionService.State.RUNNING)
                        "Cutefish todavía se está iniciando. Espera a que termine."
                    else "Cutefish no está iniciado. Pulsa «Iniciar» para abrir el escritorio."
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Escritorio no disponible")
                        .setMessage(message)
                        .setPositiveButton("Entendido", null)
                        .show()
                }
            }
        }, full(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(10) })

        val credits = card()
        credits.addView(label("Créditos", 19f, "#202748"))
        credits.addView(label("Cutefish para Android · djmanri3", 14f, "#535C76"))
        credits.addView(Button(this).apply {
            text = "GitHub · djmanri3"
            isAllCaps = false
            background = rounded("#4859CA")
            setTextColor(Color.WHITE)
            setOnClickListener {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW,
                        Uri.parse("https://github.com/djmanri3")))
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(this@MainActivity, "No hay navegador disponible", Toast.LENGTH_SHORT).show()
                }
            }
        }, full(LinearLayout.LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(10) })
        column.addView(credits, below(credits))

        // ScrollView hereda FrameLayout.LayoutParams; K2 no resuelve la clase
        // anidada a través del nombre de la subclase, así que se usa la declarada.
        scroll.addView(column, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        return scroll
    }

    private fun showPanel() {
        val view = panel ?: return
        if (::screen.isInitialized) screen.releaseHardwareInput()
        view.visibility = View.VISIBLE
        if (::portableControls.isInitialized) portableControls.visibility = View.GONE
        view.requestApplyInsets()
    }

    private fun hidePanel() {
        panel?.visibility = View.GONE
        hideKeyboard()
        writer?.clearFocus()
        updatePortableLayout()
    }

    private fun updatePortableLayout() {
        if (!::root.isInitialized || !::screen.isInitialized || root.height == 0) return
        // El sensor informa 0° cerrado y 180° abierto. En los Fold tipo libro,
        // la bisagra queda horizontal al girar la pantalla interior a vertical.
        val automatic = hingeAngle in 70f..110f && root.height > root.width
        val enabled = automatic
        if (enabled != portableActive) {
            portableActive = enabled
            if (enabled) hideKeyboard() else screen.releaseModifiers()
        }
        val topHeight = if (enabled) root.height / 2 else root.height
        val screenParams = screen.layoutParams as FrameLayout.LayoutParams
        if (screenParams.height != topHeight) {
            screenParams.height = topHeight
            screen.layoutParams = screenParams
        }
        val statusParams = status.layoutParams as FrameLayout.LayoutParams
        if (statusParams.height != topHeight) {
            statusParams.height = topHeight
            status.layoutParams = statusParams
        }
        val controlsParams = portableControls.layoutParams as FrameLayout.LayoutParams
        if (controlsParams.height != root.height - topHeight) {
            controlsParams.height = root.height - topHeight
            portableControls.layoutParams = controlsParams
        }
        portableControls.visibility = if (enabled && !panelVisible()) View.VISIBLE else View.GONE
        if (enabled) keyboardBar.visibility = View.GONE
    }

    private fun hideKeyboard() {
        screen.releaseModifiers()
        window.insetsController?.hide(WindowInsets.Type.ime())
    }

    private fun refreshStorage() {
        val storage = Desktop.updateAndroidStorage(this)
        storageState?.text = when (storage?.name) {
            null -> "Concede el permiso para abrir tus archivos de Android desde el explorador."
            Desktop.ANDROID_STORAGE_FOLDER -> "En Archivos → Inicio → ${storage.name}."
            else -> "En Archivos, abre ${storage.path}."
        }
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        onBack()
    }

    private fun onBack() {
        if (isImeVisible()) {
            hideKeyboard()
            return
        }
        if (portableActive && !panelVisible()) {
            showPanel()
            return
        }
        val editor = if (panelVisible()) writer else screen
        if (editor?.requestFocus() == true) {
            window.insetsController?.show(WindowInsets.Type.ime())
        }
    }

    private fun isImeVisible(): Boolean =
        window.decorView.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true

    override fun onResume() {
        super.onResume()
        hingeSensor?.let { sensors?.registerListener(hingeListener, it, SensorManager.SENSOR_DELAY_NORMAL) }
        if (::screen.isInitialized && screen.visibility == View.VISIBLE) screen.resumeAudio()
        if (::screen.isInitialized) refreshStorage()
    }

    private fun panelVisible() = panel?.visibility == View.VISIBLE

    private fun showError(message: String) {
        status.text = message
        status.visibility = View.VISIBLE
    }

    override fun onStart() {
        super.onStart()
        if (!::screen.isInitialized) return
        SessionService.observer = ::render
        render(SessionService.state)
    }

    private fun render(state: SessionService.State) {
        if (state == SessionService.State.STOPPING || state == SessionService.State.STOPPED ||
            state == SessionService.State.FAILED) {
            desktopPresented = false
            openDesktopWhenReady = false
        }
        sessionButton.text = when (state) {
            SessionService.State.RUNNING -> "Detener"
            SessionService.State.STARTING -> "Iniciando…"
            SessionService.State.STOPPING -> "Deteniendo…"
            else -> "Iniciar"
        }
        sessionButton.isEnabled = state == SessionService.State.STOPPED ||
            state == SessionService.State.RUNNING
        when (state) {
            SessionService.State.RUNNING -> {
                screen.visibility = View.VISIBLE
                status.text = "Iniciando Cutefish…"
            }
            SessionService.State.FAILED -> {
                screen.visibility = View.GONE
                showError(SessionService.lastFailure ?: "No se pudo iniciar el escritorio")
                showPanel()
            }
            else -> {
                screen.visibility = View.GONE
                status.text = when (state) {
                    SessionService.State.STARTING -> "Iniciando Cutefish…"
                    SessionService.State.STOPPING -> "Deteniendo Cutefish…"
                    else -> SessionService.lastFailure ?: "Cutefish detenido"
                }
                status.visibility = View.VISIBLE
            }
        }
    }

    override fun onPause() {
        sensors?.unregisterListener(hingeListener)
        if (::screen.isInitialized) {
            screen.releaseHardwareInput()
            screen.pauseAudio()
        }
        super.onPause()
    }

    override fun onStop() {
        if (::screen.isInitialized) SessionService.observer = null
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus && ::screen.isInitialized) screen.releaseHardwareInput()
        if (hasFocus) window.insetsController?.apply {
            systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsets.Type.systemBars())
        }
    }
}
