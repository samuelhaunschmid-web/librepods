package me.kavishdevar.librepods.services

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ConnectionState
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Measures the heart rate for as long as another app is bound to this service.
 *
 * Binding instead of start/stop commands means the measurement always ends with the client, even if
 * that crashes. The readings take the usual way through [LibrePodsService] into Health Connect.
 */
class HeartRateService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var main: LibrePodsService? = null

    /** The device this service started the measurement on. */
    @Volatile
    private var measuring: AppleDevice? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            main = (service as? LibrePodsService.LocalBinder)?.getService()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            main = null
        }
    }

    private var bound = false

    override fun onCreate() {
        super.onCreate()
        scope.launch {
            // The main service crashes without these, for example before the app has been set up.
            while (!hasPermissions()) delay(CHECK)
            withContext(Dispatchers.Main) { startMain() }
            keepMeasuring()
        }
    }

    private fun hasPermissions() = listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        .all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun startMain() {
        val service = Intent(this, LibrePodsService::class.java)
        try {
            startForegroundService(service)
        } catch (e: Exception) {
            // Not allowed from the background. The binding below keeps it alive for the measurement.
            Log.w(TAG, "could not start the main service", e)
        }
        bound = bindService(service, connection, BIND_AUTO_CREATE)
    }

    override fun onBind(intent: Intent?): IBinder = Binder()

    override fun onDestroy() {
        scope.cancel()
        val device = measuring
        measuring = null
        // The alert needs the measurement to go on.
        if (device != null && !device.settings.value.hrmAlertEnabled) {
            CoroutineScope(Dispatchers.IO).launch { device.stopHr() }
        }
        if (bound) unbindService(connection)
        main = null
        super.onDestroy()
    }

    /** AirPods ignore a request sent too early and forget it when they reconnect, so keep checking. */
    private suspend fun keepMeasuring() {
        var lastRequest: Long? = null
        var lastConnect: Long? = null
        while (scope.isActive) {
            val devices = main?.devices?.value?.values.orEmpty().filterIsInstance<AppleDevice>()
            val device = devices.firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }
            val now = SystemClock.elapsedRealtime()
            if (device == null) {
                lastRequest = null
                val nearby = devices.firstOrNull {
                    it.connectionState.value != ConnectionState.CONNECTING && isLinked(it.bluetoothDevice)
                }
                if (nearby != null && (lastConnect == null || now - lastConnect > RETRY.inWholeMilliseconds)) {
                    lastConnect = now
                    Log.i(TAG, "connecting to the AirPods for the measurement")
                    nearby.connect()
                }
            } else if (!isDelivering(device) && (lastRequest == null || now - lastRequest > RETRY.inWholeMilliseconds)) {
                lastRequest = now
                Log.i(TAG, "requesting heart rate: ${device.startHr()}")
                measuring = device
            }
            delay(CHECK)
        }
    }

    private fun isDelivering(device: AppleDevice): Boolean {
        val state = device.state.value
        val last = state.currentHeartRate?.timestamp ?: return false
        return state.hrmState == BuddyState.ACTIVE && Clock.System.now() - last < STALE
    }

    /** Whether the AirPods are connected to this phone for audio, not just seen nearby. */
    @SuppressLint("MissingPermission")
    private fun isLinked(device: BluetoothDevice): Boolean = try {
        BluetoothDevice::class.java.getMethod("isConnected").invoke(device) as Boolean
    } catch (e: Exception) {
        Log.w(TAG, "could not read the connection", e)
        false
    }

    private companion object {
        const val TAG = "HeartRateService"
        val CHECK: Duration = 2.seconds
        val RETRY: Duration = 10.seconds
        val STALE: Duration = 15.seconds
    }
}
