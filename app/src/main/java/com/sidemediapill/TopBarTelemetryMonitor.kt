package com.sidemediapill

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.NotificationManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.telephony.SignalStrength
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import android.text.format.DateFormat
import androidx.core.content.ContextCompat
import java.util.Date
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Shared, event-driven telemetry hub for Full Top-Bar Takeover mode and [CommandCenterOverlay].
 *
 * All listeners register only while at least one consumer is attached ([acquire] / [release]),
 * so Compact Side Pill mode incurs zero background overhead.
 */
@SuppressLint("MissingPermission")
object TopBarTelemetryMonitor {

    enum class RingerState {
        NORMAL,
        VIBRATE,
        SILENT
    }

    data class Snapshot(
        val timeText: String = "",
        val dateText: String = "",
        val batteryPercent: Int = -1,
        val isCharging: Boolean = false,
        val chargingWatts: Float = 0f,
        val batteryTempC: Float = 0f,
        val wifiEnabled: Boolean = false,
        val wifiConnected: Boolean = false,
        val wifiLevel: Int = 0,
        val wifiSsid: String = "",
        val cellConnected: Boolean = false,
        val cellLevel: Int = 0,
        val cellTypeLabel: String = "",
        val carrierName: String = "",
        val airplaneMode: Boolean = false,
        val vpnActive: Boolean = false,
        val bluetoothEnabled: Boolean = false,
        val bluetoothConnected: Boolean = false,
        val bluetoothDeviceName: String = "",
        val bluetoothBatteryPct: Int = -1,
        val ringerState: RingerState = RingerState.NORMAL,
        val dndActive: Boolean = false,
        val alarmSet: Boolean = false
    )

    interface Listener {
        fun onTelemetryChanged(snapshot: Snapshot)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()
    private var appContext: Context? = null
    private var registered = false

    @Volatile
    var current: Snapshot = Snapshot()
        private set

    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var telephonyCallback: Any? = null

    private var wifiMgr: WifiManager? = null
    private var connMgr: ConnectivityManager? = null
    private var audioMgr: AudioManager? = null
    private var notifMgr: NotificationManager? = null
    private var telephonyMgr: TelephonyManager? = null
    private var alarmMgr: AlarmManager? = null
    private var batteryMgr: BatteryManager? = null
    private var btAdapter: BluetoothAdapter? = null

