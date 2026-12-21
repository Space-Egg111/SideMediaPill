package com.sidemediapill

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.sidemediapill.databinding.ActivityMainBinding
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedService.OnScopeEventListener
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

@SuppressLint("SetTextI18n")
class MainActivity : AppCompatActivity(), App.ServiceStateListener {

    private var mService: XposedService? = null
    private var remotePrefs: SharedPreferences? = null
    private lateinit var binding: ActivityMainBinding
    private var isBindingUi = false
    private var ignoredPackages: MutableSet<String> = HashSet()
    private var ignoredBluetoothDevices: MutableSet<String> = HashSet()
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private val btPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            showIgnoredBluetoothDialog()
        } else {
            Toast.makeText(
                this,
                "Bluetooth permission is required to list paired devices",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private val scopeCallback = object : OnScopeEventListener {
        override fun onScopeRequestApproved(approved: List<String>) {
            runOnUiThread {
                Toast.makeText(
                    this@MainActivity,
                    "Scope approved: $approved",
                    Toast.LENGTH_SHORT
                ).show()
                updateStatusCard(mService)
            }
        }

        override fun onScopeRequestFailed(message: String) {
            runOnUiThread {
                Toast.makeText(
                    this@MainActivity,
                    "Scope request failed: $message",
                    Toast.LENGTH_SHORT
                ).show()
                updateStatusCard(mService)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets()
        setupUiListeners()
        setControlsEnabled(false)
    }

    private fun applySystemBarInsets() {
        val baseHoriz = dp(18)
        val baseTop = dp(20)
        val baseBottom = dp(32)
        ViewCompat.setOnApplyWindowInsetsListener(binding.mainContentContainer) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(
                baseHoriz + insets.left,
                baseTop + insets.top,
                baseHoriz + insets.right,
                baseBottom + insets.bottom
            )
            windowInsets
        }
        ViewCompat.requestApplyInsets(binding.mainContentContainer)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).roundToInt()

    override fun onStart() {
        super.onStart()
        App.addServiceStateListener(this, true)
    }

    override fun onStop() {
        App.removeServiceStateListener(this)
        super.onStop()
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onServiceStateChanged(service: XposedService?) {
        mService = service
        runOnUiThread {
            updateStatusCard(service)
            if (service != null) {
                remotePrefs = service.getRemotePreferences(PillPreferences.PREFS_NAME)
                bindPreferences(remotePrefs)
                setControlsEnabled(true)
            } else {
                remotePrefs = null
                setControlsEnabled(false)
            }
        }
    }

    private fun updateStatusCard(service: XposedService?) {
        val dot = GradientDrawable().apply { shape = GradientDrawable.OVAL }
        if (service == null) {
            dot.setColor(ContextCompat.getColor(this, R.color.smp_inactive_amber))
            binding.statusDot.background = dot
            binding.statusTitle.text = "LSPosed Inactive"
            binding.statusSubtitle.text =
                "Enable SideMediaPill in LSPosed Manager for com.android.systemui"
            binding.btnRequestScope.visibility = View.GONE
            return
        }

        val scope = service.scope
        val hasSystemUiScope = scope.contains(ModuleMain.SYSTEM_UI_PACKAGE)
        val hookedSystemUi = if (service.apiVersion >= 102) {
            service.runningTargets.any {
                it.processName == ModuleMain.SYSTEM_UI_PACKAGE
            }
        } else {
            hasSystemUiScope
        }

        if (hasSystemUiScope && hookedSystemUi) {
            dot.setColor(ContextCompat.getColor(this, R.color.smp_active_green))
            binding.statusTitle.text = "Active in SystemUI"
            binding.statusSubtitle.text =
                "${service.frameworkName} ${service.frameworkVersion} · Scope: com.android.systemui"
            binding.btnRequestScope.visibility = View.GONE
        } else if (hasSystemUiScope) {
            dot.setColor(ContextCompat.getColor(this, R.color.smp_inactive_amber))
            binding.statusTitle.text = "Scoped — Restart SystemUI"
            binding.statusSubtitle.text =
                "${service.frameworkName} ${service.frameworkVersion} · SystemUI not yet hooked"
            binding.btnRequestScope.visibility = View.GONE
        } else {
            dot.setColor(ContextCompat.getColor(this, R.color.smp_inactive_amber))
            binding.statusTitle.text = "SystemUI Scope Missing"
            binding.statusSubtitle.text = "Grant com.android.systemui scope to activate module"
            binding.btnRequestScope.visibility = View.VISIBLE
        }
        binding.statusDot.background = dot
    }

    private fun bindPreferences(prefs: SharedPreferences?) {
        val snap = if (prefs != null) PillPreferences.readSnapshot(prefs) else PillPreferences.Snapshot()
        isBindingUi = true
        try {
            binding.switchEnablePill.isChecked = snap.enabled
            binding.switchShowArt.isChecked = snap.showAlbumArt
            binding.switchShowMarquee.isChecked = snap.showMarqueeTitle
            binding.switchShowSyncedLyrics.isChecked = snap.showSyncedLyrics
            binding.switchAbsorbSystemChips.isChecked = snap.absorbSystemChips
            ignoredPackages = snap.ignoredPackages.toMutableSet()
            updateIgnoredAppsSummary()

            binding.sliderMaxWidth.value = snap.maxWidthDp.toFloat()
            binding.valueMaxWidth.text = "${snap.maxWidthDp} dp"

            binding.sliderCornerRadius.value = snap.cornerRadiusDp.toFloat()
            binding.valueCornerRadius.text = "${snap.cornerRadiusDp} dp"

            binding.sliderStatusBarHeight.value = snap.statusBarPillHeightDp.toFloat()
            binding.valueStatusBarHeight.text = "${snap.statusBarPillHeightDp} dp"

            binding.sliderStatusBarScale.value = snap.statusBarPillScalePct.toFloat()
            binding.valueStatusBarScale.text = "${snap.statusBarPillScalePct}%"

            val checkedButtonId = when (snap.swipeAction) {
                PillPreferences.SWIPE_PLAY_PAUSE -> R.id.btn_swipe_play_pause
                PillPreferences.SWIPE_DISABLED -> R.id.btn_swipe_disabled
                else -> R.id.btn_swipe_skip
            }
            binding.toggleSwipeAction.check(checkedButtonId)

            binding.switchDynamicColors.isChecked = snap.dynamicColors

            val backdropChipId = when (snap.cardBackdropStyle) {
                PillPreferences.BACKDROP_AMBIENT_PULSE -> R.id.chip_backdrop_ambient_pulse
                PillPreferences.BACKDROP_VINYL_ART -> R.id.chip_backdrop_vinyl_art
                PillPreferences.BACKDROP_SOLID_DARK -> R.id.chip_backdrop_solid_dark
                else -> R.id.chip_backdrop_ken_burns
            }
            binding.chipsBackdropStyle.check(backdropChipId)

            val progressChipId = when (snap.progressBarStyle) {
                PillPreferences.PROGRESS_DOUBLE_WAVE -> R.id.chip_progress_double
                PillPreferences.PROGRESS_EQUALIZER_BARS -> R.id.chip_progress_equalizer
                PillPreferences.PROGRESS_CLASSIC_PILL -> R.id.chip_progress_classic
                else -> R.id.chip_progress_squiggly
            }
            binding.chipsProgressStyle.check(progressChipId)

            val steppedSpeed = ((snap.waveSpeed * 10f).roundToInt() / 10f)
                .coerceIn(PillPreferences.MIN_WAVE_SPEED, PillPreferences.MAX_WAVE_SPEED)
            binding.sliderWaveSpeed.value = steppedSpeed
            binding.valueWaveSpeed.text = String.format(Locale.US, "%.1fx", steppedSpeed)

            binding.sliderGlassBlur.value = snap.glassBlurRadiusPx.toFloat()
            binding.valueGlassBlur.text = "${snap.glassBlurRadiusPx} px"

            binding.sliderM3Tint.value = snap.m3TintStrength.toFloat()
            binding.valueM3Tint.text = "${snap.m3TintStrength}%"

            binding.switchGlassMediaCard.isChecked = snap.glassMediaCard

            binding.switchLockscreenPill.isChecked = snap.lockscreenPillEnabled
            binding.sliderLockscreenOffset.value = snap.lockscreenBottomOffsetDp.toFloat()
            binding.valueLockscreenOffset.text = "${snap.lockscreenBottomOffsetDp} dp"
            binding.sliderLockscreenMaxWidth.value = snap.lockscreenPillMaxWidthDp.toFloat()
            binding.valueLockscreenMaxWidth.text = "${snap.lockscreenPillMaxWidthDp} dp"
            binding.sliderLockscreenHeight.value = snap.lockscreenPillHeightDp.toFloat()
            binding.valueLockscreenHeight.text = "${snap.lockscreenPillHeightDp} dp"
            binding.switchCatTimers.isChecked = snap.categoryTimers
            binding.switchCatNavigation.isChecked = snap.categoryNavigation
            binding.switchCatLiveUpdates.isChecked = snap.categoryLiveUpdates
            binding.switchCatCalls.isChecked = snap.categoryCalls
            binding.switchCatDownloadsRecordings.isChecked = snap.categoryDownloadsRecordings
            binding.switchHapticFeedback.isChecked = snap.hapticFeedback
            binding.switchHwFlashlight.isChecked = snap.hwFlashlightEnabled
            binding.switchHwBluetooth.isChecked = snap.hwBluetoothEnabled
            binding.switchHwCharging.isChecked = snap.hwChargingEnabled
            binding.switchHwHotspot.isChecked = snap.hwHotspotEnabled

            binding.switchDoubleTapPlayPause.isChecked = snap.doubleTapPlayPause
            binding.switchVolumeSwipeGesture.isChecked = snap.volumeSwipeGesture

            binding.sliderExpandedArtworkSize.value = snap.expandedArtworkSizeDp.toFloat()
            binding.valueExpandedArtworkSize.text = "${snap.expandedArtworkSizeDp} dp"

            ignoredBluetoothDevices = snap.ignoredBluetoothDevices.toMutableSet()
            updateIgnoredBluetoothSummary()

            binding.sliderBtTimeout.value = snap.btActivityTimeoutSec.toFloat()
            binding.valueBtTimeout.text = formatBtTimeout(snap.btActivityTimeoutSec)

            binding.switchAutoExpandEnabled.isChecked = snap.autoExpandEnabled
            val autoExpandChipId = when (snap.autoExpandStyle) {
                PillPreferences.AUTO_EXPAND_NONE -> R.id.chip_auto_expand_none
                PillPreferences.AUTO_EXPAND_FULL -> R.id.chip_auto_expand_full
                else -> R.id.chip_auto_expand_inline
            }
            binding.chipsAutoExpandStyle.check(autoExpandChipId)

            val steppedDuration = ((snap.autoExpandDurationSec * 2f).roundToInt() / 2f)
                .coerceIn(PillPreferences.MIN_AUTO_EXPAND_DURATION_SEC, PillPreferences.MAX_AUTO_EXPAND_DURATION_SEC)
            binding.sliderAutoExpandDuration.value = steppedDuration
            binding.valueAutoExpandDuration.text = String.format(Locale.US, "%.1fs", steppedDuration)

            binding.switchAutoExpandTrack.isChecked = snap.autoExpandTrackChange
            binding.switchAutoExpandBluetooth.isChecked = snap.autoExpandBluetooth
            binding.switchAutoExpandCharging.isChecked = snap.autoExpandCharging
            binding.switchAutoExpandTimerNav.isChecked = snap.autoExpandTimerNav
        } finally {
            isBindingUi = false
        }
    }

    private fun setupUiListeners() {
        binding.btnRequestScope.setOnClickListener {
            mService?.requestScope(listOf(ModuleMain.SYSTEM_UI_PACKAGE), scopeCallback)
        }

        binding.btnRestartSystemui.setOnClickListener {
            restartSystemUi()
        }

        binding.switchEnablePill.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_ENABLED, isChecked) }
            }
        }

        binding.switchShowArt.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_SHOW_ALBUM_ART, isChecked) }
            }
        }

        binding.switchShowMarquee.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_SHOW_MARQUEE, isChecked) }
            }
        }

        binding.switchShowSyncedLyrics.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_SHOW_SYNCED_LYRICS, isChecked) }
            }
        }

        binding.switchAbsorbSystemChips.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_ABSORB_SYSTEM_CHIPS, isChecked) }
            }
        }

        binding.sliderMaxWidth.addOnChangeListener { _, value, fromUser ->
            val dpVal = value.toInt()
            binding.valueMaxWidth.text = "$dpVal dp"
            if (fromUser && !isBindingUi) {
                editPrefs { putInt(PillPreferences.KEY_MAX_WIDTH_DP, dpVal) }
            }
        }

        binding.sliderCornerRadius.addOnChangeListener { _, value, fromUser ->
            val dpVal = value.toInt()
            binding.valueCornerRadius.text = "$dpVal dp"
            if (fromUser && !isBindingUi) {
                editPrefs { putInt(PillPreferences.KEY_CORNER_RADIUS_DP, dpVal) }
            }
        }

        binding.sliderStatusBarHeight.addOnChangeListener { _, value, fromUser ->
            val dpVal = value.roundToInt()
                .coerceIn(PillPreferences.MIN_STATUS_BAR_PILL_HEIGHT_DP, PillPreferences.MAX_STATUS_BAR_PILL_HEIGHT_DP)
            binding.valueStatusBarHeight.text = "$dpVal dp"
            if (fromUser && !isBindingUi) {
                editPrefs { putInt(PillPreferences.KEY_STATUS_BAR_PILL_HEIGHT_DP, dpVal) }
            }
        }

        binding.sliderStatusBarScale.addOnChangeListener { _, value, fromUser ->
            val pctVal = value.roundToInt()
                .coerceIn(PillPreferences.MIN_STATUS_BAR_PILL_SCALE_PCT, PillPreferences.MAX_STATUS_BAR_PILL_SCALE_PCT)
            binding.valueStatusBarScale.text = "$pctVal%"
            if (fromUser && !isBindingUi) {
                editPrefs { putInt(PillPreferences.KEY_STATUS_BAR_PILL_SCALE_PCT, pctVal) }
            }
        }

        binding.toggleSwipeAction.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isBindingUi) return@addOnButtonCheckedListener
            val action = when (checkedId) {
                R.id.btn_swipe_play_pause -> PillPreferences.SWIPE_PLAY_PAUSE
                R.id.btn_swipe_disabled -> PillPreferences.SWIPE_DISABLED
                else -> PillPreferences.SWIPE_SKIP_TRACK
            }
            editPrefs { putString(PillPreferences.KEY_SWIPE_ACTION, action) }
        }

        binding.switchDynamicColors.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_DYNAMIC_COLORS, isChecked) }
            }
        }

        binding.chipsBackdropStyle.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isBindingUi || checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
            val style = when (checkedIds.first()) {
                R.id.chip_backdrop_ambient_pulse -> PillPreferences.BACKDROP_AMBIENT_PULSE
                R.id.chip_backdrop_vinyl_art -> PillPreferences.BACKDROP_VINYL_ART
                R.id.chip_backdrop_solid_dark -> PillPreferences.BACKDROP_SOLID_DARK
                else -> PillPreferences.BACKDROP_KEN_BURNS
            }
            editPrefs { putString(PillPreferences.KEY_CARD_BACKDROP_STYLE, style) }
        }

        binding.chipsProgressStyle.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isBindingUi || checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
            val style = when (checkedIds.first()) {
                R.id.chip_progress_double -> PillPreferences.PROGRESS_DOUBLE_WAVE
                R.id.chip_progress_equalizer -> PillPreferences.PROGRESS_EQUALIZER_BARS
                R.id.chip_progress_classic -> PillPreferences.PROGRESS_CLASSIC_PILL
                else -> PillPreferences.PROGRESS_SQUIGGLY_WAVE
            }
            editPrefs { putString(PillPreferences.KEY_PROGRESS_BAR_STYLE, style) }
        }

        binding.sliderWaveSpeed.addOnChangeListener { _, value, fromUser ->
            val rounded = ((value * 10f).roundToInt() / 10f)
                .coerceIn(PillPreferences.MIN_WAVE_SPEED, PillPreferences.MAX_WAVE_SPEED)
            binding.valueWaveSpeed.text = String.format(Locale.US, "%.1fx", rounded)
            if (fromUser && !isBindingUi) {
                editPrefs { putFloat(PillPreferences.KEY_WAVE_SPEED, rounded) }
            }
        }

        binding.sliderGlassBlur.addOnChangeListener { _, value, fromUser ->
            val pxVal = value.roundToInt()
                .coerceIn(PillPreferences.MIN_BLUR_RADIUS_PX, PillPreferences.MAX_BLUR_RADIUS_PX)
            binding.valueGlassBlur.text = "$pxVal px"
            if (fromUser && !isBindingUi) {
                editPrefs { putInt(PillPreferences.KEY_GLASS_BLUR_RADIUS_PX, pxVal) }
            }
        }

        binding.sliderM3Tint.addOnChangeListener { _, value, fromUser ->
            val pctVal = value.roundToInt()
                .coerceIn(PillPreferences.MIN_M3_TINT_STRENGTH, PillPreferences.MAX_M3_TINT_STRENGTH)
            binding.valueM3Tint.text = "$pctVal%"
            if (fromUser && !isBindingUi) {
                editPrefs { putInt(PillPreferences.KEY_M3_TINT_STRENGTH, pctVal) }
            }
        }

        binding.switchGlassMediaCard.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_GLASS_MEDIA_CARD, isChecked) }
            }
        }

        binding.switchLockscreenPill.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_LOCKSCREEN_PILL_ENABLED, isChecked) }
            }
        }

        binding.sliderLockscreenOffset.addOnChangeListener { _, value, fromUser ->
            val dpVal = value.roundToInt()
                .coerceIn(PillPreferences.MIN_LOCKSCREEN_OFFSET_DP, PillPreferences.MAX_LOCKSCREEN_OFFSET_DP)
            binding.valueLockscreenOffset.text = "$dpVal dp"
            if (fromUser && !isBindingUi) {
                editPrefs { putInt(PillPreferences.KEY_LOCKSCREEN_BOTTOM_OFFSET_DP, dpVal) }
            }
        }

        binding.sliderLockscreenMaxWidth.addOnChangeListener { _, value, fromUser ->
            val dpVal = value.roundToInt()
                .coerceIn(PillPreferences.MIN_LOCKSCREEN_WIDTH_DP, PillPreferences.MAX_LOCKSCREEN_WIDTH_DP)
            binding.valueLockscreenMaxWidth.text = "$dpVal dp"
            if (fromUser && !isBindingUi) {
                editPrefs { putInt(PillPreferences.KEY_LOCKSCREEN_PILL_MAX_WIDTH_DP, dpVal) }
            }
        }

        binding.sliderLockscreenHeight.addOnChangeListener { _, value, fromUser ->
            val dpVal = value.roundToInt()
                .coerceIn(PillPreferences.MIN_LOCKSCREEN_PILL_HEIGHT_DP, PillPreferences.MAX_LOCKSCREEN_PILL_HEIGHT_DP)
            binding.valueLockscreenHeight.text = "$dpVal dp"
            if (fromUser && !isBindingUi) {
                editPrefs { putInt(PillPreferences.KEY_LOCKSCREEN_PILL_HEIGHT_DP, dpVal) }
            }
        }

        binding.switchCatTimers.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_CATEGORY_TIMERS, isChecked) }
            }
        }

        binding.switchCatNavigation.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_CATEGORY_NAVIGATION, isChecked) }
            }
        }

        binding.switchCatLiveUpdates.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_CATEGORY_LIVE_UPDATES, isChecked) }
            }
        }

        binding.switchCatCalls.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_CATEGORY_CALLS, isChecked) }
            }
        }

        binding.switchCatDownloadsRecordings.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_CATEGORY_DOWNLOADS_RECORDINGS, isChecked) }
            }
        }

        binding.btnIgnoredApps.setOnClickListener {
            showIgnoredAppsDialog()
        }

        binding.rowIgnoredApps.setOnClickListener {
            if (binding.btnIgnoredApps.isEnabled) {
                showIgnoredAppsDialog()
            }
        }

        binding.switchHapticFeedback.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_HAPTIC_FEEDBACK, isChecked) }
            }
        }

        binding.switchHwFlashlight.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_HW_FLASHLIGHT, isChecked) }
            }
        }

        binding.switchHwBluetooth.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_HW_BLUETOOTH, isChecked) }
            }
        }

        binding.switchHwCharging.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_HW_CHARGING, isChecked) }
            }
        }

        binding.switchHwHotspot.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_HW_HOTSPOT, isChecked) }
            }
        }

        binding.switchDoubleTapPlayPause.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_DOUBLE_TAP_PLAY_PAUSE, isChecked) }
            }
        }

        binding.switchVolumeSwipeGesture.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_VOLUME_SWIPE_GESTURE, isChecked) }
            }
        }

        binding.sliderExpandedArtworkSize.addOnChangeListener { _, value, fromUser ->
            val dpVal = value.roundToInt()
                .coerceIn(PillPreferences.MIN_EXPANDED_ARTWORK_SIZE_DP, PillPreferences.MAX_EXPANDED_ARTWORK_SIZE_DP)
            binding.valueExpandedArtworkSize.text = "$dpVal dp"
            if (fromUser && !isBindingUi) {
                editPrefs { putInt(PillPreferences.KEY_EXPANDED_ARTWORK_SIZE, dpVal) }
            }
        }

        binding.btnIgnoredBluetooth.setOnClickListener {
            openIgnoredBluetoothWithPermission()
        }

        binding.rowIgnoredBluetooth.setOnClickListener {
            if (binding.btnIgnoredBluetooth.isEnabled) {
                openIgnoredBluetoothWithPermission()
            }
        }

        binding.sliderBtTimeout.addOnChangeListener { _, value, fromUser ->
            val rawSec = value.roundToInt()
            val sec = if (rawSec <= 0) 0 else rawSec.coerceIn(5, PillPreferences.MAX_BT_ACTIVITY_TIMEOUT_SEC)
            binding.valueBtTimeout.text = formatBtTimeout(sec)
            if (fromUser && !isBindingUi) {
                editPrefs { putInt(PillPreferences.KEY_BT_ACTIVITY_TIMEOUT_SEC, sec) }
            }
        }

        binding.switchAutoExpandEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_AUTO_EXPAND_ENABLED, isChecked) }
            }
        }

        binding.chipsAutoExpandStyle.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isBindingUi || checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
            val style = when (checkedIds.first()) {
                R.id.chip_auto_expand_none -> PillPreferences.AUTO_EXPAND_NONE
                R.id.chip_auto_expand_full -> PillPreferences.AUTO_EXPAND_FULL
                else -> PillPreferences.AUTO_EXPAND_INLINE
            }
            editPrefs { putString(PillPreferences.KEY_AUTO_EXPAND_STYLE, style) }
        }

        binding.sliderAutoExpandDuration.addOnChangeListener { _, value, fromUser ->
            val stepped = ((value * 2f).roundToInt() / 2f)
                .coerceIn(PillPreferences.MIN_AUTO_EXPAND_DURATION_SEC, PillPreferences.MAX_AUTO_EXPAND_DURATION_SEC)
            binding.valueAutoExpandDuration.text = String.format(Locale.US, "%.1fs", stepped)
            if (fromUser && !isBindingUi) {
                editPrefs { putFloat(PillPreferences.KEY_AUTO_EXPAND_DURATION_SEC, stepped) }
            }
        }

        binding.switchAutoExpandTrack.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_AUTO_EXPAND_TRACK_CHANGE, isChecked) }
            }
        }

        binding.switchAutoExpandBluetooth.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_AUTO_EXPAND_BLUETOOTH, isChecked) }
            }
        }

        binding.switchAutoExpandCharging.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_AUTO_EXPAND_CHARGING, isChecked) }
            }
        }

        binding.switchAutoExpandTimerNav.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_AUTO_EXPAND_TIMER_NAV, isChecked) }
            }
        }
    }

    private fun editPrefs(block: SharedPreferences.Editor.() -> Unit) {
        val prefs = remotePrefs ?: return
        prefs.edit().apply(block).apply()
    }

    private fun setControlsEnabled(enabled: Boolean) {
        binding.switchEnablePill.isEnabled = enabled
        binding.switchShowArt.isEnabled = enabled
        binding.switchShowMarquee.isEnabled = enabled
        binding.switchShowSyncedLyrics.isEnabled = enabled
        binding.switchAbsorbSystemChips.isEnabled = enabled
        binding.sliderMaxWidth.isEnabled = enabled
        binding.sliderCornerRadius.isEnabled = enabled
        binding.sliderStatusBarHeight.isEnabled = enabled
        binding.sliderStatusBarScale.isEnabled = enabled
        binding.toggleSwipeAction.isEnabled = enabled
        binding.btnSwipeSkip.isEnabled = enabled
        binding.btnSwipePlayPause.isEnabled = enabled
        binding.btnSwipeDisabled.isEnabled = enabled
        binding.switchDynamicColors.isEnabled = enabled
        binding.chipsBackdropStyle.isEnabled = enabled
        binding.chipBackdropKenBurns.isEnabled = enabled
        binding.chipBackdropAmbientPulse.isEnabled = enabled
        binding.chipBackdropVinylArt.isEnabled = enabled
        binding.chipBackdropSolidDark.isEnabled = enabled
        binding.chipsProgressStyle.isEnabled = enabled
        binding.chipProgressSquiggly.isEnabled = enabled
        binding.chipProgressDouble.isEnabled = enabled
        binding.chipProgressEqualizer.isEnabled = enabled
        binding.chipProgressClassic.isEnabled = enabled
        binding.sliderWaveSpeed.isEnabled = enabled
        binding.sliderGlassBlur.isEnabled = enabled
        binding.sliderM3Tint.isEnabled = enabled
        binding.switchGlassMediaCard.isEnabled = enabled
        binding.switchLockscreenPill.isEnabled = enabled
        binding.sliderLockscreenOffset.isEnabled = enabled
        binding.sliderLockscreenMaxWidth.isEnabled = enabled
        binding.sliderLockscreenHeight.isEnabled = enabled
        binding.switchCatTimers.isEnabled = enabled
        binding.switchCatNavigation.isEnabled = enabled
        binding.switchCatLiveUpdates.isEnabled = enabled
        binding.switchCatCalls.isEnabled = enabled
        binding.switchCatDownloadsRecordings.isEnabled = enabled
        binding.btnIgnoredApps.isEnabled = enabled
        binding.rowIgnoredApps.isEnabled = enabled
        binding.switchHapticFeedback.isEnabled = enabled
        binding.switchHwFlashlight.isEnabled = enabled
        binding.switchHwBluetooth.isEnabled = enabled
        binding.switchHwCharging.isEnabled = enabled
        binding.switchHwHotspot.isEnabled = enabled
        binding.switchDoubleTapPlayPause.isEnabled = enabled
        binding.switchVolumeSwipeGesture.isEnabled = enabled
        binding.sliderExpandedArtworkSize.isEnabled = enabled
        binding.btnIgnoredBluetooth.isEnabled = enabled
        binding.rowIgnoredBluetooth.isEnabled = enabled
        binding.sliderBtTimeout.isEnabled = enabled
        binding.switchAutoExpandEnabled.isEnabled = enabled
        binding.chipsAutoExpandStyle.isEnabled = enabled
        binding.chipAutoExpandNone.isEnabled = enabled
        binding.chipAutoExpandInline.isEnabled = enabled
        binding.chipAutoExpandFull.isEnabled = enabled
        binding.sliderAutoExpandDuration.isEnabled = enabled
        binding.switchAutoExpandTrack.isEnabled = enabled
        binding.switchAutoExpandBluetooth.isEnabled = enabled
        binding.switchAutoExpandCharging.isEnabled = enabled
        binding.switchAutoExpandTimerNav.isEnabled = enabled
    }

    private fun formatBtTimeout(sec: Int): String {
        return if (sec <= 0) "Never" else "${sec}s"
    }

    private fun updateIgnoredBluetoothSummary() {
        val count = ignoredBluetoothDevices.size
        binding.valueIgnoredBluetooth.text = when (count) {
            0 -> "No devices ignored"
            1 -> "1 device ignored"
            else -> "$count devices ignored"
        }
    }

    private fun openIgnoredBluetoothWithPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            return
        }
        showIgnoredBluetoothDialog()
    }

    private data class BluetoothDeviceItem(
        val name: String,
        val address: String,
        val isConnected: Boolean
    )

    @SuppressLint("MissingPermission")
    private fun showIgnoredBluetoothDialog() {
        val workingSelection = ignoredBluetoothDevices.mapTo(HashSet()) { it.uppercase(Locale.US) }
        val textPrimary = ContextCompat.getColor(this, R.color.smp_text_primary)
        val textSecondary = ContextCompat.getColor(this, R.color.smp_text_secondary)

        val deviceMap = LinkedHashMap<String, BluetoothDeviceItem>()
        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = btManager?.adapter

        val connectedAddrs = HashSet<String>()
        if (btManager != null) {
            for (profile in intArrayOf(BluetoothProfile.GATT, BluetoothProfile.GATT_SERVER)) {
                try {
                    btManager.getConnectedDevices(profile)?.forEach { dev ->
                        val addr = dev.address?.uppercase(Locale.US) ?: return@forEach
                        connectedAddrs.add(addr)
                        val name = resolveBtDisplayName(dev)
                        deviceMap[addr] = BluetoothDeviceItem(name, addr, isConnected = true)
                    }
                } catch (_: Throwable) {
                }
            }
        }

        if (adapter != null) {
            try {
                adapter.bondedDevices?.forEach { dev ->
                    val addr = dev.address?.uppercase(Locale.US) ?: return@forEach
                    val connected = addr in connectedAddrs || isBtDeviceConnectedReflect(dev)
                    if (connected) connectedAddrs.add(addr)
                    val name = resolveBtDisplayName(dev)
                    deviceMap[addr] = BluetoothDeviceItem(name, addr, isConnected = connected)
                }
            } catch (_: Throwable) {
            }
        }

        for (saved in workingSelection) {
            if (!deviceMap.containsKey(saved)) {
                deviceMap[saved] = BluetoothDeviceItem(saved, saved, isConnected = false)
            }
        }

        val items = deviceMap.values.sortedWith(
            compareByDescending<BluetoothDeviceItem> { it.address in workingSelection }
                .thenByDescending { it.isConnected }
                .thenBy { it.name.lowercase(Locale.US) }
        ).toMutableList()

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(4))
        }

        if (items.isEmpty()) {
            val emptyView = TextView(this).apply {
                text = "No paired or connected Bluetooth devices found."
                setTextColor(textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(dp(4), dp(16), dp(4), dp(16))
            }
            container.addView(emptyView)
        } else {
            val subtitleView = TextView(this).apply {
                text = "Ignored devices won't trigger pill pop-ins or stack cards (e.g., smartwatches)."
                setTextColor(textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(dp(2), 0, dp(2), dp(8))
            }
            container.addView(subtitleView)

            val listView = ListView(this).apply {
                dividerHeight = 0
            }
            val adapterList = object : BaseAdapter() {
                override fun getCount(): Int = items.size
                override fun getItem(position: Int): BluetoothDeviceItem = items[position]
                override fun getItemId(position: Int): Long = position.toLong()

                override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                    val row: LinearLayout
                    val titleView: TextView
                    val subView: TextView
                    val checkBox: MaterialCheckBox

                    if (convertView is LinearLayout && convertView.tag is Array<*>) {
                        row = convertView
                        val holders = convertView.tag as Array<*>
                        titleView = holders[0] as TextView
                        subView = holders[1] as TextView
                        checkBox = holders[2] as MaterialCheckBox
                    } else {
                        row = LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(4), dp(8), dp(4), dp(8))
                        }
                        val textCol = LinearLayout(this@MainActivity).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(4), 0, dp(8), 0)
                        }
                        titleView = TextView(this@MainActivity).apply {
                            setTextColor(textPrimary)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                            isSingleLine = true
                            ellipsize = TextUtils.TruncateAt.END
                        }
                        subView = TextView(this@MainActivity).apply {
                            setTextColor(textSecondary)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                            isSingleLine = true
                            ellipsize = TextUtils.TruncateAt.END
                        }
                        textCol.addView(titleView)
                        textCol.addView(subView)
                        row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                        checkBox = MaterialCheckBox(this@MainActivity).apply {
                            isClickable = false
                            isFocusable = false
                        }
                        row.addView(checkBox)
                        row.tag = arrayOf(titleView, subView, checkBox)
                    }

                    val item = getItem(position)
                    titleView.text = item.name
                    val status = if (item.isConnected) "Connected" else "Paired"
                    subView.text = if (item.name == item.address) {
                        "Saved MAC address"
                    } else {
                        "$status · ${item.address}"
                    }
                    checkBox.isChecked = item.address in workingSelection
                    return row
                }
            }
            listView.adapter = adapterList
            listView.setOnItemClickListener { _, _, position, _ ->
                val item = items.getOrNull(position) ?: return@setOnItemClickListener
                if (item.address in workingSelection) {
                    workingSelection.remove(item.address)
                } else {
                    workingSelection.add(item.address)
                }
                adapterList.notifyDataSetChanged()
            }

            // Also probe A2DP & Headset proxies to mark currently connected audio devices accurately
            if (adapter != null) {
                val profileListener = object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        val connected = try {
                            proxy.connectedDevices
                        } catch (_: Throwable) {
                            emptyList()
                        }
                        var updated = false
                        runOnUiThread {
                            for (dev in connected) {
                                val addr = dev.address?.uppercase(Locale.US) ?: continue
                                val idx = items.indexOfFirst { it.address == addr }
                                val name = resolveBtDisplayName(dev)
                                if (idx >= 0 && !items[idx].isConnected) {
                                    items[idx] = items[idx].copy(name = name, isConnected = true)
                                    updated = true
                                } else if (idx < 0) {
                                    items.add(0, BluetoothDeviceItem(name, addr, isConnected = true))
                                    updated = true
                                }
                            }
                            if (updated) {
                                adapterList.notifyDataSetChanged()
                            }
                        }
                        try {
                            adapter.closeProfileProxy(profile, proxy)
                        } catch (_: Throwable) {
                        }
                    }

                    override fun onServiceDisconnected(profile: Int) {}
                }
                try {
                    adapter.getProfileProxy(this, profileListener, BluetoothProfile.A2DP)
                    adapter.getProfileProxy(this, profileListener, BluetoothProfile.HEADSET)
                } catch (_: Throwable) {
                }
            }

            val maxListHeight = (resources.displayMetrics.heightPixels * 0.42f).roundToInt().coerceAtLeast(dp(180))
            container.addView(
                listView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    if (items.size <= 5) ViewGroup.LayoutParams.WRAP_CONTENT else maxListHeight
                )
            )
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("Ignored Bluetooth Devices")
            .setView(container)
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Clear All") { _, _ ->
                ignoredBluetoothDevices.clear()
                editPrefs { putStringSet(PillPreferences.KEY_IGNORED_BLUETOOTH_DEVICES, emptySet()) }
                updateIgnoredBluetoothSummary()
            }
            .setPositiveButton("Save") { _, _ ->
                ignoredBluetoothDevices = workingSelection.toMutableSet()
                editPrefs {
                    putStringSet(
                        PillPreferences.KEY_IGNORED_BLUETOOTH_DEVICES,
                        HashSet(ignoredBluetoothDevices)
                    )
                }
                updateIgnoredBluetoothSummary()
            }
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun resolveBtDisplayName(device: BluetoothDevice): String {
        return try {
            val alias = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                device.alias
            } else {
                null
            }
            alias?.takeIf { it.isNotBlank() }
                ?: device.name?.takeIf { it.isNotBlank() }
                ?: device.address
                ?: "Bluetooth Device"
        } catch (_: Throwable) {
            device.address ?: "Bluetooth Device"
        }
    }

    private fun isBtDeviceConnectedReflect(device: BluetoothDevice): Boolean {
        val method = Reflect.method("bluetooth.isConnected", BluetoothDevice::class.java, "isConnected")
        return Reflect.invokeForResult("bluetooth.isConnected", method, device) as? Boolean ?: false
    }

    private fun updateIgnoredAppsSummary() {
        val count = ignoredPackages.size
        binding.valueIgnoredApps.text = when (count) {
            0 -> "No apps ignored"
            1 -> "1 app ignored"
            else -> "$count apps ignored"
        }
    }

    private data class InstalledAppItem(
        val packageName: String,
        val label: String,
        val isSystem: Boolean,
        val icon: Drawable?
    )

    private fun showIgnoredAppsDialog() {
        val workingSelection = ignoredPackages.toMutableSet()
        val textPrimary = ContextCompat.getColor(this, R.color.smp_text_primary)
        val textSecondary = ContextCompat.getColor(this, R.color.smp_text_secondary)
        val surfaceVariant = ContextCompat.getColor(this, R.color.smp_surface_variant)
        val outlineColor = ContextCompat.getColor(this, R.color.smp_outline)

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }

        val searchInput = EditText(this).apply {
            hint = "Search apps or package names..."
            setHintTextColor(textSecondary)
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isSingleLine = true
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(surfaceVariant)
                setStroke(dp(1), outlineColor)
            }
        }
        container.addView(
            searchInput,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val systemRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(10), dp(2), dp(6))
        }
        val systemLabel = TextView(this).apply {
            text = "Show system apps"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        val systemSwitch = MaterialSwitch(this).apply {
            isChecked = false
        }
        systemRow.addView(systemLabel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        systemRow.addView(systemSwitch)
        container.addView(systemRow)

        val loadingBar = ProgressBar(this).apply {
            setPadding(0, dp(24), 0, dp(24))
        }
        container.addView(
            loadingBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        )

        val listView = ListView(this).apply {
            dividerHeight = 0
            visibility = View.GONE
        }
        val listHeightPx = (resources.displayMetrics.heightPixels * 0.46f).roundToInt().coerceAtLeast(dp(220))
        container.addView(
            listView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                listHeightPx
            )
        )

        var allApps: List<InstalledAppItem> = emptyList()
        var filteredApps: List<InstalledAppItem> = emptyList()

        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = filteredApps.size
            override fun getItem(position: Int): InstalledAppItem = filteredApps[position]
            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val row: LinearLayout
                val iconView: ImageView
                val titleView: TextView
                val pkgView: TextView
                val checkBox: MaterialCheckBox

                if (convertView is LinearLayout && convertView.tag is Array<*>) {
                    row = convertView
                    val holders = convertView.tag as Array<*>
                    iconView = holders[0] as ImageView
                    titleView = holders[1] as TextView
                    pkgView = holders[2] as TextView
                    checkBox = holders[3] as MaterialCheckBox
                } else {
                    row = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(4), dp(8), dp(4), dp(8))
                    }
                    iconView = ImageView(this@MainActivity).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    }
                    row.addView(iconView, LinearLayout.LayoutParams(dp(34), dp(34)))

                    val textCol = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), 0, dp(8), 0)
                    }
                    titleView = TextView(this@MainActivity).apply {
                        setTextColor(textPrimary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                        isSingleLine = true
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    pkgView = TextView(this@MainActivity).apply {
                        setTextColor(textSecondary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        isSingleLine = true
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    textCol.addView(titleView)
                    textCol.addView(pkgView)
                    row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                    checkBox = MaterialCheckBox(this@MainActivity).apply {
                        isClickable = false
                        isFocusable = false
                    }
                    row.addView(checkBox)
                    row.tag = arrayOf(iconView, titleView, pkgView, checkBox)
                }

                val item = getItem(position)
                iconView.setImageDrawable(item.icon)
                titleView.text = item.label
                pkgView.text = item.packageName
                checkBox.isChecked = item.packageName in workingSelection
                return row
            }
        }
        listView.adapter = adapter

        fun applyFilter() {
            val query = searchInput.text?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
            val showSystem = systemSwitch.isChecked
            filteredApps = allApps.filter { app ->
                val passesSystem = showSystem || !app.isSystem || app.packageName in workingSelection
                val passesQuery = query.isEmpty() ||
                    app.label.lowercase(Locale.US).contains(query) ||
                    app.packageName.lowercase(Locale.US).contains(query)
                passesSystem && passesQuery
            }
            adapter.notifyDataSetChanged()
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            val item = filteredApps.getOrNull(position) ?: return@setOnItemClickListener
            if (item.packageName in workingSelection) {
                workingSelection.remove(item.packageName)
            } else {
                workingSelection.add(item.packageName)
            }
            adapter.notifyDataSetChanged()
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                applyFilter()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        systemSwitch.setOnCheckedChangeListener { _, _ ->
            applyFilter()
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Ignored Apps")
            .setView(container)
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Clear All") { _, _ ->
                ignoredPackages.clear()
                editPrefs { putStringSet(PillPreferences.KEY_IGNORED_PACKAGES, emptySet()) }
                updateIgnoredAppsSummary()
            }
            .setPositiveButton("Save") { _, _ ->
                ignoredPackages = workingSelection.toMutableSet()
                editPrefs { putStringSet(PillPreferences.KEY_IGNORED_PACKAGES, HashSet(ignoredPackages)) }
                updateIgnoredAppsSummary()
            }
            .create()

        dialog.show()

        ioExecutor.execute {
            val pm = packageManager
            val loaded = try {
                pm.getInstalledApplications(PackageManager.GET_META_DATA)
                    .asSequence()
                    .filter { it.packageName != packageName }
                    .map { appInfo ->
                        val isSys = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                            (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                        val label = try {
                            pm.getApplicationLabel(appInfo)?.toString()?.trim()
                                ?.takeIf { it.isNotEmpty() } ?: appInfo.packageName
                        } catch (_: Throwable) {
                            appInfo.packageName
                        }
                        val icon = try {
                            pm.getApplicationIcon(appInfo)
                        } catch (_: Throwable) {
                            null
                        }
                        InstalledAppItem(
                            packageName = appInfo.packageName,
                            label = label,
                            isSystem = isSys,
                            icon = icon
                        )
                    }
                    .sortedWith(
                        compareByDescending<InstalledAppItem> { it.packageName in workingSelection }
                            .thenBy { it.label.lowercase(Locale.US) }
                            .thenBy { it.packageName }
                    )
                    .toList()
            } catch (_: Throwable) {
                emptyList()
            }

            runOnUiThread {
                if (!dialog.isShowing) return@runOnUiThread
                allApps = loaded
                loadingBar.visibility = View.GONE
                listView.visibility = View.VISIBLE
                applyFilter()
            }
        }
    }

    private fun restartSystemUi() {
        binding.btnRestartSystemui.isEnabled = false
        ioExecutor.execute {
            val exitCode = try {
                val proc = ProcessBuilder("su", "-c", "killall com.android.systemui")
                    .redirectErrorStream(true)
                    .start()
                proc.waitFor()
            } catch (_: Throwable) {
                -1
            }
            runOnUiThread {
                binding.btnRestartSystemui.isEnabled = true
                val msg = if (exitCode == 0) {
                    "SystemUI restarted"
                } else {
                    "Failed to restart SystemUI (root required)"
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                binding.root.postDelayed({ updateStatusCard(mService) }, 1200L)
            }
        }
    }
}
