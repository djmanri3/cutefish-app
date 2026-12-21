package org.cutefish.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.system.Os
import android.util.Log
import java.io.File
import java.nio.file.Files

class DebianEnvironment(private val context: Context) {
    val root = File(context.filesDir, "debian")
    val launcher = File(context.filesDir, "debian-shell.sh")
    val resolver = File(context.filesDir, "debian-resolv.conf")
    val applicationData = File(context.filesDir, "debian-menu")
    private val applications = DebianApplications(
        root, applicationData, launcher, File(context.filesDir, "desktop/lib"),
    )

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)!!
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
            updateResolver(properties)
        }

        override fun onLost(network: Network) {
            updateResolver(connectivity.getLinkProperties(connectivity.activeNetwork))
        }
    }

    fun startNetworkTracking() {
        updateResolver(connectivity.getLinkProperties(connectivity.activeNetwork))
        connectivity.registerDefaultNetworkCallback(networkCallback)
    }

    fun stopNetworkTracking() = connectivity.unregisterNetworkCallback(networkCallback)

    @Synchronized private fun updateResolver(properties: LinkProperties?) {
        try {
            val entries = properties?.dnsServers.orEmpty().joinToString("") {
                "nameserver ${it.hostAddress}\n"
            }
            val temporary = File(context.filesDir, "debian-resolv.conf.new")
            temporary.writeText(entries)
            Os.rename(temporary.path, resolver.path)
        } catch (e: Exception) {
            Log.w("Debian", "No se pudo actualizar el DNS", e)
        }
    }

    fun prepare() {
        val native = context.applicationInfo.nativeLibraryDir
        check(File(native, "libcutefish_proot.so").canExecute()) { "Falta el ejecutable de PRoot" }
        if (!root.isDirectory) install()
        val gtkTheme = File(root, "usr/share/cutefish-services/gtk")
        gtkTheme.mkdirs()
        for (version in listOf("3.0", "4.0")) {
            val name = "gtk-$version.css"
            File(context.filesDir, "desktop/share/cutefish-services/gtk/$name")
                .copyTo(File(gtkTheme, name), overwrite = true)
            // Replace imports produced by an older APK. Preserve user CSS.
            val gtkCss = File(context.filesDir, "home/.config/gtk-$version/gtk.css")
            if (gtkCss.isFile) {
                val old = "file:///proc/self/cwd/service-theme/gtk/"
                val contents = gtkCss.readText()
                val updated = contents.replace(old, "file:///usr/share/cutefish-services/gtk/")
                val imported = "@import url(\"file:///usr/share/cutefish-services/gtk/$name\");"
                if (updated != contents || updated.indexOf(imported) != updated.lastIndexOf(imported))
                    gtkCss.writeText(updated
                        .lineSequence().distinct().joinToString("\n").trimEnd() + "\n")
            }
        }
        context.assets.open("debian-shell.sh").use { asset ->
            launcher.outputStream().use { asset.copyTo(it) }
        }
        applications.start()
    }

    fun stop() = applications.stop()

    private fun install() {
        val staging = File(context.filesDir, "debian-installing")
        val extracted = File(staging, root.name)
        val output = File(context.cacheDir, "debian-install.log")
        removeStaging(staging)
        check(staging.mkdir()) { "No se pudo preparar la instalación de Debian" }
        try {
            val process = ProcessBuilder("/system/bin/tar", "-xozf", "-", "--restrict", "-C", staging.path)
                .redirectErrorStream(true).redirectOutput(output).start()
            try {
                process.outputStream.use { stdin ->
                    context.assets.open("debian.tgz").use { it.copyTo(stdin) }
                }
                check(process.waitFor() == 0) { "No se pudo extraer Debian: ${output.readText().takeLast(1000)}" }
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
            check(File(extracted, "usr/bin/apt").canExecute() && File(extracted, "var/lib/dpkg/status").canRead()) {
                "La imagen de Debian no contiene un gestor de paquetes completo"
            }
            check(extracted.renameTo(root)) { "No se pudo guardar la instalación de Debian" }
        } finally {
            removeStaging(staging)
        }
    }

    private fun removeStaging(staging: File) {
        if (!staging.exists()) return
        Files.walk(staging.toPath()).use { files ->
            files.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
        }
    }
}
