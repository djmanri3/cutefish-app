package org.cutefish.android

import android.content.Context
import android.media.*
import android.os.SystemClock
import android.util.Log
import android.graphics.PixelFormat
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class AnlandView(context: Context) : SurfaceView(context), SurfaceHolder.Callback {
    private external fun create(surface: Surface, path: String, refresh: Int): Long
    private external fun pointer(handle: Long, x: Float, y: Float, action: Int)

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (diagnostic) return false
        synchronized(lock) {
            if (active != 0L) pointer(active, event.x * holder.surfaceFrame.width() / width,
                event.y * holder.surfaceFrame.height() / height, event.actionMasked)
        }
        return true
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
        updateAudio()
        return true
    }

    fun pauseAudio() {
        focused = false
        microphone = false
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
        holder.setFormat(PixelFormat.RGBA_8888)
        holder.addCallback(this)
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        pauseAudio()
        retireSurface()
    }

    private fun retireSurface() {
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
