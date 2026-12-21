package com.sidemediapill

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRouter
import android.media.session.MediaController
import android.os.Build

/**
 * Resolves the active audio output route (Cast, Bluetooth, USB, Wired, HDMI, or Phone speaker)
 * using SystemApi `AudioManager.getDevicesForAttributes` with `MediaRouter` and `getDevices` fallbacks.
 */
internal object AudioRouteResolver {

    fun resolve(context: Context, audioManager: AudioManager?): Pair<OutputRouteIconDrawable.RouteKind, String> {
        val controller = MediaSessionStateHolder.activeController
        if (controller?.playbackInfo?.playbackType == MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE) {
            return OutputRouteIconDrawable.RouteKind.CAST to "Cast"
        }

        if (audioManager != null) {
            // 1. Prefer AudioManager.getDevicesForAttributes (SystemApi available in SystemUI on API 33+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                try {
                    val attrs = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                    val method = Reflect.method(
                        "audio.getDevicesForAttributes",
                        AudioManager::class.java,
                        "getDevicesForAttributes",
                        AudioAttributes::class.java
                    )
                    val routed = Reflect.invokeForResult(
                        "audio.getDevicesForAttributes",
                        method,
                        audioManager,
                        attrs
                    ) as? List<*>
                    val info = routed?.firstOrNull { it is AudioDeviceInfo } as? AudioDeviceInfo
                    if (info != null) {
                        return mapAudioDeviceInfoToRoute(info)
                    }
                } catch (_: Throwable) {
                }
            }

            // 2. Fallback to MediaRouter selected route
            try {
                @Suppress("DEPRECATION")
                val mr = context.getSystemService(Context.MEDIA_ROUTER_SERVICE) as? MediaRouter
                @Suppress("DEPRECATION")
                val route = mr?.getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO)
                val routeName = route?.getName(context)?.toString()?.trim()
                if (route != null && !routeName.isNullOrBlank()) {
                    val deviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        route.deviceType
                    } else {
                        0
                    }
                    when (deviceType) {
                        MediaRouter.RouteInfo.DEVICE_TYPE_BLUETOOTH -> {
                            return OutputRouteIconDrawable.RouteKind.BLUETOOTH to routeName
                        }
                        MediaRouter.RouteInfo.DEVICE_TYPE_SPEAKER -> {
                            // Check if USB or wired output is active even if router says speaker
                        }
                    }
                }
            } catch (_: Throwable) {
            }

            // 3. Fallback to connected AudioDeviceInfo scan
            val outputs = try {
                audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            } catch (_: Throwable) {
                emptyArray()
            }
            val btDev = outputs.firstOrNull { isBluetoothAudioType(it.type) }
            if (btDev != null) {
                return mapAudioDeviceInfoToRoute(btDev)
            }
            val usbDev = outputs.firstOrNull { isUsbAudioType(it.type) }
            if (usbDev != null) {
                return mapAudioDeviceInfoToRoute(usbDev)
            }
            val wiredDev = outputs.firstOrNull { isWiredAudioType(it.type) }
            if (wiredDev != null) {
                return mapAudioDeviceInfoToRoute(wiredDev)
            }
        }

        return OutputRouteIconDrawable.RouteKind.PHONE to "Phone"
    }

    private fun isBluetoothAudioType(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
            type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            type == AudioDeviceInfo.TYPE_HEARING_AID ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                (type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                    type == AudioDeviceInfo.TYPE_BLE_BROADCAST))
    }

    private fun isUsbAudioType(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET
    }

    private fun isWiredAudioType(type: Int): Boolean {
        return type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            type == AudioDeviceInfo.TYPE_LINE_ANALOG
    }

    private fun mapAudioDeviceInfoToRoute(info: AudioDeviceInfo): Pair<OutputRouteIconDrawable.RouteKind, String> {
        val rawName = info.productName?.toString()?.trim()?.takeIf {
            it.isNotBlank() && !it.equals(Build.MODEL, ignoreCase = true)
        }
        return when {
            isBluetoothAudioType(info.type) -> {
                val label = rawName ?: HardwareActivityController.getActiveBluetoothDeviceName() ?: "Bluetooth"
                OutputRouteIconDrawable.RouteKind.BLUETOOTH to label
            }
            isUsbAudioType(info.type) -> {
                val label = rawName ?: "USB"
                OutputRouteIconDrawable.RouteKind.USB to label
            }
            isWiredAudioType(info.type) -> {
                val label = rawName ?: "Headphones"
                OutputRouteIconDrawable.RouteKind.WIRED to label
            }
            info.type == AudioDeviceInfo.TYPE_HDMI ||
                info.type == AudioDeviceInfo.TYPE_HDMI_ARC ||
                info.type == AudioDeviceInfo.TYPE_HDMI_EARC -> {
                OutputRouteIconDrawable.RouteKind.CAST to (rawName ?: "HDMI")
            }
            else -> OutputRouteIconDrawable.RouteKind.PHONE to "Phone"
        }
    }
}
