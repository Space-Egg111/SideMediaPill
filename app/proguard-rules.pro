# Preserve libxposed module metadata and resource entries
-adaptresourcefilecontents META-INF/xposed/java_init.list
-adaptresourcefilenames META-INF/xposed/*

# Keep libxposed API, service, annotations, and RemotePreferences interfaces
-keep class io.github.libxposed.** { *; }
-dontwarn io.github.libxposed.**

# Keep the libxposed module initializer declared in META-INF/xposed/java_init.list
-keep class com.sidemediapill.ModuleMain {
    public <init>();
    *;
}
-keep public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
    *;
}

# Keep companion Application, service state listener, and RemotePreferences contract
-keep class com.sidemediapill.App { *; }
-keep interface com.sidemediapill.App$ServiceStateListener { *; }
-keep class com.sidemediapill.PillPreferences { *; }
-keep class com.sidemediapill.PillPreferences$** { *; }
-keepclassmembers class * implements android.content.SharedPreferences$OnSharedPreferenceChangeListener {
    public void onSharedPreferenceChanged(android.content.SharedPreferences, java.lang.String);
}

# Keep hidden/reflective Android framework & SystemUI classes and signatures
-keep class android.view.ViewRootImpl { *; }
-keep class com.android.internal.graphics.drawable.BackgroundBlurDrawable { *; }
-dontwarn android.view.ViewRootImpl
-dontwarn com.android.internal.graphics.drawable.BackgroundBlurDrawable
-dontwarn com.android.systemui.**
-keep class com.android.systemui.** { *; }

# Keep reflective hidden APIs used by HardwareActivityController & ExpandedMediaCard
-keepclassmembers class android.view.View {
    public android.view.ViewRootImpl getViewRootImpl();
    public void setBackgroundBlurRadius(int);
}
-keepclassmembers class android.media.AudioManager {
    public java.util.List getDevicesForAttributes(android.media.AudioAttributes);
}
-keepclassmembers class android.bluetooth.BluetoothDevice {
    public boolean isConnected();
    public int getBatteryLevel();
    public boolean disconnect();
}
-keepclassmembers class android.bluetooth.BluetoothA2dp {
    public boolean disconnect(android.bluetooth.BluetoothDevice);
}
-keepclassmembers class android.bluetooth.BluetoothHeadset {
    public boolean disconnect(android.bluetooth.BluetoothDevice);
}
-keepclassmembers class android.net.wifi.WifiManager {
    public boolean isWifiApEnabled();
    public void registerSoftApCallback(java.util.concurrent.Executor, android.net.wifi.WifiManager$SoftApCallback);
    public boolean stopSoftAp();
}
-keep class android.net.wifi.WifiManager$SoftApCallback { *; }
-keep class android.net.TetheringManager$TetheringEventCallback { *; }
-dontwarn android.net.wifi.WifiManager$SoftApCallback
-dontwarn android.net.TetheringManager$TetheringEventCallback
