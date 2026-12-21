package com.sidemediapill

import android.content.SharedPreferences
import android.service.notification.StatusBarNotification
import android.util.Log
import android.view.ViewGroup
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

class ModuleMain : XposedModule() {

    private val hookInstalled = AtomicBoolean(false)
    private var remotePrefs: SharedPreferences? = null

    @Volatile
    private var notifCollectionRef: Any? = null

    @Volatile
    private var notificationListenerRef: android.service.notification.NotificationListenerService? = null

    // Keep a strong reference because SharedPreferences stores listeners in a WeakHashMap.
    private val prefChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        Log.d(TAG, "RemotePreference changed: $key")
        PillPreferences.updateFrom(prefs)
    }

    companion object {
        const val TAG = "SideMediaPill"
        const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    }

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        log(Log.INFO, TAG, "onModuleLoaded: process=${param.processName}, api=$apiVersion")
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if (!param.isFirstPackage || param.packageName != SYSTEM_UI_PACKAGE) return
        if (hookInstalled.get()) return

        try {
            val statusBarViewClass = Reflect.forName(
                "systemui.phoneStatusBarView",
                "com.android.systemui.statusbar.phone.PhoneStatusBarView",
                false,
                param.classLoader
            ) ?: return

            if (!hookInstalled.compareAndSet(false, true)) return
            log(Log.INFO, TAG, "Hooking $SYSTEM_UI_PACKAGE")

            initRemotePreferences()
            installNotificationHooks(param.classLoader)
            installLockscreenHooks(param.classLoader)

            val hookMethod = findDeclaredOrSuperMethod(statusBarViewClass, "onFinishInflate")
                ?: findDeclaredOrSuperMethod(statusBarViewClass, "onAttachedToWindow")

            if (hookMethod == null) {
                log(Log.ERROR, TAG, "Could not find onFinishInflate or onAttachedToWindow on PhoneStatusBarView")
                return
            }

            hook(hookMethod).intercept { chain ->
                val result = chain.proceed()
                val view = chain.thisObject as? ViewGroup
                if (view != null && statusBarViewClass.isInstance(view)) {
                    view.post {
                        try {
                            LiveActivityManager.init(view.context)
                            AnimationPolicy.install(view.context)
                            syncInitialNotifications()
                            StatusBarMediaPillController.attachIfNeeded(view)
                            FullTopBarController.attachIfNeeded(view)
                        } catch (t: Throwable) {
                            log(Log.ERROR, TAG, "Failed to attach media pill", t)
                        }
                    }
                    view.postDelayed({ syncInitialNotifications() }, 1000L)
                }
                result
            }
            log(Log.INFO, TAG, "Hooked PhoneStatusBarView.${hookMethod.name}")
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "Error setting up SystemUI hooks", t)
        }
    }

    private fun installNotificationHooks(classLoader: ClassLoader) {
        hookNotificationListener(classLoader)
        hookNotifCollection(classLoader)
        hookNotificationEntryManager(classLoader)
    }

    private fun installLockscreenHooks(classLoader: ClassLoader) {
        hookKeyguardStateController(classLoader)
        hookShadeWindowView(classLoader)
        hookKeyguardBottomAreaView(classLoader)
    }

    private fun hookKeyguardStateController(classLoader: ClassLoader) {
        try {
            val kscImplClass = Reflect.forName(
                "systemui.kscImpl",
                "com.android.systemui.statusbar.policy.KeyguardStateControllerImpl",
                false,
                classLoader
            ) ?: return
            val callbackInterface = Reflect.forName(
                "systemui.kscCallback",
                "com.android.systemui.statusbar.policy.KeyguardStateController\$Callback",
                false,
                classLoader
            )

            val callbackProxy = callbackInterface?.let { cbClass ->
                java.lang.reflect.Proxy.newProxyInstance(
                    classLoader,
                    arrayOf(cbClass)
                ) { _, method, _ ->
                    LockscreenNowBarController.onKeyguardStateChanged()
                    when (method.returnType) {
                        java.lang.Boolean.TYPE -> false
                        java.lang.Integer.TYPE -> 0
                        else -> null
                    }
                }
            }

            for (ctor in kscImplClass.declaredConstructors) {
                hook(ctor).intercept { chain ->
                    val res = chain.proceed()
                    val instance = chain.thisObject
                    if (instance != null) {
                        LockscreenNowBarController.setKeyguardStateController(instance)
                        if (callbackProxy != null) {
                            val addCallback = Reflect.method(
                                "systemui.kscImpl.addCallback",
                                kscImplClass,
                                "addCallback",
                                callbackInterface
                            )
                            Reflect.invokeUnit(
                                "systemui.kscImpl.addCallback",
                                addCallback,
                                instance,
                                callbackProxy
                            )
                        }
                    }
                    res
                }
            }

            val watchedMethods = setOf(
                "notifyKeyguardState",
                "setOccluded",
                "notifyKeyguardChanged",
                "setKeyguardFadingAway",
                "notifyKeyguardDoneFading",
                "setLaunchTransitionFadingAway"
            )
            var hookedMethods = 0
            for (method in kscImplClass.declaredMethods) {
                if (method.name in watchedMethods) {
                    hook(method).intercept { chain ->
                        val res = chain.proceed()
                        LockscreenNowBarController.setKeyguardStateController(chain.thisObject)
                        LockscreenNowBarController.onKeyguardStateChanged()
                        res
                    }
                    hookedMethods++
                }
            }
            log(Log.INFO, TAG, "Hooked KeyguardStateControllerImpl ($hookedMethods methods)")
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "KeyguardStateControllerImpl hook unavailable: ${t.message}")
        }
    }

    private fun hookShadeWindowView(classLoader: ClassLoader) {
        val candidates = arrayOf(
            "com.android.systemui.shade.NotificationShadeWindowView",
            "com.android.systemui.statusbar.phone.NotificationShadeWindowView"
        )
        for (className in candidates) {
            val shadeClass = try {
                Class.forName(className, false, classLoader)
            } catch (_: ClassNotFoundException) {
                continue
            }
            val inflateMethod = findDeclaredOrSuperMethod(shadeClass, "onFinishInflate")
            val attachMethod = findDeclaredOrSuperMethod(shadeClass, "onAttachedToWindow")
            var hookedAny = false
            for (method in listOfNotNull(inflateMethod, attachMethod).distinct()) {
                hook(method).intercept { chain ->
                    val res = chain.proceed()
                    val view = chain.thisObject as? ViewGroup
                    if (view != null && shadeClass.isInstance(view)) {
                        view.post {
                            try {
                                LiveActivityManager.init(view.context)
                                LockscreenNowBarController.attachIfNeeded(view)
                            } catch (t: Throwable) {
                                log(Log.ERROR, TAG, "Failed to attach LockscreenNowBar", t)
                            }
                        }
                    }
                    res
                }
                hookedAny = true
            }
            if (hookedAny) {
                log(Log.INFO, TAG, "Hooked $className for LockscreenNowBar")
                return
            }
        }
        Reflect.warnOnce(
            "systemui.shadeWindowView",
            "No NotificationShadeWindowView candidate resolved/hooked (${candidates.joinToString()})"
        )
    }

    private fun hookKeyguardBottomAreaView(classLoader: ClassLoader) {
        try {
            val kbaClass = Reflect.forName(
                "systemui.keyguardBottomAreaView",
                "com.android.systemui.statusbar.phone.KeyguardBottomAreaView",
                false,
                classLoader
            ) ?: return
            val inflateMethod = findDeclaredOrSuperMethod(kbaClass, "onFinishInflate")
                ?: findDeclaredOrSuperMethod(kbaClass, "onAttachedToWindow")
            if (inflateMethod == null) {
                Reflect.warnOnce(
                    "systemui.keyguardBottomAreaView.lifecycle",
                    "Neither onFinishInflate nor onAttachedToWindow found on KeyguardBottomAreaView"
                )
                return
            }
            hook(inflateMethod).intercept { chain ->
                val res = chain.proceed()
                val view = chain.thisObject as? android.view.View
                if (view != null && kbaClass.isInstance(view)) {
                    view.post {
                        try {
                            LockscreenNowBarController.onKeyguardBottomAreaInflated(view)
                        } catch (_: Throwable) {
                        }
                    }
                }
                res
            }
            log(Log.INFO, TAG, "Hooked KeyguardBottomAreaView.${inflateMethod.name}")
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "KeyguardBottomAreaView hook unavailable: ${t.message}")
        }
    }

    private fun hookNotificationEntryManager(classLoader: ClassLoader) {
        try {
            val nemClass = Class.forName(
                "com.android.systemui.statusbar.notification.NotificationEntryManager",
                false,
                classLoader
            )
            var hooked = 0
            for (method in nemClass.declaredMethods) {
                if (method.parameterCount >= 1 &&
                    StatusBarNotification::class.java.isAssignableFrom(method.parameterTypes[0])
                ) {
                    val isRemoval = method.name.contains("remove", ignoreCase = true)
                    hook(method).intercept { chain ->
                        val sbn = chain.args[0] as? StatusBarNotification
                        val res = chain.proceed()
                        if (isRemoval) {
                            LiveActivityManager.onNotificationRemoved(sbn)
                        } else {
                            LiveActivityManager.onNotificationPosted(sbn)
                        }
                        res
                    }
                    hooked++
                }
            }
            if (hooked > 0) {
                log(Log.INFO, TAG, "Hooked NotificationEntryManager ($hooked SBN methods)")
            }
        } catch (t: Throwable) {
            // NotificationEntryManager was removed in the modern SystemUI notif pipeline (expected on Android 13+).
            log(Log.DEBUG, TAG, "NotificationEntryManager unavailable (using NotifCollection): ${t.message}")
        }
    }

    private fun hookNotificationListener(classLoader: ClassLoader) {
        try {
            val listenerClass = Reflect.forName(
                "systemui.notificationListener",
                "com.android.systemui.statusbar.NotificationListener",
                false,
                classLoader
            ) ?: return

            for (ctor in listenerClass.declaredConstructors) {
                hook(ctor).intercept { chain ->
                    val res = chain.proceed()
                    (chain.thisObject as? android.service.notification.NotificationListenerService)?.let {
                        notificationListenerRef = it
                    }
                    res
                }
            }

            val onListenerConnected = findDeclaredOrSuperMethod(listenerClass, "onListenerConnected")
            if (onListenerConnected != null) {
                hook(onListenerConnected).intercept { chain ->
                    val res = chain.proceed()
                    val listener = chain.thisObject as? android.service.notification.NotificationListenerService
                    if (listener != null) {
                        notificationListenerRef = listener
                        syncFromListener(listener)
                    }
                    res
                }
            } else {
                Reflect.warnOnce(
                    "systemui.notificationListener.onListenerConnected",
                    "onListenerConnected not found on NotificationListener"
                )
            }

            for (method in listenerClass.declaredMethods) {
                if (method.name == "onNotificationPosted" &&
                    method.parameterCount >= 1 &&
                    StatusBarNotification::class.java.isAssignableFrom(method.parameterTypes[0])
                ) {
                    hook(method).intercept { chain ->
                        (chain.thisObject as? android.service.notification.NotificationListenerService)?.let {
                            notificationListenerRef = it
                        }
                        val sbn = chain.args[0] as? StatusBarNotification
                        val res = chain.proceed()
                        LiveActivityManager.onNotificationPosted(sbn)
                        res
                    }
                } else if (method.name == "onNotificationRemoved" &&
                    method.parameterCount >= 1 &&
                    StatusBarNotification::class.java.isAssignableFrom(method.parameterTypes[0])
                ) {
                    hook(method).intercept { chain ->
                        val sbn = chain.args[0] as? StatusBarNotification
                        val res = chain.proceed()
                        LiveActivityManager.onNotificationRemoved(sbn)
                        res
                    }
                }
            }
            log(Log.INFO, TAG, "Hooked NotificationListener")
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "NotificationListener hook unavailable: ${t.message}")
        }
    }

    private fun hookNotifCollection(classLoader: ClassLoader) {
        try {
            val notifCollectionClass = Reflect.forName(
                "systemui.notifCollection",
                "com.android.systemui.statusbar.notification.collection.NotifCollection",
                false,
                classLoader
            ) ?: return

            for (ctor in notifCollectionClass.declaredConstructors) {
                hook(ctor).intercept { chain ->
                    val res = chain.proceed()
                    notifCollectionRef = chain.thisObject
                    res
                }
            }

            var hookedCount = 0
            for (method in notifCollectionClass.declaredMethods) {
                if (method.parameterCount >= 1 &&
                    StatusBarNotification::class.java.isAssignableFrom(method.parameterTypes[0])
                ) {
                    val isRemoval = method.name.contains("remove", ignoreCase = true)
                    hook(method).intercept { chain ->
                        notifCollectionRef = chain.thisObject
                        val sbn = chain.args[0] as? StatusBarNotification
                        val res = chain.proceed()
                        if (isRemoval) {
                            LiveActivityManager.onNotificationRemoved(sbn)
                        } else {
                            LiveActivityManager.onNotificationPosted(sbn)
                        }
                        res
                    }
                    hookedCount++
                }
            }
            log(Log.INFO, TAG, "Hooked NotifCollection ($hookedCount SBN methods)")
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "NotifCollection hook unavailable: ${t.message}")
        }
    }

    private fun syncFromListener(listener: android.service.notification.NotificationListenerService) {
        try {
            val active = listener.activeNotifications
            if (active != null) {
                LiveActivityManager.syncFromCollectionEntries(active.toList())
                log(Log.INFO, TAG, "Synced ${active.size} active notifications from NotificationListener")
            }
        } catch (t: Throwable) {
            log(Log.WARN, TAG, "getActiveNotifications failed: ${t.message}")
        }
    }

    private fun syncInitialNotifications() {
        notificationListenerRef?.let { syncFromListener(it) }
        val collection = notifCollectionRef ?: return
        val getAllNotifs = Reflect.method(
            "systemui.notifCollection.getAllNotifs",
            collection.javaClass,
            "getAllNotifs"
        )
        val entries = Reflect.invokeForResult(
            "systemui.notifCollection.getAllNotifs",
            getAllNotifs,
            collection
        ) as? Collection<*>
        if (entries != null) {
            LiveActivityManager.syncFromCollectionEntries(entries)
        }
    }

    private fun initRemotePreferences() {
        try {
            val prefs = getRemotePreferences(PillPreferences.PREFS_NAME)
            remotePrefs = prefs
            PillPreferences.updateFrom(prefs)
            prefs.registerOnSharedPreferenceChangeListener(prefChangeListener)
            log(Log.INFO, TAG, "Registered RemotePreferences listener for ${PillPreferences.PREFS_NAME}")
        } catch (t: Throwable) {
            log(Log.ERROR, TAG, "Failed to register RemotePreferences", t)
        }
    }

    private fun findDeclaredOrSuperMethod(clazz: Class<*>, name: String): Method? {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            try {
                return current.getDeclaredMethod(name)
            } catch (_: NoSuchMethodException) {
                current = current.superclass
            }
        }
        return null
    }
}
