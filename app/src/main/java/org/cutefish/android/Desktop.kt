package org.cutefish.android

import android.content.Context
import android.os.Environment
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

class Desktop(private val context: Context) {
    val debian = DebianEnvironment(context)
    private val dir = File(context.filesDir, "desktop")
    private val lib = File(dir, "lib")
    private val home = homeDirectory(context)
    private val run = File(dir, "run")
    private val children = mutableListOf<Process>()
    private val native = context.applicationInfo.nativeLibraryDir

    companion object {
        const val ANDROID_STORAGE_FOLDER = "Almacenamiento de Android"

        private fun homeDirectory(context: Context) = File(context.filesDir, "home")

        @Suppress("DEPRECATION")
        fun updateAndroidStorage(context: Context): File? {
            val shared = Environment.getExternalStorageDirectory()
            val shortcut = File(homeDirectory(context), ANDROID_STORAGE_FOLDER)
            val isShortcut = try {
                Os.readlink(shortcut.path) == shared.path
            } catch (e: ErrnoException) {
                // ENOENT si aún no existe, EINVAL si hay un archivo o carpeta con ese nombre.
                if (e.errno != OsConstants.ENOENT && e.errno != OsConstants.EINVAL) {
                    Log.w("Desktop", "No se pudo consultar el acceso al almacenamiento", e)
                }
                false
            }

            if (!Environment.isExternalStorageManager()) {
                if (isShortcut) {
                    try {
                        Os.remove(shortcut.path)
                    } catch (e: ErrnoException) {
                        if (e.errno != OsConstants.ENOENT) {
                            Log.w("Desktop", "No se pudo retirar el acceso al almacenamiento", e)
                        }
                    }
                }
                return null
            }
            if (isShortcut) return shortcut

            shortcut.parentFile?.mkdirs()
            return try {
                Os.symlink(shared.path, shortcut.path)
                shortcut
            } catch (e: ErrnoException) {
                // Conserva cualquier archivo, carpeta o enlace que ya use ese nombre.
                if (e.errno != OsConstants.EEXIST) {
                    Log.w("Desktop", "No se pudo crear el acceso al almacenamiento", e)
                }
                shared
            }
        }
    }

    val gpuSocket = File(run, "virgl")
    var gpuEnabled = false
    private fun graphicsDriver() = if (gpuEnabled) "virpipe" else "llvmpipe"

    @Synchronized fun startGpu(): Process {
        gpuSocket.delete()
        // The helper selects Android's vendor EGL implementation by argv[0].
        val entry = File(dir, "virgl_test_server_android")
        entry.delete()
        Os.symlink("$native/libvirgl_server.so", entry.path)
        val builder = ProcessBuilder(entry.path, "--angle-vulkan", "--socket-path", gpuSocket.path)
            .redirectErrorStream(true)
        builder.environment()["LD_LIBRARY_PATH"] = native
        val child = builder.start()
        children.add(child)
        thread(name = "VirGL", isDaemon = true) {
            // destroy() cierra el stream mientras el hilo lee: es el final normal
            // del servidor, no un error que deba tumbar la app.
            try {
                child.inputStream.bufferedReader().useLines { lines -> lines.forEach { Log.i("VirGL", it) } }
            } catch (_: java.io.IOException) {
            }
        }
        return child
    }

    fun prepare() {
        listOf(lib, home, run, File(home, ".cache"), File(home, ".config"), File(home, ".local/share")).forEach {
            it.mkdirs()
            Os.chmod(it.path, 448)
        }
        context.assets.open("libraries.txt").bufferedReader().useLines { lines ->
            lines.forEach {
                val (name, target) = it.split(" ")
                val link = File(lib, name)
                link.parentFile!!.mkdirs()
                link.delete()
                Os.symlink("$native/$target", link.path)
            }
        }
        extractDesktopAsset("desktop.zip")
        extractDesktopAsset("desktop-fonts.zip")
        val settingsLink = File(dir, "setting-icons")
        settingsLink.delete()
        Os.symlink("share/cutefish-settings", settingsLink.path)
    }

