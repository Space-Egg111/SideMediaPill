package com.sidemediapill

import android.Manifest
import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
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
        animateContentEntrance()
    }

    /** Staggered fade/slide-in of the settings sections on launch. */
    private fun animateContentEntrance() {
        val container = binding.mainContentContainer
        val count = minOf(container.childCount, 12)
        for (i in 0 until count) {
            val child = container.getChildAt(i)
            child.alpha = 0f
            child.translationY = dp(10).toFloat()
            child.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(28L * i)
                .setDuration(340L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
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
            PillPreferences.BACKDROP_AURORA_DRIFT -> R.id.chip_backdrop_aurora_drift
                else -> R.id.chip_backdrop_ken_burns
            }
            binding.chipsBackdropStyle.check(backdropChipId)

            val progressChipId = when (snap.progressBarStyle) {
                PillPreferences.PROGRESS_DOUBLE_WAVE -> R.id.chip_progress_double
                PillPreferences.PROGRESS_EQUALIZER_BARS -> R.id.chip_progress_equalizer
                PillPreferences.PROGRESS_CLASSIC_PILL -> R.id.chip_progress_classic
                PillPreferences.PROGRESS_COMET_TRAIL -> R.id.chip_progress_comet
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

            val modeChipId = if (snap.statusBarMode == PillPreferences.STATUS_BAR_MODE_FULL_BAR) {
                R.id.chip_mode_full_bar
            } else {
                R.id.chip_mode_compact_pill
            }
            binding.chipsStatusBarMode.check(modeChipId)
            binding.switchFullBarRestoreIdle.isChecked = snap.fullBarRestoreWhenIdle
            binding.switchFullBarLyrics.isChecked = snap.fullBarShowLyrics
            binding.switchFullBarProgress.isChecked = snap.fullBarShowProgress
            binding.switchFullBarSystemInfo.isChecked = snap.fullBarShowSystemInfo
            binding.switchFullBarStackDots.isChecked = snap.fullBarShowStackDots
            updateFullBarOptionsVisualState(
                fullBarSelected = snap.statusBarMode == PillPreferences.STATUS_BAR_MODE_FULL_BAR,
                controlsEnabled = mService != null
            )
        } finally {
            isBindingUi = false
        }
    }

    private fun setupUiListeners() {
        binding.btnRequestScope.setOnClickListener {
            HapticHelper.contextClick(binding.btnRequestScope)
            mService?.requestScope(listOf(ModuleMain.SYSTEM_UI_PACKAGE), scopeCallback)
        }

        binding.btnRestartSystemui.setOnClickListener {
            HapticHelper.contextClick(binding.btnRestartSystemui)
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
            HapticHelper.toggle(binding.toggleSwipeAction, isChecked)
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
            HapticHelper.contextClick(binding.chipsBackdropStyle)
            val style = when (checkedIds.first()) {
                R.id.chip_backdrop_ambient_pulse -> PillPreferences.BACKDROP_AMBIENT_PULSE
                R.id.chip_backdrop_vinyl_art -> PillPreferences.BACKDROP_VINYL_ART
                R.id.chip_backdrop_solid_dark -> PillPreferences.BACKDROP_SOLID_DARK
                R.id.chip_backdrop_aurora_drift -> PillPreferences.BACKDROP_AURORA_DRIFT
                else -> PillPreferences.BACKDROP_KEN_BURNS
            }
            editPrefs { putString(PillPreferences.KEY_CARD_BACKDROP_STYLE, style) }
        }

        binding.chipsProgressStyle.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isBindingUi || checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
            HapticHelper.contextClick(binding.chipsProgressStyle)
            val style = when (checkedIds.first()) {
                R.id.chip_progress_double -> PillPreferences.PROGRESS_DOUBLE_WAVE
                R.id.chip_progress_equalizer -> PillPreferences.PROGRESS_EQUALIZER_BARS
                R.id.chip_progress_classic -> PillPreferences.PROGRESS_CLASSIC_PILL
                R.id.chip_progress_comet -> PillPreferences.PROGRESS_COMET_TRAIL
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

        binding.chipsStatusBarMode.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isBindingUi || checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
            val isFullBar = checkedIds.first() == R.id.chip_mode_full_bar
            val mode = if (isFullBar) {
                PillPreferences.STATUS_BAR_MODE_FULL_BAR
            } else {
                PillPreferences.STATUS_BAR_MODE_COMPACT_PILL
            }
            updateFullBarOptionsVisualState(isFullBar, mService != null)
            editPrefs { putString(PillPreferences.KEY_STATUS_BAR_MODE, mode) }
        }

        binding.switchFullBarRestoreIdle.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_FULL_BAR_RESTORE_WHEN_IDLE, isChecked) }
            }
        }

        binding.switchFullBarLyrics.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_FULL_BAR_SHOW_LYRICS, isChecked) }
            }
        }

        binding.switchFullBarProgress.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_FULL_BAR_SHOW_PROGRESS, isChecked) }
            }
        }

        binding.switchFullBarSystemInfo.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_FULL_BAR_SHOW_SYSTEM_INFO, isChecked) }
            }
        }

        binding.switchFullBarStackDots.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(PillPreferences.KEY_FULL_BAR_SHOW_STACK_DOTS, isChecked) }
            }
        }
    }

    private fun updateFullBarOptionsVisualState(fullBarSelected: Boolean, controlsEnabled: Boolean) {
        val active = fullBarSelected && controlsEnabled
        binding.fullBarOptionsContainer.alpha = if (fullBarSelected) 1f else 0.45f
        binding.switchFullBarRestoreIdle.isEnabled = active
        binding.switchFullBarLyrics.isEnabled = active
        binding.switchFullBarProgress.isEnabled = active
        binding.switchFullBarSystemInfo.isEnabled = active
        binding.switchFullBarStackDots.isEnabled = active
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
        binding.chipBackdropAuroraDrift.isEnabled = enabled
        binding.chipsProgressStyle.isEnabled = enabled
        binding.chipProgressSquiggly.isEnabled = enabled
        binding.chipProgressDouble.isEnabled = enabled
        binding.chipProgressEqualizer.isEnabled = enabled
        binding.chipProgressClassic.isEnabled = enabled
        binding.chipProgressComet.isEnabled = enabled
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
        binding.chipsStatusBarMode.isEnabled = enabled
        binding.chipModeCompactPill.isEnabled = enabled
        binding.chipModeFullBar.isEnabled = enabled
        val isFullBar = binding.chipsStatusBarMode.checkedChipId == R.id.chip_mode_full_bar
        updateFullBarOptionsVisualState(isFullBar, enabled)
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

    private fun showIgnoredBluetoothDialog() {
        IgnoredPickers.showBluetoothDialog(
            activity = this,
            currentSelection = ignoredBluetoothDevices,
            onSave = { selected ->
                ignoredBluetoothDevices = selected.toMutableSet()
                editPrefs {
                    putStringSet(
                        PillPreferences.KEY_IGNORED_BLUETOOTH_DEVICES,
                        HashSet(ignoredBluetoothDevices)
                    )
                }
                updateIgnoredBluetoothSummary()
            },
            onClearAll = {
                ignoredBluetoothDevices.clear()
                editPrefs { putStringSet(PillPreferences.KEY_IGNORED_BLUETOOTH_DEVICES, emptySet()) }
                updateIgnoredBluetoothSummary()
            }
        )
    }

    private fun updateIgnoredAppsSummary() {
        val count = ignoredPackages.size
        binding.valueIgnoredApps.text = when (count) {
            0 -> "No apps ignored"
            1 -> "1 app ignored"
            else -> "$count apps ignored"
        }
    }

    private fun showIgnoredAppsDialog() {
        IgnoredPickers.showAppsDialog(
            activity = this,
            ioExecutor = ioExecutor,
            currentSelection = ignoredPackages,
            onSave = { selected ->
                ignoredPackages = selected.toMutableSet()
                editPrefs { putStringSet(PillPreferences.KEY_IGNORED_PACKAGES, HashSet(ignoredPackages)) }
                updateIgnoredAppsSummary()
            },
            onClearAll = {
                ignoredPackages.clear()
                editPrefs { putStringSet(PillPreferences.KEY_IGNORED_PACKAGES, emptySet()) }
                updateIgnoredAppsSummary()
            }
        )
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