    private var cachedBatteryPct = -1
    private var cachedCharging = false
    private var cachedWatts = 0f
    private var cachedTempC = 0f
    private var cachedCellLevel = 0
    private var cachedCellType = ""

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_BATTERY_CHANGED) {
                parseBatteryIntent(intent)
            }
            refreshAndNotify()
        }
    }

    fun acquire(context: Context, listener: Listener) {
        val ctx = context.applicationContext ?: context
        if (appContext == null) {
            appContext = ctx
            wifiMgr = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            connMgr = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            audioMgr = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            notifMgr = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            telephonyMgr = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            alarmMgr = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            batteryMgr = ctx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            btAdapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        }

        listeners.add(listener)
        if (!registered) {
            registerAll(ctx)
        }
        refreshAndNotify()
        listener.onTelemetryChanged(current)
    }

    fun release(listener: Listener) {
        listeners.remove(listener)
        if (listeners.isEmpty() && registered) {
            unregisterAll()
        }
    }

    fun forceRefresh() {
        if (appContext == null || listeners.isEmpty()) return
        refreshAndNotify()
    }

    private fun registerAll(ctx: Context) {
        registered = true
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_TICK)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(AudioManager.RINGER_MODE_CHANGED_ACTION)
            addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED)
            addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                ctx.registerReceiver(receiver, filter)
            }
        } catch (t: Throwable) {
            Reflect.warnOnce("telemetry.registerReceiver", "Telemetry receiver failed: ${t.message}")
        }

        try {
            val sticky = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (sticky != null) parseBatteryIntent(sticky)
        } catch (_: Throwable) {
        }

        val cm = connMgr
        if (cm != null) {
            try {
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = scheduleRefresh()
                    override fun onLost(network: Network) = scheduleRefresh()
                    override fun onCapabilitiesChanged(network: Network, nc: NetworkCapabilities) = scheduleRefresh()
                }
                val req = NetworkRequest.Builder()
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build()
                cm.registerNetworkCallback(req, cb)
                networkCallback = cb
            } catch (t: Throwable) {
                Reflect.warnOnce("telemetry.networkCallback", "NetworkCallback unavailable: ${t.message}")
            }
        }

        val tm = telephonyMgr
        if (tm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val cb = object : TelephonyCallback(),
                    TelephonyCallback.SignalStrengthsListener,
                    TelephonyCallback.DisplayInfoListener {
                    override fun onSignalStrengthsChanged(signalStrength: SignalStrength) {
                        cachedCellLevel = signalStrength.level.coerceIn(0, 4)
                        scheduleRefresh()
                    }

                    override fun onDisplayInfoChanged(info: TelephonyDisplayInfo) {
                        cachedCellType = mapDisplayInfoToLabel(info)
                        scheduleRefresh()
                    }
                }
                tm.registerTelephonyCallback(ContextCompat.getMainExecutor(ctx), cb)
                telephonyCallback = cb
            } catch (t: Throwable) {
                Reflect.warnOnce("telemetry.telephonyCallback", "TelephonyCallback unavailable: ${t.message}")
            }
        }
    }

    private fun unregisterAll() {
        registered = false
        val ctx = appContext ?: return
        try {
            ctx.unregisterReceiver(receiver)
        } catch (_: Throwable) {
        }
        networkCallback?.let { cb ->
            try {
                connMgr?.unregisterNetworkCallback(cb)
            } catch (_: Throwable) {
            }
        }
        networkCallback = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (telephonyCallback as? TelephonyCallback)?.let { cb ->
                try {
                    telephonyMgr?.unregisterTelephonyCallback(cb)
                } catch (_: Throwable) {
                }
            }
        }
        telephonyCallback = null
    }

    private fun scheduleRefresh() {
        mainHandler.post { refreshAndNotify() }
    }

    private fun parseBatteryIntent(intent: Intent) {
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level >= 0 && scale > 0) {
            cachedBatteryPct = ((level * 100f) / scale).roundToInt().coerceIn(0, 100)
        }
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        cachedCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
        if (tempTenths > 0) {
            cachedTempC = tempTenths / 10f
        }
        val voltageMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0)
        val currentUa = try {
            batteryMgr?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: 0
        } catch (_: Throwable) {
            0
        }
        if (cachedCharging && voltageMv > 0 && currentUa != 0) {
            val watts = (abs(currentUa.toLong()) * voltageMv.toLong()) / 1_000_000_000f
            cachedWatts = watts.takeIf { it in 0.5f..250f } ?: 0f
        } else {
            cachedWatts = 0f
        }
    }

    private fun refreshAndNotify() {
        val ctx = appContext ?: return
        val now = Date()
        val timePattern = if (DateFormat.is24HourFormat(ctx)) "HH:mm" else "h:mm"
        val timeText = DateFormat.format(timePattern, now).toString()
        val datePattern = DateFormat.getBestDateTimePattern(
            ctx.resources.configuration.locales[0],
            "EEEMMMd"
        )
        val dateText = DateFormat.format(datePattern, now).toString()

        // Network capabilities: Wi-Fi, Cellular, VPN
        var vpnActive = false
        var wifiConnected = false
        var cellConnected = false
        var wifiSsidFromCaps = ""
        var wifiRssiFromCaps: Int? = null
        val cm = connMgr
        if (cm != null) {
            try {
                @Suppress("DEPRECATION")
                val networks = cm.allNetworks
                for (net in networks) {
                    val caps = cm.getNetworkCapabilities(net) ?: continue
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        vpnActive = true
                    }
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    ) {
                        wifiConnected = true
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            val info = caps.transportInfo as? WifiInfo
                            if (info != null) {
                                wifiRssiFromCaps = info.rssi
                                val rawSsid = info.ssid?.trim()?.removeSurrounding("\"")
                                if (!rawSsid.isNullOrBlank() && rawSsid != WifiManager.UNKNOWN_SSID) {
                                    wifiSsidFromCaps = rawSsid
                                }
                            }
                        }
                    }
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                        cellConnected = true
                    }
                }
            } catch (_: Throwable) {
            }
        }
        val wm = wifiMgr
        val wifiEnabled = try {
            wm?.isWifiEnabled == true
        } catch (_: Throwable) {
            false
        }
        var wifiLevel = 0
        var wifiSsid = wifiSsidFromCaps
        if (wifiConnected && wm != null) {
            try {
                @Suppress("DEPRECATION")
                val info = wm.connectionInfo
                val rssi = wifiRssiFromCaps ?: info?.rssi ?: -127
                wifiLevel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    wm.calculateSignalLevel(rssi).coerceIn(0, 4)
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.calculateSignalLevel(rssi, 5).coerceIn(0, 4)
                }
                if (wifiSsid.isBlank()) {
                    @Suppress("DEPRECATION")
                    val raw = info?.ssid?.trim()?.removeSurrounding("\"")
                    if (!raw.isNullOrBlank() && raw != WifiManager.UNKNOWN_SSID) {
                        wifiSsid = raw
                    }
                }
            } catch (_: Throwable) {
            }
        }

        val carrierName = try {
            telephonyMgr?.networkOperatorName?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        val cellLevel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && cachedCellLevel == 0 && cellConnected) {
            try {
                telephonyMgr?.signalStrength?.level?.coerceIn(0, 4) ?: 0
            } catch (_: Throwable) {
                0
            }
        } else {
            cachedCellLevel
        }

        val airplaneMode = try {
            Settings.Global.getInt(ctx.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
        } catch (_: Throwable) {
            false
        }

        val btEnabled = try {
            btAdapter?.isEnabled == true
        } catch (_: Throwable) {
            false
        }
        val btName = HardwareActivityController.getActiveBluetoothDeviceName().orEmpty()
        val btBattery = HardwareActivityController.getActiveBluetoothBattery()

        val ringerState = try {
            when (audioMgr?.ringerMode) {
                AudioManager.RINGER_MODE_VIBRATE -> RingerState.VIBRATE
                AudioManager.RINGER_MODE_SILENT -> RingerState.SILENT
                else -> RingerState.NORMAL
            }
        } catch (_: Throwable) {
            RingerState.NORMAL
        }

        val dndActive = try {
            val filter = notifMgr?.currentInterruptionFilter ?: NotificationManager.INTERRUPTION_FILTER_ALL
            filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
                filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        } catch (_: Throwable) {
            false
        }

        val alarmSet = try {
            alarmMgr?.nextAlarmClock != null
        } catch (_: Throwable) {
            false
        }

        val next = Snapshot(
            timeText = timeText,
            dateText = dateText,
            batteryPercent = cachedBatteryPct,
            isCharging = cachedCharging,
            chargingWatts = cachedWatts,
            batteryTempC = cachedTempC,
            wifiEnabled = wifiEnabled,
            wifiConnected = wifiConnected,
            wifiLevel = wifiLevel,
            wifiSsid = wifiSsid,
            cellConnected = cellConnected,
            cellLevel = cellLevel,
            cellTypeLabel = cachedCellType,
            carrierName = carrierName,
            airplaneMode = airplaneMode,
            vpnActive = vpnActive,
            bluetoothEnabled = btEnabled,
            bluetoothConnected = btName.isNotBlank(),
            bluetoothDeviceName = btName,
            bluetoothBatteryPct = btBattery,
            ringerState = ringerState,
            dndActive = dndActive,
            alarmSet = alarmSet
        )
        if (next == current) return
        current = next
        for (l in listeners) {
            l.onTelemetryChanged(next)
        }
    }

    @Suppress("DEPRECATION")
    private fun mapDisplayInfoToLabel(info: TelephonyDisplayInfo): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return ""
        return when (info.overrideNetworkType) {
            TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED -> "5G+"
            TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA -> "5G"
            TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_ADVANCED_PRO,
            TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_CA -> "LTE+"
            else -> when (info.networkType) {
                TelephonyManager.NETWORK_TYPE_NR -> "5G"
                TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
                TelephonyManager.NETWORK_TYPE_HSPAP,
                TelephonyManager.NETWORK_TYPE_HSPA,
                TelephonyManager.NETWORK_TYPE_UMTS -> "3G"
                TelephonyManager.NETWORK_TYPE_EDGE,
                TelephonyManager.NETWORK_TYPE_GPRS -> "2G"
                else -> ""
            }
        }
    }
}
