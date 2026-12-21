package com.sidemediapill

import android.util.Log
import java.lang.reflect.Method

/**
 * Small reflection helper for SideMediaPill's private-API calls.
 *
 * Every failure is logged once per call site (deduplicated by key) instead of being
 * swallowed silently, so when an OS update removes or renames a SystemUI/framework
 * internal, the breakage shows up in logcat rather than as a dead feature.
 */
object Reflect {
    private val warnedKeys = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /**
     * Resolves a class by name using the default class loader, or null when missing
     * (logged once per [key]).
     */
    fun forName(key: String, className: String): Class<*>? {
        return try {
            Class.forName(className)
        } catch (t: Throwable) {
            warnOnce(key, "reflect: class $className unavailable: ${t.message}")
            null
        }
    }

    /**
     * Resolves a class by name using [classLoader] with explicit [initialize] flag, or null
     * when missing (logged once per [key]).
     */
    fun forName(
        key: String,
        className: String,
        initialize: Boolean,
        classLoader: ClassLoader
    ): Class<*>? {
        return try {
            Class.forName(className, initialize, classLoader)
        } catch (t: Throwable) {
            warnOnce(key, "reflect: class $className unavailable: ${t.message}")
            null
        }
    }

    /**
     * Resolves a method on [clazz], or null when missing (logged once per [key]).
     */
    fun method(key: String, clazz: Class<*>, name: String, vararg paramTypes: Class<*>): Method? {
        return try {
            clazz.getMethod(name, *paramTypes)
        } catch (t: Throwable) {
            warnOnce(key, "reflect: $name not found on ${clazz.name}: ${t.message}")
            null
        }
    }

    /**
     * Invokes [method] on [target] and returns its result, or null on any failure
     * (logged once per [key]).
     */
    fun invokeForResult(key: String, method: Method?, target: Any?, vararg args: Any?): Any? {
        if (method == null) return null
        return try {
            method.invoke(target, *args)
        } catch (t: Throwable) {
            warnOnce(key, "reflect: ${method.name} invoke failed: ${t.message}")
            null
        }
    }

    /**
     * Invokes [method] on [target] and reports success. The return value is discarded;
     * true means the call completed without throwing (void methods included).
     */
    fun invokeUnit(key: String, method: Method?, target: Any?, vararg args: Any?): Boolean {
        if (method == null) return false
        return try {
            method.invoke(target, *args)
            true
        } catch (t: Throwable) {
            warnOnce(key, "reflect: ${method.name} invoke failed: ${t.message}")
            false
        }
    }

    fun warnOnce(key: String, message: String) {
        if (warnedKeys.add(key)) {
            Log.w(ModuleMain.TAG, message)
        }
    }
}