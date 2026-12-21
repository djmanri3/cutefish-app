package org.cutefish.android

import android.os.FileObserver
import android.system.Os
import android.util.Log
import java.io.File

internal class DebianApplications(
    private val root: File,
    dataDir: File,
    private val launcher: File,
    private val desktopLib: File,
) {
    private val source = File(root, "usr/share/applications")
    private val exported = File(dataDir, "applications")
    private val observer = object : FileObserver(
        source, FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.MOVED_FROM or FileObserver.DELETE
    ) {
        override fun onEvent(event: Int, path: String?) {
            if (path?.endsWith(".desktop") == true) refresh()
        }
    }

    fun start() {
        source.mkdirs()
        exported.mkdirs()
        observer.startWatching()
        refresh()
    }

    fun stop() = observer.stopWatching()

    @Synchronized private fun refresh() {
        val entries = source.listFiles() ?: return
        val published = mutableSetOf<String>()
        for (entry in entries) {
            if (!entry.name.endsWith(".desktop") || !entry.isFile) continue
            published += entry.name
            try {
                val destination = File(exported, entry.name)
                val contents = export(entry)
                if (contents == null) {
                    destination.delete()
                } else if (!destination.isFile || destination.readText() != contents) {
                    val temporary = File(exported, "${entry.name}.tmp")
                    temporary.writeText(contents)
                    Os.rename(temporary.path, destination.path)
                }
            } catch (e: Exception) {
                Log.w("Debian", "No se pudo actualizar ${entry.name}", e)
            }
        }
        exported.listFiles()?.forEach {
            if (it.name.endsWith(".desktop") && it.name !in published) it.delete()
        }
    }

    private fun export(entry: File): String? {
        val lines = entry.readLines()
        val main = lines.dropWhile { it.trim() != "[Desktop Entry]" }.drop(1)
            .takeWhile { !it.trimStart().startsWith("[") }
        val values = main.filter { '=' in it && !it.trimStart().startsWith("#") }.associate {
            it.substringBefore('=').trim() to it.substringAfter('=').trim()
        }
        if (values["Type"] != "Application" || values["Exec"].isNullOrEmpty() ||
            values["Hidden"] == "true" || values["NoDisplay"] == "true") return null

        val workingDir = values["Path"]?.takeIf { it.startsWith("/") }
        var prefix = "/system/bin/sh ${quoted(launcher.path)}"
        if (workingDir != null) prefix += " ${quoted("--cwd=$workingDir")}"
        if (values["Terminal"] == "true") {
            prefix = "/system/bin/env GALLIUM_DRIVER=llvmpipe " +
                "${quoted("$desktopLib/ld-linux-aarch64.so.1")} --library-path " +
                "${quoted(desktopLib.path)} --preload ${quoted("$desktopLib/android-paths.so")} " +
                "${quoted("$desktopLib/cutefish-terminal")} --execute $prefix"
        }
        return lines.mapNotNull { line ->
            val key = line.substringBefore('=').trim()
            val value = line.substringAfter('=', "")
            when (key) {
                "Exec" -> "Exec=$prefix $value"
                "Icon" -> "Icon=${findIcon(value.trim())}"
                // These fields are resolved inside Debian or by the launcher.
                "TryExec", "Path", "Terminal", "DBusActivatable" -> null
                else -> line
            }
        }.joinToString("\n", postfix = "\n")
    }

    private fun findIcon(icon: String): String {
        if (icon.startsWith("/")) return File(root, icon.removePrefix("/")).path
        if (icon.isEmpty() || '/' in icon) return icon
        val directories = listOf(
            "usr/share/icons/hicolor/scalable/apps",
            "usr/share/icons/hicolor/128x128/apps",
            "usr/share/icons/hicolor/64x64/apps",
            "usr/share/icons/hicolor/48x48/apps",
            "usr/share/pixmaps",
        )
        for (directory in directories) {
            for (name in listOf(icon, "$icon.svg", "$icon.png", "$icon.xpm")) {
                val file = File(root, "$directory/$name")
                if (file.isFile) return file.path
            }
        }
        return icon
    }

    private fun quoted(argument: String): String =
        "\"" + argument.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("`", "\\`").replace("$", "\\$").replace("%", "%%") + "\""
}
