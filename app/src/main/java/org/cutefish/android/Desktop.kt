package org.cutefish.android

import android.content.Context
import android.system.Os
import android.util.Log
import java.io.File
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

class Desktop(private val context: Context) {
    private val dir = File(context.filesDir, "desktop")
    private val lib = File(dir, "lib")
    private val home = File(context.filesDir, "home")
    private val run = File(dir, "run")
    private val children = mutableListOf<Process>()
    private val native = context.applicationInfo.nativeLibraryDir

    fun prepare() {
        listOf(lib, home, run, File(home, ".cache"), File(home, ".config"), File(home, ".local/share")).forEach {
            it.mkdirs()
            Os.chmod(it.path, 448)
        }
        context.assets.open("libraries.txt").bufferedReader().useLines { lines ->
            lines.forEach {
                val (name, target) = it.split(" ")
                val link = File(lib, name)
                link.delete()
                Os.symlink("$native/$target", link.path)
            }
        }
        ZipInputStream(context.assets.open("desktop.zip")).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val dest = File(dir, entry.name)
                require(dest.canonicalPath.startsWith(dir.canonicalPath + "/"))
                dest.parentFile!!.mkdirs()
                dest.outputStream().use { zip.copyTo(it) }
            }
        }
    }

    @Synchronized fun launch(name: String, vararg args: String): Process {
        val builder = ProcessBuilder("$lib/ld-linux-aarch64.so.1", "--library-path", lib.path,
            "$lib/$name", *args).directory(home).redirectErrorStream(true)
        builder.environment().apply {
            clear()
            putAll(mapOf(
                "HOME" to home.path, "TMPDIR" to run.path, "XDG_RUNTIME_DIR" to run.path,
                "LANG" to "C.UTF-8", "XDG_CURRENT_DESKTOP" to "Cutefish", "XDG_SESSION_TYPE" to "wayland",
                "WAYLAND_DISPLAY" to "cutefish-0", "GDK_BACKEND" to "wayland", "QT_QPA_PLATFORM" to "wayland",
                "ANLAND_SOCKET" to File(context.filesDir,"display_daemon.sock").path,
                "ANLAND_SOFTWARE" to "1", "LIBGL_ALWAYS_SOFTWARE" to "1", "LP_NUM_THREADS" to "4",
                "XKB_CONFIG_ROOT" to "$dir/xkb", "FONTCONFIG_FILE" to "$dir/fonts.conf",
                "__EGL_VENDOR_LIBRARY_FILENAMES" to "$dir/egl.json", "LIBGL_DRIVERS_PATH" to lib.path,
                "GLIBC_TUNABLES" to "glibc.pthread.rseq=0", "GIO_USE_VFS" to "local",
                "DBUS_SYSTEM_BUS_ADDRESS" to "unix:path=$run/system", "DBUS_SESSION_BUS_ADDRESS" to "unix:path=$run/bus"
            ))
        }
        val child = builder.start()
        children.add(child)
        thread(name = name, isDaemon = true) {
            child.inputStream.bufferedReader().useLines { lines -> lines.forEach { Log.i("Desktop", it) } }
            Log.i("Desktop", "$name exited ${child.waitFor()}")
        }
        return child
    }

    @Synchronized fun stop() {
        children.reversed().forEach { it.destroy() }
        children.clear()
    }
}
