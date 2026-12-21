package com.sidemediapill

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import java.lang.reflect.Proxy
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Monitors SystemUI-accessible hardware events (Flashlight torch, Bluetooth audio connections,
 * Charger plug-in wattage, and Wi-Fi Hotspot tethering) and publishes live/transient activities
 * to [LiveActivityManager].
 */
@SuppressLint("MissingPermission")
object HardwareActivityController : PillPreferences.Listener {

    const val ID_FLASHLIGHT = "hw:flashlight"
    const val ID_BLUETOOTH = "hw:bluetooth"
    const val ID_CHARGING = "hw:charging"
    const val ID_HOTSPOT = "hw:hotspot"

    private const val ACTION_WIFI_AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"
    private const val EXTRA_WIFI_AP_STATE = "wifi_state"
    private const val WIFI_AP_STATE_DISABLING = 10
    private const val WIFI_AP_STATE_DISABLED = 11
    private const val WIFI_AP_STATE_ENABLED = 13
    private const val WIFI_AP_STATE_FAILED = 14

    private const val ACTION_BT_BATTERY_LEVEL_CHANGED = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
    private const val EXTRA_BT_BATTERY_LEVEL = "android.bluetooth.device.extra.BATTERY_LEVEL"

    private const val BT_POP_IN_MS = 4000L
    private const val CHARGING_POP_IN_MS = 3500L

    private val initialized = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var appContext: Context? = null

    private var cameraManager: CameraManager? = null
    private var batteryManager: BatteryManager? = null
    private var bluetoothAdapter: BluetoothAdapter? = null
    private var wifiManager: WifiManager? = null

    @Volatile
    private var a2dpProxy: BluetoothA2dp? = null

    @Volatile
    private var headsetProxy: BluetoothHeadset? = null

    // Flashlight state
    private val torchEnabledMap = ConcurrentHashMap<String, Boolean>()
    private val torchStartTimes = ConcurrentHashMap<String, Long>()
    private val torchStrengthMap = ConcurrentHashMap<String, Int>()
    private val torchMaxStrengthMap = ConcurrentHashMap<String, Int>()

    // Bluetooth state
    private val connectedA2dpDevices = ConcurrentHashMap<String, BluetoothDevice>()
    private val connectedHeadsetDevices = ConcurrentHashMap<String, BluetoothDevice>()
    private val btBatteryCache = ConcurrentHashMap<String, Int>()

    @Volatile
    private var activeBtAddress: String? = null

    @Volatile
    private var btAutoRemoveAddress: String? = null

    private val btAutoRemoveRunnable = Runnable {
        activeBtAddress = null
        btAutoRemoveAddress = null
        LiveActivityManager.removeHardwareActivity(ID_BLUETOOTH)
    }

    // Charging pop-in state
    @Volatile
    private var chargingPopInUntilMs: Long = 0L

    @Volatile
    private var lastChargingWatts: Float = 0f

    @Volatile
    private var lastChargingPct: Int = -1

