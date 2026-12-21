package org.cutefish.android

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.system.Os
import android.util.Log
import java.io.File

/** Publishes phone hardware state for the Cutefish status bar. No radio controls cross PRoot. */
internal class AndroidDeviceStatus(private val context: Context, private val output: File) {
    companion object {
        @Volatile private var active: AndroidDeviceStatus? = null
        fun refreshActive() { active?.refresh() }
    }

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val wifi = context.getSystemService(WifiManager::class.java)
    private val bluetooth = context.getSystemService(BluetoothManager::class.java)
    private var started = false
    private var last = ""

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refresh()
    }
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refresh()
        override fun onLost(network: Network) = refresh()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = refresh()
    }

    fun start() {
        if (started) return
        output.parentFile?.mkdirs()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        context.registerReceiver(receiver, filter)
        started = true
        active = this
        try {
            connectivity.registerNetworkCallback(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(),
                networkCallback)
        } catch (e: RuntimeException) {
            Log.w("CutefishStatus", "No se pudo observar la red Wi-Fi", e)
        }
        refresh()
    }

    fun stop() {
        if (!started) return
        started = false
        if (active === this) active = null
        context.unregisterReceiver(receiver)
        runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
        output.delete()
        last = ""
    }

    @Synchronized fun refresh() {
        if (!started) return
        val wifiEnabled = runCatching { wifi.isWifiEnabled }.getOrDefault(false)
        val wifiConnected = runCatching {
            connectivity.allNetworks.any { network ->
                connectivity.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        }.getOrDefault(false)
        @Suppress("DEPRECATION")
        val rssi = runCatching { wifi.connectionInfo?.rssi ?: -127 }.getOrDefault(-127)
        val strength = if (wifiConnected && rssi > -127)
            WifiManager.calculateSignalLevel(rssi, 5) * 25 else 0
        val bluetoothAvailable = bluetooth.adapter != null &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED)
        val bluetoothEnabled = bluetoothAvailable &&
            runCatching { bluetooth.adapter?.isEnabled == true }.getOrDefault(false)
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val percent = if (level >= 0 && scale > 0) (level * 100 / scale).coerceIn(0, 100) else -1
        val state = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = state == BatteryManager.BATTERY_STATUS_CHARGING ||
            state == BatteryManager.BATTERY_STATUS_FULL
        val next = buildString {
            append("version=1\n")
            append("wifi_available=${if (wifi != null) 1 else 0}\n")
            append("wifi_enabled=${if (wifiEnabled) 1 else 0}\n")
            append("wifi_connected=${if (wifiConnected) 1 else 0}\n")
            append("wifi_strength=$strength\n")
            append("bluetooth_available=${if (bluetoothAvailable) 1 else 0}\n")
            append("bluetooth_enabled=${if (bluetoothEnabled) 1 else 0}\n")
            append("battery_percent=$percent\n")
            append("battery_charging=${if (charging) 1 else 0}\n")
        }
        if (next == last) return
        try {
            val temporary = File(output.parentFile, "${output.name}.new")
            temporary.writeText(next)
            Os.rename(temporary.path, output.path)
            last = next
            Log.i("CutefishStatus", next.trimEnd().replace('\n', ' '))
        } catch (e: Exception) {
            Log.w("CutefishStatus", "No se pudo publicar el estado del teléfono", e)
        }
    }
}