    private fun extractDesktopAsset(asset: String) {
        ZipInputStream(context.assets.open(asset)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val dest = File(dir, entry.name)
                require(dest.canonicalPath.startsWith(dir.canonicalPath + "/"))
                dest.parentFile!!.mkdirs()
                if (entry.name.startsWith("share/applications/") && entry.name.endsWith(".desktop")) {
                    // The packaged Skia applications need software rasterization for text.
                    var contents = zip.readBytes().decodeToString().replace("@LIB@", lib.path)
                        .replace("@DESKTOP@", dir.path)
                        .replace("Exec=$lib/ld-linux-aarch64.so.1",
                            "Exec=/system/bin/env GALLIUM_DRIVER=llvmpipe $lib/ld-linux-aarch64.so.1")
                    if (entry.name == "share/applications/cutefish-terminal.desktop") {
                        contents = contents.replace("$lib/cutefish-terminal\n",
                            "$lib/cutefish-terminal --execute /system/bin/sh \"${debian.launcher.path}\"\n")
                    }
                    dest.writeText(contents)
                } else {
                    dest.outputStream().use { zip.copyTo(it) }
                }
            }
        }
    }

    @Synchronized fun launch(name: String, vararg args: String): Process {
        val builder = ProcessBuilder("$lib/ld-linux-aarch64.so.1", "--library-path", lib.path,
            "--preload", "$lib/android-paths.so", "$lib/$name", *args).directory(home).redirectErrorStream(true)
        builder.environment().apply {
            clear()
            putAll(environment())
        }
        val child = builder.start()
        children.add(child)
        thread(name = name, isDaemon = true) {
            // stop()/destroy() cierra el stream durante la lectura: final normal.
            try {
                child.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { remember("$name: $it"); Log.i("Desktop", it) }
                }
            } catch (_: java.io.IOException) {
            }
            Log.i("Desktop", "$name exited ${child.waitFor()}")
        }
        return child
    }

    var audioEnabled = false

    @Suppress("DEPRECATION")
    private fun androidStoragePath() = Environment.getExternalStorageDirectory().path

    /** Contrato de entorno del escritorio (ver session-manager/README.md, paso 4). */
    fun environment(): Map<String, String> = mapOf(
        "HOME" to home.path, "TMPDIR" to run.path, "XDG_RUNTIME_DIR" to run.path,
        "XDG_DATA_DIRS" to "$dir/share:${debian.applicationData.path}", "ANLAND_SHELL_DIR" to "$dir/shell",
        "ANLAND_WALLPAPER" to "$dir/share/default.jpg",
        "CUTEFISH_DEBIAN_ROOT" to debian.root.path,
        "CUTEFISH_DEBIAN_DNS" to debian.resolver.path,
        "CUTEFISH_ANDROID_STATUS" to File(run, "android-status").path,
        "CUTEFISH_NATIVE_DIR" to native,
        "CUTEFISH_ANDROID_STORAGE" to androidStoragePath(),
        "LANG" to "C.UTF-8", "XDG_CURRENT_DESKTOP" to "Cutefish", "XDG_SESSION_DESKTOP" to "cutefish",
        "XDG_SESSION_TYPE" to "wayland",
        "WAYLAND_DISPLAY" to "cutefish-0", "GDK_BACKEND" to "wayland", "QT_QPA_PLATFORM" to "wayland",
        "ANLAND_SOCKET" to File(context.filesDir, "display_daemon.sock").path,
        "ANLAND_SOFTWARE" to "1", "LIBGL_ALWAYS_SOFTWARE" to "1", "LP_NUM_THREADS" to "4",
        "GALLIUM_DRIVER" to graphicsDriver(), "CUTEFISH_GUEST_GALLIUM_DRIVER" to graphicsDriver(),
        "VTEST_SOCKET_NAME" to gpuSocket.path,
        "PIPEWIRE_CONFIG_DIR" to "$dir/share/audio/pipewire", "PIPEWIRE_MODULE_DIR" to "$lib/pipewire-0.3",
        "SPA_PLUGIN_DIR" to "$lib/spa-0.2", "WIREPLUMBER_CONFIG_DIR" to "$dir/share/audio/wireplumber",
        "WIREPLUMBER_DATA_DIR" to "$dir/share/audio/wireplumber", "WIREPLUMBER_MODULE_DIR" to "$lib/wireplumber-0.5",
        "PULSE_SERVER" to "unix:$run/pulse/native",
        "ANLAND_AUDIO" to if (audioEnabled) "1" else "0",
        "XKB_CONFIG_ROOT" to "$dir/xkb", "FONTCONFIG_FILE" to "$dir/fonts.conf",
        "__EGL_VENDOR_LIBRARY_FILENAMES" to "$dir/egl.json", "LIBGL_DRIVERS_PATH" to lib.path,
        "GLIBC_TUNABLES" to "glibc.pthread.rseq=0", "GIO_USE_VFS" to "local",
        "DBUS_SYSTEM_BUS_ADDRESS" to "unix:path=$run/system", "DBUS_SESSION_BUS_ADDRESS" to "unix:path=$run/bus",
    )

    fun runtimeDir(): File = run

    fun homeDir(): File = home

    /**
     * Verificación real del payload instalado (paso 1 INSTALL del manager):
     * loader, binario, enlaces de librerías de libraries.txt, xkb/, shell/,
     * fonts.conf y egl.json. Devuelve la lista de problemas (vacía = correcto).
     */
    fun verify(): List<String> {
        val problems = mutableListOf<String>()
        fun need(file: File, what: String, directory: Boolean = false) {
            val ok = if (directory) file.isDirectory && file.list()?.isNotEmpty() == true
            else file.isFile && file.canRead()
            if (!ok) problems += "$what: ${file.path}"
        }
        need(File(lib, "ld-linux-aarch64.so.1"), "loader")
        need(File(lib, "cutefish-compositor"), "binario")
        need(File(dir, "xkb"), "xkb/", directory = true)
        need(File(dir, "shell/menubar"), "shell/menubar", directory = true)
        need(File(dir, "shell/controlcenter"), "shell/controlcenter", directory = true)
        need(File(dir, "share/default.jpg"), "fondo")
        need(File(dir, "share/icons/Cutefish/index.theme"), "tema de iconos")
        need(File(dir, "share/cutefish-settings/images/sidebar/dark/dock.svg"), "iconos de Ajustes")
        need(File(dir, "session-bus.conf"), "configuración D-Bus")
        need(File(dir, "share/cutefish-services/gtk/gtk-3.0.css"), "tema GTK")
        need(File(dir, "share/applications"), "aplicaciones", directory = true)
        need(File(dir, "fonts.conf"), "fonts.conf")
        need(File(dir, "share/fonts/inter/Inter-Regular.otf"), "fuente Inter")
        need(File(dir, "egl.json"), "egl.json")
        runCatching {
            context.assets.open("libraries.txt").bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    val name = line.substringBefore(' ')
                    if (!File(lib, name).canRead()) problems += "librería $name: enlace ausente o roto"
                }
            }
        }.onFailure { problems += "libraries.txt: ${it.message}" }
        return problems
    }

    /** Últimas ~100 líneas de salida de los procesos hijos (diagnóstico de fallos). */
    fun recentOutput(): String = synchronized(recent) { recent.joinToString("\n") }

    private val recent = ArrayDeque<String>()

    private fun remember(line: String) = synchronized(recent) {
        recent.addLast(line)
        while (recent.size > 100) recent.removeFirst()
    }

    @Synchronized fun stop() {
        debian.stop()
        children.reversed().forEach { it.destroy() }
        children.clear()
    }
}