    private val chargingTickRunnable = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            if (now >= chargingPopInUntilMs || !PillPreferences.current.hwChargingEnabled) {
                return
            }
            val sticky = readBatteryStickyIntent()
            updateChargingState(sticky, isInitialPopIn = false)
            if (now + 450L < chargingPopInUntilMs) {
                mainHandler.postDelayed(this, 450L)
            }
        }
    }

    // Hotspot state
    @Volatile
    private var isHotspotEnabled: Boolean = false

    @Volatile
    private var hotspotStartElapsedMs: Long = 0L

    @Volatile
    private var hotspotClientCount: Int = 0

    // Cached icon bitmaps
    private val flashlightIconBitmap: Bitmap by lazy { createFlashlightIconBitmap(96) }
    private val bluetoothIconBitmap: Bitmap by lazy { createBluetoothIconBitmap(96) }
    private val chargingIconBitmap: Bitmap by lazy { createChargingIconBitmap(96) }
    private val hotspotIconBitmap: Bitmap by lazy { createHotspotIconBitmap(96) }

    private val torchCallback = object : CameraManager.TorchCallback() {
        override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
            val wasAnyOn = torchEnabledMap.values.any { it }
            torchEnabledMap[cameraId] = enabled
            if (enabled) {
                torchStartTimes.putIfAbsent(cameraId, SystemClock.elapsedRealtime())
                readTorchCharacteristics(cameraId)
            } else {
                torchStartTimes.remove(cameraId)
            }
            syncFlashlightActivity(isNewTurnOn = enabled && !wasAnyOn)
        }

        override fun onTorchStrengthLevelChanged(cameraId: String, newStrengthLevel: Int) {
            torchStrengthMap[cameraId] = newStrengthLevel
            if (torchEnabledMap[cameraId] == true) {
                syncFlashlightActivity(isNewTurnOn = false)
            }
        }
    }

    private val hardwareReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
                BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> handleBluetoothProfileIntent(intent)

                ACTION_BT_BATTERY_LEVEL_CHANGED -> handleBluetoothBatteryIntent(intent)

                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
                        connectedA2dpDevices.clear()
                        connectedHeadsetDevices.clear()
                        activeBtAddress = null
                        cancelBluetoothAutoRemove()
                        LiveActivityManager.removeHardwareActivity(ID_BLUETOOTH)
                    }
                }

                Intent.ACTION_POWER_CONNECTED -> handlePowerConnected()
                Intent.ACTION_POWER_DISCONNECTED -> handlePowerDisconnected()
                Intent.ACTION_BATTERY_CHANGED -> {
                    if (SystemClock.elapsedRealtime() < chargingPopInUntilMs &&
                        PillPreferences.current.hwChargingEnabled
                    ) {
                        updateChargingState(intent, isInitialPopIn = false)
                    }
                }

                ACTION_WIFI_AP_STATE_CHANGED -> handleHotspotStateIntent(intent)
            }
        }
    }

    fun init(context: Context) {
        val appCtx = context.applicationContext ?: context
        appContext = appCtx
        if (!initialized.compareAndSet(false, true)) return

        cameraManager = appCtx.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        batteryManager = appCtx.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        bluetoothAdapter = (appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        wifiManager = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager

        PillPreferences.addListener(this, notifyImmediately = false)
        registerTorchMonitor()
        registerBluetoothProfiles(appCtx)
        registerBroadcasts(appCtx)
        registerHotspotCallbacks(appCtx)
        checkInitialHotspotState()

        Log.i(ModuleMain.TAG, "HardwareActivityController initialized")
    }

    override fun onPreferencesChanged(snapshot: PillPreferences.Snapshot) {
        if (!snapshot.hwFlashlightEnabled) {
            LiveActivityManager.removeHardwareActivity(ID_FLASHLIGHT)
        } else {
            syncFlashlightActivity(isNewTurnOn = false)
        }

        if (!snapshot.hwBluetoothEnabled) {
            cancelBluetoothAutoRemove()
            LiveActivityManager.removeHardwareActivity(ID_BLUETOOTH)
        } else {
            val addr = activeBtAddress
            val currentDev = addr?.let { connectedA2dpDevices[it] ?: connectedHeadsetDevices[it] }
            if (currentDev != null && isBluetoothDeviceIgnored(currentDev)) {
                cancelBluetoothAutoRemove()
                activeBtAddress = null
                val fallback = findFirstNonIgnoredBtEntry()
                if (fallback != null) {
                    activeBtAddress = fallback.key
                    publishBluetoothActivity(fallback.value, triggerPopIn = false, resetAutoRemoveTimer = true)
                } else {
                    LiveActivityManager.removeHardwareActivity(ID_BLUETOOTH)
                }
            } else if (currentDev != null) {
                if (LiveActivityManager.activities.any { it.id == ID_BLUETOOTH }) {
                    publishBluetoothActivity(currentDev, triggerPopIn = false, resetAutoRemoveTimer = false)
                    scheduleBluetoothAutoRemove(currentDev.address ?: addr)
                }
            } else {
                val fallback = findFirstNonIgnoredBtEntry()
                if (fallback != null) {
                    activeBtAddress = fallback.key
                    publishBluetoothActivity(fallback.value, triggerPopIn = false, resetAutoRemoveTimer = true)
                }
            }
        }

        if (!snapshot.hwChargingEnabled) {
            chargingPopInUntilMs = 0L
            mainHandler.removeCallbacks(chargingTickRunnable)
            LiveActivityManager.removeHardwareActivity(ID_CHARGING)
        }

        if (!snapshot.hwHotspotEnabled) {
            LiveActivityManager.removeHardwareActivity(ID_HOTSPOT)
        } else if (isHotspotEnabled) {
            syncHotspotActivity(isNewTurnOn = false)
        }
    }

    // --- Flashlight ---

    private fun registerTorchMonitor() {
        val cm = cameraManager ?: return
        try {
            cm.registerTorchCallback(torchCallback, mainHandler)
        } catch (t: Throwable) {
            Log.w(ModuleMain.TAG, "Failed to register TorchCallback: ${t.message}")
        }
    }

    private fun readTorchCharacteristics(cameraId: String) {
        val cm = cameraManager ?: return
        try {
            val chars = cm.getCameraCharacteristics(cameraId)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val maxLevel = chars.get(CameraCharacteristics.FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1
                torchMaxStrengthMap[cameraId] = maxLevel
                if (maxLevel > 1) {
                    val current = try {
                        cm.getTorchStrengthLevel(cameraId)
                    } catch (_: Throwable) {
                        chars.get(CameraCharacteristics.FLASH_INFO_STRENGTH_DEFAULT_LEVEL) ?: 1
                    }
                    torchStrengthMap[cameraId] = current.coerceIn(1, maxLevel)
                } else {
                    torchStrengthMap[cameraId] = 1
                }
            } else {
                torchMaxStrengthMap[cameraId] = 1
                torchStrengthMap[cameraId] = 1
            }
        } catch (_: Throwable) {
            torchMaxStrengthMap.putIfAbsent(cameraId, 1)
            torchStrengthMap.putIfAbsent(cameraId, 1)
        }
    }

    private fun activeTorchCameraId(): String? {
        return torchEnabledMap.entries.firstOrNull { it.value }?.key
    }

    private fun syncFlashlightActivity(isNewTurnOn: Boolean) {
        val activeCam = activeTorchCameraId()
        if (activeCam == null || !PillPreferences.current.hwFlashlightEnabled) {
            LiveActivityManager.removeHardwareActivity(ID_FLASHLIGHT)
            return
        }

        val startTime = torchStartTimes[activeCam] ?: SystemClock.elapsedRealtime().also {
            torchStartTimes[activeCam] = it
        }
        val maxLevel = torchMaxStrengthMap[activeCam] ?: 1
        val currentLevel = (torchStrengthMap[activeCam] ?: 1).coerceIn(1, maxLevel.coerceAtLeast(1))
        val subtitle = if (maxLevel > 1) {
            val pct = ((currentLevel * 100f) / maxLevel.toFloat()).roundToInt().coerceIn(1, 100)
            "Brightness $currentLevel/$maxLevel · $pct%"
        } else {
            "Torch ON"
        }

        val activity = LiveActivityManager.LiveActivity(
            id = ID_FLASHLIGHT,
            type = LiveActivityManager.ActivityType.FLASHLIGHT,
            title = "Flashlight",
            subtitle = subtitle,
            isPlaying = true,
            dominantColor = 0xFF4A3108.toInt(),
            vibrantAccent = 0xFFFFB74D.toInt(),
            onAccentColor = 0xFF281800.toInt(),
            appIcon = flashlightIconBitmap,
            baseElapsedRealtimeMs = startTime,
            isCountdown = false,
            isChronometerRunning = true,
            shortPillText = "Flashlight",
            postedTimeMs = System.currentTimeMillis(),
            torchCameraId = activeCam,
            torchStrengthLevel = currentLevel,
            torchMaxStrengthLevel = maxLevel
        )
        LiveActivityManager.upsertHardwareActivity(
            activity = activity,
            popInDurationMs = 0L,
            removeOnPopInExpire = false,
            selectOnNewAdd = isNewTurnOn
        )
    }

    fun turnOffTorch(cameraId: String? = null) {
        val cm = cameraManager ?: return
        val targetId = cameraId ?: activeTorchCameraId() ?: return
        try {
            cm.setTorchMode(targetId, false)
        } catch (t: Throwable) {
            Log.w(ModuleMain.TAG, "Failed to turn off torch ($targetId): ${t.message}")
        }
    }

    fun setTorchStrength(cameraId: String? = null, level: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val cm = cameraManager ?: return
        val targetId = cameraId ?: activeTorchCameraId() ?: return
        val maxLevel = (torchMaxStrengthMap[targetId] ?: 1).coerceAtLeast(1)
        if (maxLevel <= 1) return
        val clamped = level.coerceIn(1, maxLevel)
        try {
            cm.turnOnTorchWithStrengthLevel(targetId, clamped)
            torchStrengthMap[targetId] = clamped
            syncFlashlightActivity(isNewTurnOn = false)
        } catch (t: Throwable) {
            Log.w(ModuleMain.TAG, "Failed to set torch strength ($clamped): ${t.message}")
        }
    }

    // --- Bluetooth Audio ---

    private fun registerBluetoothProfiles(context: Context) {
        val adapter = bluetoothAdapter ?: return
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                when (profile) {
                    BluetoothProfile.A2DP -> {
                        val a2dp = proxy as? BluetoothA2dp
                        a2dpProxy = a2dp
                        seedConnectedBtDevices(a2dp?.connectedDevices, connectedA2dpDevices)
                    }
                    BluetoothProfile.HEADSET -> {
                        val headset = proxy as? BluetoothHeadset
                        headsetProxy = headset
                        seedConnectedBtDevices(headset?.connectedDevices, connectedHeadsetDevices)
                    }
                }
            }

            override fun onServiceDisconnected(profile: Int) {
                if (profile == BluetoothProfile.A2DP) a2dpProxy = null
                if (profile == BluetoothProfile.HEADSET) headsetProxy = null
            }
        }
        try {
            adapter.getProfileProxy(context, listener, BluetoothProfile.A2DP)
            adapter.getProfileProxy(context, listener, BluetoothProfile.HEADSET)
        } catch (t: Throwable) {
            Log.w(ModuleMain.TAG, "Bluetooth profile proxy unavailable: ${t.message}")
        }
    }

    private fun isBluetoothDeviceIgnored(device: BluetoothDevice): Boolean {
        val ignored = PillPreferences.current.ignoredBluetoothDevices
        if (ignored.isEmpty()) return false
        val addr = device.address?.trim()
        val name = try {
            resolveBluetoothName(device)
        } catch (_: Throwable) {
            null
        }
        return ignored.any { entry ->
            val trimmed = entry.trim()
            (addr != null && trimmed.equals(addr, ignoreCase = true)) ||
                (name != null && trimmed.equals(name, ignoreCase = true))
        }
    }

    private fun findFirstNonIgnoredBtEntry(): Map.Entry<String, BluetoothDevice>? {
        return connectedA2dpDevices.entries.firstOrNull { !isBluetoothDeviceIgnored(it.value) }
            ?: connectedHeadsetDevices.entries.firstOrNull { !isBluetoothDeviceIgnored(it.value) }
    }

    private fun scheduleBluetoothAutoRemove(address: String) {
        mainHandler.removeCallbacks(btAutoRemoveRunnable)
        val timeoutSec = PillPreferences.current.btActivityTimeoutSec
        if (timeoutSec > 0) {
            btAutoRemoveAddress = address
            mainHandler.postDelayed(btAutoRemoveRunnable, timeoutSec * 1000L)
        } else {
            btAutoRemoveAddress = null
        }
    }

    private fun cancelBluetoothAutoRemove() {
        mainHandler.removeCallbacks(btAutoRemoveRunnable)
        btAutoRemoveAddress = null
    }

    fun getActiveBluetoothDeviceName(): String? {
        val addr = activeBtAddress
        val dev = addr?.let { connectedA2dpDevices[it] ?: connectedHeadsetDevices[it] }
            ?: connectedA2dpDevices.values.firstOrNull()
            ?: connectedHeadsetDevices.values.firstOrNull()
        return dev?.let { resolveBluetoothName(it) }
    }

    private fun seedConnectedBtDevices(
        devices: List<BluetoothDevice>?,
        targetMap: ConcurrentHashMap<String, BluetoothDevice>
    ) {
        if (devices.isNullOrEmpty()) return
        for (dev in devices) {
            val addr = dev.address ?: continue
            targetMap[addr] = dev
            if (activeBtAddress == null && !isBluetoothDeviceIgnored(dev)) {
                activeBtAddress = addr
            }
        }
        val currentAddr = activeBtAddress
        val currentDev = currentAddr?.let { connectedA2dpDevices[it] ?: connectedHeadsetDevices[it] }
        if (currentDev != null && !isBluetoothDeviceIgnored(currentDev) && PillPreferences.current.hwBluetoothEnabled) {
            publishBluetoothActivity(currentDev, triggerPopIn = false, resetAutoRemoveTimer = true)
        }
    }

    private fun handleBluetoothProfileIntent(intent: Intent) {
        val state = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED)
        val prevState = intent.getIntExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, -1)
        val device = getParcelableCompat(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
        val address = device.address ?: return
        val isA2dp = intent.action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED
        val profileMap = if (isA2dp) connectedA2dpDevices else connectedHeadsetDevices

        when (state) {
            BluetoothProfile.STATE_CONNECTED -> {
                val alreadyTracked = connectedA2dpDevices.containsKey(address) ||
                    connectedHeadsetDevices.containsKey(address)
                profileMap[address] = device
                if (isBluetoothDeviceIgnored(device)) {
                    if (activeBtAddress == address) {
                        activeBtAddress = null
                        cancelBluetoothAutoRemove()
                        LiveActivityManager.removeHardwareActivity(ID_BLUETOOTH)
                    }
                    return
                }
                activeBtAddress = address
                if (PillPreferences.current.hwBluetoothEnabled) {
                    val freshConnect = prevState != BluetoothProfile.STATE_CONNECTED && !alreadyTracked
                    val activity = publishBluetoothActivity(
                        device = device,
                        triggerPopIn = freshConnect,
                        resetAutoRemoveTimer = freshConnect || btAutoRemoveAddress != address
                    )
                    if (freshConnect) {
                        AutoExpandController.onBluetoothConnected(activity)
                    }
                }
            }
            BluetoothProfile.STATE_DISCONNECTED,
            BluetoothProfile.STATE_DISCONNECTING -> {
                if (state == BluetoothProfile.STATE_DISCONNECTED) {
                    profileMap.remove(address)
                    val stillConnected = connectedA2dpDevices.containsKey(address) ||
                        connectedHeadsetDevices.containsKey(address)
                    if (!stillConnected && activeBtAddress == address) {
                        cancelBluetoothAutoRemove()
                        val fallback = findFirstNonIgnoredBtEntry()
                        if (fallback != null && PillPreferences.current.hwBluetoothEnabled) {
                            activeBtAddress = fallback.key
                            publishBluetoothActivity(fallback.value, triggerPopIn = false, resetAutoRemoveTimer = true)
                        } else {
                            activeBtAddress = null
                            LiveActivityManager.removeHardwareActivity(ID_BLUETOOTH)
                        }
                    }
                }
            }
        }
    }

    private fun handleBluetoothBatteryIntent(intent: Intent) {
        val device = getParcelableCompat(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
        val address = device.address ?: return
        if (isBluetoothDeviceIgnored(device)) return
        val level = intent.getIntExtra(EXTRA_BT_BATTERY_LEVEL, -1)
        if (level in 0..100) {
            btBatteryCache[address] = level
            val isCardInStack = LiveActivityManager.activities.any { it.id == ID_BLUETOOTH }
            if (activeBtAddress == address && PillPreferences.current.hwBluetoothEnabled && isCardInStack) {
                publishBluetoothActivity(device, triggerPopIn = false, resetAutoRemoveTimer = false)
            }
        }
    }

    private fun readBluetoothBattery(device: BluetoothDevice): Int {
        val addr = device.address
        val reflected = Reflect.invokeForResult(
            "bluetooth.getBatteryLevel",
            Reflect.method("bluetooth.getBatteryLevel", BluetoothDevice::class.java, "getBatteryLevel"),
            device
        ) as? Int
        if (reflected != null && reflected in 0..100) {
            if (addr != null) btBatteryCache[addr] = reflected
            return reflected
        }
        return addr?.let { btBatteryCache[it] } ?: -1
    }

    private fun resolveBluetoothName(device: BluetoothDevice): String {
        return try {
            val alias = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                device.alias
            } else {
                null
            }
            alias?.takeIf { it.isNotBlank() }
                ?: device.name?.takeIf { it.isNotBlank() }
                ?: "Bluetooth Audio"
        } catch (_: Throwable) {
            "Bluetooth Audio"
        }
    }

    private fun publishBluetoothActivity(
        device: BluetoothDevice,
        triggerPopIn: Boolean,
        resetAutoRemoveTimer: Boolean = false
    ): LiveActivityManager.LiveActivity {
        val name = resolveBluetoothName(device)
        val battery = readBluetoothBattery(device)
        val badge = if (battery in 0..100) "$battery%" else "Connected"
        val subtitle = if (battery in 0..100) {
            "Audio connected · Battery $battery%"
        } else {
            "Audio device connected"
        }
        val shortText = if (battery in 0..100) "$name · $battery%" else name

        val activity = LiveActivityManager.LiveActivity(
            id = ID_BLUETOOTH,
            type = LiveActivityManager.ActivityType.BLUETOOTH_AUDIO,
            title = name,
            subtitle = subtitle,
            isPlaying = false,
            dominantColor = 0xFF1A2E4C.toInt(),
            vibrantAccent = 0xFF60A5FA.toInt(),
            onAccentColor = 0xFF061B36.toInt(),
            appIcon = bluetoothIconBitmap,
            statusBadgeText = badge,
            shortPillText = shortText,
            postedTimeMs = System.currentTimeMillis(),
            bluetoothDeviceAddress = device.address,
            bluetoothBatteryPercent = battery
        )

        val popInMs = if (triggerPopIn) {
            AutoExpandController.getEffectivePopInDurationMs(
                AutoExpandController.EventType.BLUETOOTH_CONNECT,
                BT_POP_IN_MS
            )
        } else {
            0L
        }

        LiveActivityManager.upsertHardwareActivity(
            activity = activity,
            popInDurationMs = popInMs,
            removeOnPopInExpire = false,
            selectOnNewAdd = false
        )

        if (resetAutoRemoveTimer) {
            device.address?.let { scheduleBluetoothAutoRemove(it) }
        }
        return activity
    }

    fun openMediaOutputDialog(context: Context) {
        val activeMediaPkg = MediaSessionStateHolder.activeController?.packageName
        try {
            val intent = if (!activeMediaPkg.isNullOrBlank()) {
                Intent("com.android.systemui.action.LAUNCH_MEDIA_OUTPUT_DIALOG").apply {
                    setPackage(ModuleMain.SYSTEM_UI_PACKAGE)
                    putExtra("package_name", activeMediaPkg)
                }
            } else {
                Intent("com.android.systemui.action.LAUNCH_SYSTEM_MEDIA_OUTPUT_DIALOG").apply {
                    setPackage(ModuleMain.SYSTEM_UI_PACKAGE)
                }
            }
            context.sendBroadcast(intent)
            return
        } catch (t: Throwable) {
            Log.w(ModuleMain.TAG, "SystemUI MediaOutputDialog broadcast failed: ${t.message}")
        }

        try {
            val panelIntent = Intent("android.settings.panel.action.MEDIA_OUTPUT").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (!activeMediaPkg.isNullOrBlank()) {
                    putExtra("com.android.settings.panel.extra.PACKAGE_NAME", activeMediaPkg)
                }
            }
            context.startActivity(panelIntent)
        } catch (_: Throwable) {
            try {
                context.startActivity(
                    Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Throwable) {
            }
        }
    }

    fun disconnectBluetoothDevice(address: String?) {
        val targetAddr = address ?: activeBtAddress ?: return
        val device = connectedA2dpDevices[targetAddr] ?: connectedHeadsetDevices[targetAddr] ?: return

        var invoked = false
        a2dpProxy?.let { proxy ->
            val method = Reflect.method("a2dp.disconnect", BluetoothA2dp::class.java, "disconnect", BluetoothDevice::class.java)
            if (Reflect.invokeUnit("a2dp.disconnect", method, proxy, device)) invoked = true
        }
        headsetProxy?.let { proxy ->
            val method = Reflect.method("headset.disconnect", BluetoothHeadset::class.java, "disconnect", BluetoothDevice::class.java)
            if (Reflect.invokeUnit("headset.disconnect", method, proxy, device)) invoked = true
        }
        if (!invoked) {
            val method = Reflect.method("device.disconnect", BluetoothDevice::class.java, "disconnect")
            Reflect.invokeUnit("device.disconnect", method, device)
        }

        connectedA2dpDevices.remove(targetAddr)
        connectedHeadsetDevices.remove(targetAddr)
        if (activeBtAddress == targetAddr) {
            cancelBluetoothAutoRemove()
            activeBtAddress = null
            LiveActivityManager.removeHardwareActivity(ID_BLUETOOTH)
        }
    }

    // --- Charger Plug-In ---

    private fun handlePowerConnected() {
        if (!PillPreferences.current.hwChargingEnabled) return
        val popInMs = AutoExpandController.getEffectivePopInDurationMs(
            AutoExpandController.EventType.CHARGING_PLUG_IN,
            CHARGING_POP_IN_MS
        )
        chargingPopInUntilMs = SystemClock.elapsedRealtime() + popInMs
        mainHandler.removeCallbacks(chargingTickRunnable)
        val sticky = readBatteryStickyIntent()
        val activity = updateChargingState(sticky, isInitialPopIn = true, popInDurationMs = popInMs)
        if (activity != null) {
            AutoExpandController.onChargerPluggedIn(activity)
        }
        mainHandler.postDelayed(chargingTickRunnable, 450L)
    }

    private fun handlePowerDisconnected() {
        chargingPopInUntilMs = 0L
        mainHandler.removeCallbacks(chargingTickRunnable)
        LiveActivityManager.removeHardwareActivity(ID_CHARGING)
    }

    private fun readBatteryStickyIntent(): Intent? {
        val ctx = appContext ?: return null
        return try {
            ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Throwable) {
            null
        }
    }

    private fun updateChargingState(
        batteryIntent: Intent?,
        isInitialPopIn: Boolean,
        popInDurationMs: Long = CHARGING_POP_IN_MS
    ): LiveActivityManager.LiveActivity? {
        if (!PillPreferences.current.hwChargingEnabled) return null
        val now = SystemClock.elapsedRealtime()
        val remainingMs = (chargingPopInUntilMs - now).coerceAtLeast(0L)
        if (remainingMs <= 0L && !isInitialPopIn) return null

        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = (batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100).coerceAtLeast(1)
        val pct = if (level >= 0) {
            ((level * 100f) / scale.toFloat()).roundToInt().coerceIn(0, 100)
        } else {
            lastChargingPct.takeIf { it >= 0 } ?: 0
        }
        lastChargingPct = pct

        val voltageMv = batteryIntent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val currentMicroAmps = try {
            batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: 0
        } catch (_: Throwable) {
            0
        }
        val watts = (voltageMv / 1000f) * (abs(currentMicroAmps) / 1_000_000f)
        if (watts > 0.05f || isInitialPopIn) {
            lastChargingWatts = watts
        }

        val effectiveWatts = if (watts > 0.05f) watts else lastChargingWatts
        val wattsLabel = if (effectiveWatts >= 0.5f) {
            String.format(Locale.US, "%.1fW", effectiveWatts)
        } else {
            "Charging"
        }
        val shortText = if (effectiveWatts >= 0.5f) {
            "$wattsLabel · $pct%"
        } else {
            "Charging · $pct%"
        }
        val badgeText = "$pct%"
        val subtitle = if (effectiveWatts >= 0.5f) {
            String.format(Locale.US, "%.1fW · %d%% battery", effectiveWatts, pct)
        } else {
            "Charger connected · $pct%"
        }

        val activity = LiveActivityManager.LiveActivity(
            id = ID_CHARGING,
            type = LiveActivityManager.ActivityType.CHARGING,
            title = wattsLabel,
            subtitle = subtitle,
            isPlaying = true,
            dominantColor = 0xFF0A3D28.toInt(),
            vibrantAccent = 0xFF34D399.toInt(),
            onAccentColor = 0xFF032217.toInt(),
            appIcon = chargingIconBitmap,
            progressValue = pct,
            progressMax = 100,
            statusBadgeText = badgeText,
            shortPillText = shortText,
            postedTimeMs = System.currentTimeMillis(),
            chargingWatts = effectiveWatts,
            chargingBatteryPercent = pct
        )

        LiveActivityManager.upsertHardwareActivity(
            activity = activity,
            popInDurationMs = if (isInitialPopIn) popInDurationMs else 0L,
            removeOnPopInExpire = true,
            selectOnNewAdd = false
        )
        return activity
    }

    // --- Hotspot ---

    private fun handleHotspotStateIntent(intent: Intent) {
        val state = intent.getIntExtra(EXTRA_WIFI_AP_STATE, WIFI_AP_STATE_DISABLED)
        when (state) {
            WIFI_AP_STATE_ENABLED -> {
                val wasEnabled = isHotspotEnabled
                isHotspotEnabled = true
                if (!wasEnabled || hotspotStartElapsedMs == 0L) {
                    hotspotStartElapsedMs = SystemClock.elapsedRealtime()
                }
                syncHotspotActivity(isNewTurnOn = !wasEnabled)
            }
            WIFI_AP_STATE_DISABLING,
            WIFI_AP_STATE_DISABLED,
            WIFI_AP_STATE_FAILED -> {
                isHotspotEnabled = false
                hotspotStartElapsedMs = 0L
                hotspotClientCount = 0
                LiveActivityManager.removeHardwareActivity(ID_HOTSPOT)
            }
        }
    }

    private fun checkInitialHotspotState() {
        val wm = wifiManager ?: return
        val method = Reflect.method("wifi.isWifiApEnabled", WifiManager::class.java, "isWifiApEnabled")
        val enabled = Reflect.invokeForResult("wifi.isWifiApEnabled", method, wm) as? Boolean
        if (enabled == true) {
            isHotspotEnabled = true
            hotspotStartElapsedMs = SystemClock.elapsedRealtime()
            syncHotspotActivity(isNewTurnOn = false)
        }
    }

    private fun registerHotspotCallbacks(context: Context) {
        val wm = wifiManager
        if (wm != null) {
            val callbackClass = Reflect.forName(
                "wifi.softApCallback",
                "android.net.wifi.WifiManager\$SoftApCallback"
            )
            if (callbackClass != null) {
                try {
                    val proxy = Proxy.newProxyInstance(
                        callbackClass.classLoader,
                        arrayOf(callbackClass)
                    ) { _, method, args ->
                        when (method.name) {
                            "onStateChanged" -> {
                                val state = args?.getOrNull(0) as? Int
                                mainHandler.post {
                                    if (state == WIFI_AP_STATE_ENABLED) {
                                        val wasEnabled = isHotspotEnabled
                                        isHotspotEnabled = true
                                        if (!wasEnabled || hotspotStartElapsedMs == 0L) {
                                            hotspotStartElapsedMs = SystemClock.elapsedRealtime()
                                        }
                                        syncHotspotActivity(isNewTurnOn = !wasEnabled)
                                    } else if (state == WIFI_AP_STATE_DISABLED ||
                                        state == WIFI_AP_STATE_DISABLING ||
                                        state == WIFI_AP_STATE_FAILED
                                    ) {
                                        isHotspotEnabled = false
                                        hotspotStartElapsedMs = 0L
                                        hotspotClientCount = 0
                                        LiveActivityManager.removeHardwareActivity(ID_HOTSPOT)
                                    }
                                }
                            }
                            "onConnectedClientsChanged" -> {
                                val clients = args?.firstOrNull { it is Collection<*> } as? Collection<*>
                                val count = clients?.size ?: 0
                                mainHandler.post {
                                    hotspotClientCount = count
                                    if (isHotspotEnabled) {
                                        syncHotspotActivity(isNewTurnOn = false)
                                    }
                                }
                            }
                        }
                        null
                    }
                    val registerMethod = Reflect.method(
                        "wifi.registerSoftApCallback",
                        wm.javaClass,
                        "registerSoftApCallback",
                        java.util.concurrent.Executor::class.java,
                        callbackClass
                    )
                    Reflect.invokeUnit(
                        "wifi.registerSoftApCallback",
                        registerMethod,
                        wm,
                        ContextCompat.getMainExecutor(context),
                        proxy
                    )
                } catch (t: Throwable) {
                    Reflect.warnOnce("wifi.softApCallback.proxy", "SoftApCallback unavailable: ${t.message}")
                }
            }
        }

        val tm = try {
            context.getSystemService("tethering")
        } catch (t: Throwable) {
            Reflect.warnOnce("tethering.service", "TetheringManager service unavailable: ${t.message}")
            null
        }
        if (tm != null) {
            val cbClass = Reflect.forName(
                "tethering.eventCallback",
                "android.net.TetheringManager\$TetheringEventCallback"
            )
            if (cbClass != null) {
                try {
                    val proxy = Proxy.newProxyInstance(
                        cbClass.classLoader,
                        arrayOf(cbClass)
                    ) { _, method, args ->
                        if (method.name == "onClientsChanged") {
                            val clients = args?.firstOrNull { it is Collection<*> } as? Collection<*>
                            val count = clients?.size ?: 0
                            mainHandler.post {
                                hotspotClientCount = count
                                if (isHotspotEnabled) {
                                    syncHotspotActivity(isNewTurnOn = false)
                                }
                            }
                        }
                        null
                    }
                    val registerMethod = Reflect.method(
                        "tethering.registerEventCallback",
                        tm.javaClass,
                        "registerTetheringEventCallback",
                        java.util.concurrent.Executor::class.java,
                        cbClass
                    )
                    Reflect.invokeUnit(
                        "tethering.registerEventCallback",
                        registerMethod,
                        tm,
                        ContextCompat.getMainExecutor(context),
                        proxy
                    )
                } catch (t: Throwable) {
                    Reflect.warnOnce("tethering.eventCallback.proxy", "TetheringEventCallback unavailable: ${t.message}")
                }
            }
        }
    }

    private fun syncHotspotActivity(isNewTurnOn: Boolean) {
        if (!isHotspotEnabled || !PillPreferences.current.hwHotspotEnabled) {
            LiveActivityManager.removeHardwareActivity(ID_HOTSPOT)
            return
        }
        val count = hotspotClientCount.coerceAtLeast(0)
        val clientLabel = if (count == 1) "1 device connected" else "$count devices connected"
        val shortText = if (count > 0) "Hotspot · $count" else "Hotspot"

        val activity = LiveActivityManager.LiveActivity(
            id = ID_HOTSPOT,
            type = LiveActivityManager.ActivityType.HOTSPOT,
            title = "Hotspot",
            subtitle = clientLabel,
            isPlaying = true,
            dominantColor = 0xFF0E3A4D.toInt(),
            vibrantAccent = 0xFF38BDF8.toInt(),
            onAccentColor = 0xFF05202E.toInt(),
            appIcon = hotspotIconBitmap,
            baseElapsedRealtimeMs = hotspotStartElapsedMs,
            isCountdown = false,
            isChronometerRunning = hotspotStartElapsedMs > 0L,
            statusBadgeText = "$count connected",
            shortPillText = shortText,
            postedTimeMs = System.currentTimeMillis(),
            hotspotClientCount = count
        )
        LiveActivityManager.upsertHardwareActivity(
            activity = activity,
            popInDurationMs = 0L,
            removeOnPopInExpire = false,
            selectOnNewAdd = isNewTurnOn
        )
    }

    fun turnOffHotspot() {
        val ctx = appContext ?: return
        var stopped = false
        val tm = try {
            ctx.getSystemService("tethering")
        } catch (t: Throwable) {
            Reflect.warnOnce("tethering.service.stop", "TetheringManager service unavailable: ${t.message}")
            null
        }
        if (tm != null) {
            val method = Reflect.method(
                "tethering.stopTethering",
                tm.javaClass,
                "stopTethering",
                java.lang.Integer.TYPE
            )
            stopped = Reflect.invokeUnit("tethering.stopTethering", method, tm, 0)
        }

        if (!stopped) {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                val method = Reflect.method(
                    "connectivity.stopTethering",
                    cm.javaClass,
                    "stopTethering",
                    java.lang.Integer.TYPE
                )
                stopped = Reflect.invokeUnit("connectivity.stopTethering", method, cm, 0)
            }
        }

        if (!stopped) {
            val wm = wifiManager
            if (wm != null) {
                val method = Reflect.method("wifi.stopSoftAp", wm.javaClass, "stopSoftAp")
                Reflect.invokeUnit("wifi.stopSoftAp", method, wm)
            }
        }
    }

    // --- Broadcast Registration ---

    private fun registerBroadcasts(context: Context) {
        val filter = IntentFilter().apply {
            addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            addAction(ACTION_BT_BATTERY_LEVEL_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(ACTION_WIFI_AP_STATE_CHANGED)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(hardwareReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(hardwareReceiver, filter)
            }
        } catch (t: Throwable) {
            try {
                @Suppress("DEPRECATION")
                context.registerReceiver(hardwareReceiver, filter)
            } catch (t2: Throwable) {
                Log.e(ModuleMain.TAG, "Failed to register hardware receiver", t2)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun <T> getParcelableCompat(intent: Intent, key: String, clazz: Class<T>): T? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(key, clazz)
            } else {
                clazz.cast(intent.getParcelableExtra(key))
            }
        } catch (_: Throwable) {
            null
        }
    }

    // --- Vector-drawn Icon Bitmaps ---

    private fun createFlashlightIconBitmap(size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF4A3108.toInt() }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, bg)

        val amber = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFB74D.toInt()
            style = Paint.Style.STROKE
            strokeWidth = size * 0.065f
            strokeCap = Paint.Cap.ROUND
        }
        // Light beam rays
        canvas.drawLine(size * 0.50f, size * 0.16f, size * 0.50f, size * 0.25f, amber)
        canvas.drawLine(size * 0.31f, size * 0.21f, size * 0.37f, size * 0.28f, amber)
        canvas.drawLine(size * 0.69f, size * 0.21f, size * 0.63f, size * 0.28f, amber)

        // Torch head & handle
        val white = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val head = Path().apply {
            moveTo(size * 0.34f, size * 0.34f)
            lineTo(size * 0.66f, size * 0.34f)
            lineTo(size * 0.58f, size * 0.50f)
            lineTo(size * 0.42f, size * 0.50f)
            close()
        }
        canvas.drawPath(head, white)
        val handle = RectF(size * 0.42f, size * 0.49f, size * 0.58f, size * 0.80f)
        canvas.drawRoundRect(handle, size * 0.05f, size * 0.05f, white)
        return bmp
    }

    private fun createBluetoothIconBitmap(size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1A2E4C.toInt() }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, bg)

        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = size * 0.075f
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        val path = Path().apply {
            moveTo(size * 0.34f, size * 0.35f)
            lineTo(size * 0.66f, size * 0.63f)
            lineTo(size * 0.50f, size * 0.78f)
            lineTo(size * 0.50f, size * 0.22f)
            lineTo(size * 0.66f, size * 0.37f)
            lineTo(size * 0.34f, size * 0.65f)
        }
        canvas.drawPath(path, stroke)
        return bmp
    }

    private fun createChargingIconBitmap(size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF0A3D28.toInt() }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, bg)

        val bolt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF34D399.toInt()
            style = Paint.Style.FILL
        }
        val path = Path().apply {
            moveTo(size * 0.56f, size * 0.16f)
            lineTo(size * 0.28f, size * 0.54f)
            lineTo(size * 0.48f, size * 0.54f)
            lineTo(size * 0.44f, size * 0.84f)
            lineTo(size * 0.72f, size * 0.46f)
            lineTo(size * 0.52f, size * 0.46f)
            close()
        }
        canvas.drawPath(path, bolt)
        return bmp
    }

    private fun createHotspotIconBitmap(size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF0E3A4D.toInt() }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, bg)

        val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = size * 0.068f
            strokeCap = Paint.Cap.ROUND
        }
        val cx = size * 0.5f
        val cy = size * 0.56f
        val outerR = size * 0.31f
        val innerR = size * 0.19f
        canvas.drawArc(
            RectF(cx - outerR, cy - outerR, cx + outerR, cy + outerR),
            145f,
            250f,
            false,
            arcPaint
        )
        canvas.drawArc(
            RectF(cx - innerR, cy - innerR, cx + innerR, cy + innerR),
            145f,
            250f,
            false,
            arcPaint
        )
        val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF38BDF8.toInt()
            style = Paint.Style.FILL
        }
        canvas.drawCircle(cx, cy, size * 0.08f, dot)
        return bmp
    }
}
