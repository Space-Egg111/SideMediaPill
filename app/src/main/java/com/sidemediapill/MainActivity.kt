package com.sidemediapill

import android.Manifest
import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.util.TypedValue
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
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
    private var isServiceReady = false
    private var activeTabId = R.id.nav_general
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
        activeTabId = savedInstanceState?.getInt(KEY_ACTIVE_TAB, R.id.nav_general) ?: R.id.nav_general
        applySystemBarInsets()
        setupNavigation()
        setupUiListeners()
        setControlsEnabled(false)
        showTab(activeTabId, animate = false)
        if (binding.bottomNav.selectedItemId != activeTabId) {
            binding.bottomNav.selectedItemId = activeTabId
        }
        animateInitialCards()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_ACTIVE_TAB, activeTabId)
    }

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
            if (service != null) {
                remotePrefs = service.getRemotePreferences(PillPreferences.PREFS_NAME)
                bindPreferences(remotePrefs)
                setControlsEnabled(true)
            } else {
                remotePrefs = null
                setControlsEnabled(false)
            }
            updateStatusCard(service)
        }
    }

    private fun applySystemBarInsets() {
        val headerStart = dp(20)
        val headerTop = dp(14)
        val headerEnd = dp(16)
        val headerBottom = dp(10)

        ViewCompat.setOnApplyWindowInsetsListener(binding.headerBar) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(
                headerStart + insets.left,
                headerTop + insets.top,
                headerEnd + insets.right,
                headerBottom
            )
            windowInsets
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.pagesContainer) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(insets.left, 0, insets.right, 0)
            windowInsets
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.bottomNav) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(insets.left, 0, insets.right, insets.bottom)
            windowInsets
        }

        ViewCompat.requestApplyInsets(binding.rootContainer)
    }

    private fun setupNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            if (item.itemId != activeTabId) {
                HapticHelper.contextClick(binding.bottomNav)
                showTab(item.itemId, animate = true)
            }
            true
        }

        binding.headerStatusPill.setOnClickListener {
            HapticHelper.contextClick(binding.headerStatusPill)
            if (activeTabId != R.id.nav_general) {
                binding.bottomNav.selectedItemId = R.id.nav_general
            }
        }
    }

    private fun showTab(tabId: Int, animate: Boolean) {
        activeTabId = tabId
        val pages = listOf(
            R.id.nav_general to binding.pageGeneral.root,
            R.id.nav_appearance to binding.pageAppearance.root,
            R.id.nav_behavior to binding.pageBehavior.root,
            R.id.nav_activities to binding.pageActivities.root
        )

        binding.headerSubtitle.setText(
            when (tabId) {
                R.id.nav_appearance -> R.string.subtitle_appearance
                R.id.nav_behavior -> R.string.subtitle_behavior
                R.id.nav_activities -> R.string.subtitle_activities
                else -> R.string.subtitle_general
            }
        )

        for ((id, view) in pages) {
            view.animate().cancel()
            if (id == tabId) {
                view.visibility = View.VISIBLE
                if (animate) {
                    view.alpha = 0f
                    view.translationY = dp(8).toFloat()
                    view.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setDuration(190L)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                } else {
                    view.alpha = 1f
                    view.translationY = 0f
                }
            } else {
                view.visibility = View.GONE
                view.alpha = 1f
                view.translationY = 0f
            }
        }
    }

    private fun animateInitialCards() {
        val container = when (activeTabId) {
            R.id.nav_appearance -> binding.pageAppearance.containerAppearance
            R.id.nav_behavior -> binding.pageBehavior.containerBehavior
            R.id.nav_activities -> binding.pageActivities.containerActivities
            else -> binding.pageGeneral.containerGeneral
        }
        val count = minOf(container.childCount, 8)
        for (i in 0 until count) {
            val child = container.getChildAt(i)
            child.alpha = 0f
            child.translationY = dp(10).toFloat()
            child.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(32L * i)
                .setDuration(280L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    private fun updateStatusCard(service: XposedService?) {
        val general = binding.pageGeneral
        if (service == null) {
            general.statusTitle.text = "LSPosed Inactive"
            general.statusSubtitle.text =
                "Enable SideMediaPill in LSPosed Manager for com.android.systemui"
            general.btnRequestScope.visibility = View.GONE
            applyStatusAppearance(
                dotColorRes = R.color.smp_inactive_amber,
                pillBgRes = R.color.smp_inactive_amber_bg,
                pillText = getString(R.string.status_inactive_short)
            )
            return
        }

        val scope = service.scope
        val hasSystemUiScope = scope.contains(ModuleMain.SYSTEM_UI_PACKAGE)
        val hookedSystemUi = if (service.apiVersion >= 102) {
            service.runningTargets.any { it.processName == ModuleMain.SYSTEM_UI_PACKAGE }
        } else {
            hasSystemUiScope
        }

        when {
            hasSystemUiScope && hookedSystemUi -> {
                val isPaused = !general.switchEnablePill.isChecked
                general.statusTitle.text = "Active in SystemUI"
                general.statusSubtitle.text =
                    "${service.frameworkName} ${service.frameworkVersion} · Scope: com.android.systemui"
                general.btnRequestScope.visibility = View.GONE
                if (isPaused) {
                    applyStatusAppearance(
                        dotColorRes = R.color.smp_inactive_amber,
                        pillBgRes = R.color.smp_inactive_amber_bg,
                        pillText = "Paused"
                    )
                } else {
                    applyStatusAppearance(
                        dotColorRes = R.color.smp_active_green,
                        pillBgRes = R.color.smp_active_green_bg,
                        pillText = getString(R.string.status_active_short)
                    )
                }
            }

            hasSystemUiScope -> {
                general.statusTitle.text = "Scoped — Restart SystemUI"
                general.statusSubtitle.text =
                    "${service.frameworkName} ${service.frameworkVersion} · SystemUI not yet hooked"
                general.btnRequestScope.visibility = View.GONE
                applyStatusAppearance(
                    dotColorRes = R.color.smp_inactive_amber,
                    pillBgRes = R.color.smp_inactive_amber_bg,
                    pillText = getString(R.string.status_scoped_short)
                )
            }

            else -> {
                general.statusTitle.text = "SystemUI Scope Missing"
                general.statusSubtitle.text = "Grant com.android.systemui scope to activate module"
                general.btnRequestScope.visibility = View.VISIBLE
                applyStatusAppearance(
                    dotColorRes = R.color.smp_inactive_amber,
                    pillBgRes = R.color.smp_inactive_amber_bg,
                    pillText = "No Scope"
                )
            }
        }
    }

    private fun applyStatusAppearance(dotColorRes: Int, pillBgRes: Int, pillText: String) {
        val dotColor = ContextCompat.getColor(this, dotColorRes)
        val pillBgColor = ContextCompat.getColor(this, pillBgRes)

        binding.pageGeneral.statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }
        binding.headerStatusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(dotColor)
        }
        binding.headerStatusPill.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(999).toFloat()
            setColor(pillBgColor)
            setStroke(dp(1), ColorUtils.setAlphaComponent(dotColor, 72))
        }
        binding.headerStatusText.text = pillText
        binding.headerStatusText.setTextColor(dotColor)
    }

    private fun bindPreferences(prefs: SharedPreferences?) {
        val snap = if (prefs != null) PillPreferences.readSnapshot(prefs) else PillPreferences.Snapshot()
        val general = binding.pageGeneral
        val appearance = binding.pageAppearance
        val behavior = binding.pageBehavior
        val activities = binding.pageActivities

        isBindingUi = true
        try {
            // General
            general.switchEnablePill.isChecked = snap.enabled
            val isFullBar = snap.statusBarMode == PillPreferences.STATUS_BAR_MODE_FULL_BAR
            general.chipsStatusBarMode.check(
                if (isFullBar) R.id.chip_mode_full_bar else R.id.chip_mode_compact_pill
            )
            general.switchAbsorbSystemChips.isChecked = snap.absorbSystemChips
            setIntSlider(general.sliderMaxWidth, general.valueMaxWidth, snap.maxWidthDp) { "$it dp" }
            setIntSlider(general.sliderCornerRadius, general.valueCornerRadius, snap.cornerRadiusDp) { "$it dp" }
            setIntSlider(general.sliderStatusBarHeight, general.valueStatusBarHeight, snap.statusBarPillHeightDp) { "$it dp" }
            setIntSlider(general.sliderStatusBarScale, general.valueStatusBarScale, snap.statusBarPillScalePct) { "$it%" }

            general.switchFullBarRestoreIdle.isChecked = snap.fullBarRestoreWhenIdle
            general.switchFullBarLyrics.isChecked = snap.fullBarShowLyrics
            general.switchFullBarProgress.isChecked = snap.fullBarShowProgress
            general.switchFullBarSystemInfo.isChecked = snap.fullBarShowSystemInfo
            general.switchFullBarStackDots.isChecked = snap.fullBarShowStackDots

            general.switchShowArt.isChecked = snap.showAlbumArt
            general.switchShowMarquee.isChecked = snap.showMarqueeTitle
            general.switchShowSyncedLyrics.isChecked = snap.showSyncedLyrics

            general.switchLockscreenPill.isChecked = snap.lockscreenPillEnabled
            setIntSlider(general.sliderLockscreenOffset, general.valueLockscreenOffset, snap.lockscreenBottomOffsetDp) { "$it dp" }
            setIntSlider(general.sliderLockscreenMaxWidth, general.valueLockscreenMaxWidth, snap.lockscreenPillMaxWidthDp) { "$it dp" }
            setIntSlider(general.sliderLockscreenHeight, general.valueLockscreenHeight, snap.lockscreenPillHeightDp) { "$it dp" }

            // Appearance
            appearance.switchDynamicColors.isChecked = snap.dynamicColors
            appearance.chipsBackdropStyle.check(
                when (snap.cardBackdropStyle) {
                    PillPreferences.BACKDROP_AMBIENT_PULSE -> R.id.chip_backdrop_ambient_pulse
                    PillPreferences.BACKDROP_VINYL_ART -> R.id.chip_backdrop_vinyl_art
                    PillPreferences.BACKDROP_SOLID_DARK -> R.id.chip_backdrop_solid_dark
                    PillPreferences.BACKDROP_AURORA_DRIFT -> R.id.chip_backdrop_aurora_drift
                    else -> R.id.chip_backdrop_ken_burns
                }
            )
            setIntSlider(appearance.sliderExpandedArtworkSize, appearance.valueExpandedArtworkSize, snap.expandedArtworkSizeDp) { "$it dp" }

            appearance.chipsProgressStyle.check(
                when (snap.progressBarStyle) {
                    PillPreferences.PROGRESS_DOUBLE_WAVE -> R.id.chip_progress_double
                    PillPreferences.PROGRESS_EQUALIZER_BARS -> R.id.chip_progress_equalizer
                    PillPreferences.PROGRESS_CLASSIC_PILL -> R.id.chip_progress_classic
                    PillPreferences.PROGRESS_COMET_TRAIL -> R.id.chip_progress_comet
                    else -> R.id.chip_progress_squiggly
                }
            )
            val steppedSpeed = ((snap.waveSpeed * 10f).roundToInt() / 10f)
                .coerceIn(PillPreferences.MIN_WAVE_SPEED, PillPreferences.MAX_WAVE_SPEED)
            appearance.sliderWaveSpeed.value = steppedSpeed
            appearance.valueWaveSpeed.text = String.format(Locale.US, "%.1fx", steppedSpeed)

            setIntSlider(appearance.sliderGlassBlur, appearance.valueGlassBlur, snap.glassBlurRadiusPx) { "$it px" }
            setIntSlider(appearance.sliderM3Tint, appearance.valueM3Tint, snap.m3TintStrength) { "$it%" }
            appearance.switchGlassMediaCard.isChecked = snap.glassMediaCard

            // Behavior
            behavior.toggleSwipeAction.check(
                when (snap.swipeAction) {
                    PillPreferences.SWIPE_PLAY_PAUSE -> R.id.btn_swipe_play_pause
                    PillPreferences.SWIPE_DISABLED -> R.id.btn_swipe_disabled
                    else -> R.id.btn_swipe_skip
                }
            )
            behavior.switchDoubleTapPlayPause.isChecked = snap.doubleTapPlayPause
            behavior.switchVolumeSwipeGesture.isChecked = snap.volumeSwipeGesture
            behavior.switchHapticFeedback.isChecked = snap.hapticFeedback

            behavior.switchAutoExpandEnabled.isChecked = snap.autoExpandEnabled
            behavior.chipsAutoExpandStyle.check(
                when (snap.autoExpandStyle) {
                    PillPreferences.AUTO_EXPAND_NONE -> R.id.chip_auto_expand_none
                    PillPreferences.AUTO_EXPAND_FULL -> R.id.chip_auto_expand_full
                    else -> R.id.chip_auto_expand_inline
                }
            )
            val steppedDuration = ((snap.autoExpandDurationSec * 2f).roundToInt() / 2f)
                .coerceIn(
                    PillPreferences.MIN_AUTO_EXPAND_DURATION_SEC,
                    PillPreferences.MAX_AUTO_EXPAND_DURATION_SEC
                )
            behavior.sliderAutoExpandDuration.value = steppedDuration
            behavior.valueAutoExpandDuration.text = String.format(Locale.US, "%.1fs", steppedDuration)
            behavior.switchAutoExpandTrack.isChecked = snap.autoExpandTrackChange
            behavior.switchAutoExpandBluetooth.isChecked = snap.autoExpandBluetooth
            behavior.switchAutoExpandCharging.isChecked = snap.autoExpandCharging
            behavior.switchAutoExpandTimerNav.isChecked = snap.autoExpandTimerNav

            // Activities
            activities.switchCatTimers.isChecked = snap.categoryTimers
            activities.switchCatNavigation.isChecked = snap.categoryNavigation
            activities.switchCatLiveUpdates.isChecked = snap.categoryLiveUpdates
            activities.switchCatCalls.isChecked = snap.categoryCalls
            activities.switchCatDownloadsRecordings.isChecked = snap.categoryDownloadsRecordings
            ignoredPackages = snap.ignoredPackages.toMutableSet()
            updateIgnoredAppsSummary()

            activities.switchHwFlashlight.isChecked = snap.hwFlashlightEnabled
            activities.switchHwBluetooth.isChecked = snap.hwBluetoothEnabled
            ignoredBluetoothDevices = snap.ignoredBluetoothDevices.toMutableSet()
            updateIgnoredBluetoothSummary()
            activities.sliderBtTimeout.value = snap.btActivityTimeoutSec.toFloat()
            activities.valueBtTimeout.text = formatBtTimeout(snap.btActivityTimeoutSec)
            activities.switchHwCharging.isChecked = snap.hwChargingEnabled
            activities.switchHwHotspot.isChecked = snap.hwHotspotEnabled
        } finally {
            isBindingUi = false
        }

        updateDependentStates(animateModeSwap = false)
    }

    private fun setupUiListeners() {
        val general = binding.pageGeneral
        val appearance = binding.pageAppearance
        val behavior = binding.pageBehavior
        val activities = binding.pageActivities

        // General — Status actions
        general.btnRequestScope.setOnClickListener {
            HapticHelper.contextClick(general.btnRequestScope)
            mService?.requestScope(listOf(ModuleMain.SYSTEM_UI_PACKAGE), scopeCallback)
        }
        general.btnRestartSystemui.setOnClickListener {
            HapticHelper.contextClick(general.btnRestartSystemui)
            restartSystemUi()
        }

        // General — Master toggle & mode
        bindSwitch(general.switchEnablePill, PillPreferences.KEY_ENABLED) {
            updateStatusCard(mService)
        }
        bindChipGroup(general.chipsStatusBarMode) { id ->
            val mode = if (id == R.id.chip_mode_full_bar) {
                PillPreferences.STATUS_BAR_MODE_FULL_BAR
            } else {
                PillPreferences.STATUS_BAR_MODE_COMPACT_PILL
            }
            updateDependentStates(animateModeSwap = true)
            editPrefs { putString(PillPreferences.KEY_STATUS_BAR_MODE, mode) }
        }

        // General — Compact pill options
        bindSwitch(general.switchAbsorbSystemChips, PillPreferences.KEY_ABSORB_SYSTEM_CHIPS)
        bindIntSlider(
            general.sliderMaxWidth,
            general.valueMaxWidth,
            PillPreferences.KEY_MAX_WIDTH_DP,
            PillPreferences.MIN_WIDTH_DP,
            PillPreferences.MAX_WIDTH_DP
        ) { "$it dp" }
        bindIntSlider(
            general.sliderCornerRadius,
            general.valueCornerRadius,
            PillPreferences.KEY_CORNER_RADIUS_DP,
            PillPreferences.MIN_CORNER_RADIUS_DP,
            PillPreferences.MAX_CORNER_RADIUS_DP
        ) { "$it dp" }
        bindIntSlider(
            general.sliderStatusBarHeight,
            general.valueStatusBarHeight,
            PillPreferences.KEY_STATUS_BAR_PILL_HEIGHT_DP,
            PillPreferences.MIN_STATUS_BAR_PILL_HEIGHT_DP,
            PillPreferences.MAX_STATUS_BAR_PILL_HEIGHT_DP
        ) { "$it dp" }
        bindIntSlider(
            general.sliderStatusBarScale,
            general.valueStatusBarScale,
            PillPreferences.KEY_STATUS_BAR_PILL_SCALE_PCT,
            PillPreferences.MIN_STATUS_BAR_PILL_SCALE_PCT,
            PillPreferences.MAX_STATUS_BAR_PILL_SCALE_PCT
        ) { "$it%" }

        // General — Full top-bar options
        bindSwitch(general.switchFullBarRestoreIdle, PillPreferences.KEY_FULL_BAR_RESTORE_WHEN_IDLE)
        bindSwitch(general.switchFullBarLyrics, PillPreferences.KEY_FULL_BAR_SHOW_LYRICS)
        bindSwitch(general.switchFullBarProgress, PillPreferences.KEY_FULL_BAR_SHOW_PROGRESS)
        bindSwitch(general.switchFullBarSystemInfo, PillPreferences.KEY_FULL_BAR_SHOW_SYSTEM_INFO)
        bindSwitch(general.switchFullBarStackDots, PillPreferences.KEY_FULL_BAR_SHOW_STACK_DOTS)

        // General — Shared content
        bindSwitch(general.switchShowArt, PillPreferences.KEY_SHOW_ALBUM_ART)
        bindSwitch(general.switchShowMarquee, PillPreferences.KEY_SHOW_MARQUEE)
        bindSwitch(general.switchShowSyncedLyrics, PillPreferences.KEY_SHOW_SYNCED_LYRICS) {
            updateDependentStates(animateModeSwap = false)
        }

        // General — Lockscreen
        bindSwitch(general.switchLockscreenPill, PillPreferences.KEY_LOCKSCREEN_PILL_ENABLED) {
            updateDependentStates(animateModeSwap = false)
        }
        bindIntSlider(
            general.sliderLockscreenOffset,
            general.valueLockscreenOffset,
            PillPreferences.KEY_LOCKSCREEN_BOTTOM_OFFSET_DP,
            PillPreferences.MIN_LOCKSCREEN_OFFSET_DP,
            PillPreferences.MAX_LOCKSCREEN_OFFSET_DP
        ) { "$it dp" }
        bindIntSlider(
            general.sliderLockscreenMaxWidth,
            general.valueLockscreenMaxWidth,
            PillPreferences.KEY_LOCKSCREEN_PILL_MAX_WIDTH_DP,
            PillPreferences.MIN_LOCKSCREEN_WIDTH_DP,
            PillPreferences.MAX_LOCKSCREEN_WIDTH_DP
        ) { "$it dp" }
        bindIntSlider(
            general.sliderLockscreenHeight,
            general.valueLockscreenHeight,
            PillPreferences.KEY_LOCKSCREEN_PILL_HEIGHT_DP,
            PillPreferences.MIN_LOCKSCREEN_PILL_HEIGHT_DP,
            PillPreferences.MAX_LOCKSCREEN_PILL_HEIGHT_DP
        ) { "$it dp" }

        // Appearance
        bindSwitch(appearance.switchDynamicColors, PillPreferences.KEY_DYNAMIC_COLORS)
        bindChipGroup(appearance.chipsBackdropStyle) { id ->
            val style = when (id) {
                R.id.chip_backdrop_ambient_pulse -> PillPreferences.BACKDROP_AMBIENT_PULSE
                R.id.chip_backdrop_vinyl_art -> PillPreferences.BACKDROP_VINYL_ART
                R.id.chip_backdrop_solid_dark -> PillPreferences.BACKDROP_SOLID_DARK
                R.id.chip_backdrop_aurora_drift -> PillPreferences.BACKDROP_AURORA_DRIFT
                else -> PillPreferences.BACKDROP_KEN_BURNS
            }
            editPrefs { putString(PillPreferences.KEY_CARD_BACKDROP_STYLE, style) }
        }
        bindIntSlider(
            appearance.sliderExpandedArtworkSize,
            appearance.valueExpandedArtworkSize,
            PillPreferences.KEY_EXPANDED_ARTWORK_SIZE,
            PillPreferences.MIN_EXPANDED_ARTWORK_SIZE_DP,
            PillPreferences.MAX_EXPANDED_ARTWORK_SIZE_DP
        ) { "$it dp" }
        bindChipGroup(appearance.chipsProgressStyle) { id ->
            val style = when (id) {
                R.id.chip_progress_double -> PillPreferences.PROGRESS_DOUBLE_WAVE
                R.id.chip_progress_equalizer -> PillPreferences.PROGRESS_EQUALIZER_BARS
                R.id.chip_progress_classic -> PillPreferences.PROGRESS_CLASSIC_PILL
                R.id.chip_progress_comet -> PillPreferences.PROGRESS_COMET_TRAIL
                else -> PillPreferences.PROGRESS_SQUIGGLY_WAVE
            }
            editPrefs { putString(PillPreferences.KEY_PROGRESS_BAR_STYLE, style) }
        }
        appearance.sliderWaveSpeed.addOnChangeListener { _, value, fromUser ->
            val rounded = ((value * 10f).roundToInt() / 10f)
                .coerceIn(PillPreferences.MIN_WAVE_SPEED, PillPreferences.MAX_WAVE_SPEED)
            appearance.valueWaveSpeed.text = String.format(Locale.US, "%.1fx", rounded)
            if (fromUser && !isBindingUi) {
                editPrefs { putFloat(PillPreferences.KEY_WAVE_SPEED, rounded) }
            }
        }
        bindIntSlider(
            appearance.sliderGlassBlur,
            appearance.valueGlassBlur,
            PillPreferences.KEY_GLASS_BLUR_RADIUS_PX,
            PillPreferences.MIN_BLUR_RADIUS_PX,
            PillPreferences.MAX_BLUR_RADIUS_PX
        ) { "$it px" }
        bindIntSlider(
            appearance.sliderM3Tint,
            appearance.valueM3Tint,
            PillPreferences.KEY_M3_TINT_STRENGTH,
            PillPreferences.MIN_M3_TINT_STRENGTH,
            PillPreferences.MAX_M3_TINT_STRENGTH
        ) { "$it%" }
        bindSwitch(appearance.switchGlassMediaCard, PillPreferences.KEY_GLASS_MEDIA_CARD)

        // Behavior
        behavior.toggleSwipeAction.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || isBindingUi) return@addOnButtonCheckedListener
            HapticHelper.toggle(behavior.toggleSwipeAction, true)
            val action = when (checkedId) {
                R.id.btn_swipe_play_pause -> PillPreferences.SWIPE_PLAY_PAUSE
                R.id.btn_swipe_disabled -> PillPreferences.SWIPE_DISABLED
                else -> PillPreferences.SWIPE_SKIP_TRACK
            }
            editPrefs { putString(PillPreferences.KEY_SWIPE_ACTION, action) }
        }
        bindSwitch(behavior.switchDoubleTapPlayPause, PillPreferences.KEY_DOUBLE_TAP_PLAY_PAUSE)
        bindSwitch(behavior.switchVolumeSwipeGesture, PillPreferences.KEY_VOLUME_SWIPE_GESTURE)
        bindSwitch(behavior.switchHapticFeedback, PillPreferences.KEY_HAPTIC_FEEDBACK)

        bindSwitch(behavior.switchAutoExpandEnabled, PillPreferences.KEY_AUTO_EXPAND_ENABLED) {
            updateDependentStates(animateModeSwap = false)
        }
        bindChipGroup(behavior.chipsAutoExpandStyle) { id ->
            val style = when (id) {
                R.id.chip_auto_expand_none -> PillPreferences.AUTO_EXPAND_NONE
                R.id.chip_auto_expand_full -> PillPreferences.AUTO_EXPAND_FULL
                else -> PillPreferences.AUTO_EXPAND_INLINE
            }
            updateDependentStates(animateModeSwap = false)
            editPrefs { putString(PillPreferences.KEY_AUTO_EXPAND_STYLE, style) }
        }
        behavior.sliderAutoExpandDuration.addOnChangeListener { _, value, fromUser ->
            val stepped = ((value * 2f).roundToInt() / 2f)
                .coerceIn(
                    PillPreferences.MIN_AUTO_EXPAND_DURATION_SEC,
                    PillPreferences.MAX_AUTO_EXPAND_DURATION_SEC
                )
            behavior.valueAutoExpandDuration.text = String.format(Locale.US, "%.1fs", stepped)
            if (fromUser && !isBindingUi) {
                editPrefs { putFloat(PillPreferences.KEY_AUTO_EXPAND_DURATION_SEC, stepped) }
            }
        }
        bindSwitch(behavior.switchAutoExpandTrack, PillPreferences.KEY_AUTO_EXPAND_TRACK_CHANGE)
        bindSwitch(behavior.switchAutoExpandBluetooth, PillPreferences.KEY_AUTO_EXPAND_BLUETOOTH)
        bindSwitch(behavior.switchAutoExpandCharging, PillPreferences.KEY_AUTO_EXPAND_CHARGING)
        bindSwitch(behavior.switchAutoExpandTimerNav, PillPreferences.KEY_AUTO_EXPAND_TIMER_NAV)

        // Activities
        bindSwitch(activities.switchCatTimers, PillPreferences.KEY_CATEGORY_TIMERS)
        bindSwitch(activities.switchCatNavigation, PillPreferences.KEY_CATEGORY_NAVIGATION)
        bindSwitch(activities.switchCatLiveUpdates, PillPreferences.KEY_CATEGORY_LIVE_UPDATES)
        bindSwitch(activities.switchCatCalls, PillPreferences.KEY_CATEGORY_CALLS)
        bindSwitch(
            activities.switchCatDownloadsRecordings,
            PillPreferences.KEY_CATEGORY_DOWNLOADS_RECORDINGS
        )
        activities.rowIgnoredApps.setOnClickListener {
            if (activities.rowIgnoredApps.isEnabled) {
                HapticHelper.contextClick(activities.rowIgnoredApps)
                showIgnoredAppsDialog()
            }
        }

        bindSwitch(activities.switchHwFlashlight, PillPreferences.KEY_HW_FLASHLIGHT)
        bindSwitch(activities.switchHwBluetooth, PillPreferences.KEY_HW_BLUETOOTH) {
            updateDependentStates(animateModeSwap = false)
        }
        activities.rowIgnoredBluetooth.setOnClickListener {
            if (activities.rowIgnoredBluetooth.isEnabled) {
                HapticHelper.contextClick(activities.rowIgnoredBluetooth)
                openIgnoredBluetoothWithPermission()
            }
        }
        activities.sliderBtTimeout.addOnChangeListener { _, value, fromUser ->
            val rawSec = value.roundToInt()
            val sec = if (rawSec <= 0) 0 else rawSec.coerceIn(5, PillPreferences.MAX_BT_ACTIVITY_TIMEOUT_SEC)
            activities.valueBtTimeout.text = formatBtTimeout(sec)
            if (fromUser && !isBindingUi) {
                editPrefs { putInt(PillPreferences.KEY_BT_ACTIVITY_TIMEOUT_SEC, sec) }
            }
        }
        bindSwitch(activities.switchHwCharging, PillPreferences.KEY_HW_CHARGING)
        bindSwitch(activities.switchHwHotspot, PillPreferences.KEY_HW_HOTSPOT)
    }

    private fun bindSwitch(
        switchView: MaterialSwitch,
        key: String,
        afterChange: (() -> Unit)? = null
    ) {
        switchView.setOnCheckedChangeListener { _, isChecked ->
            if (!isBindingUi) {
                editPrefs { putBoolean(key, isChecked) }
                afterChange?.invoke()
            }
        }
    }

    private fun bindIntSlider(
        slider: Slider,
        label: TextView,
        key: String,
        min: Int,
        max: Int,
        format: (Int) -> String
    ) {
        slider.addOnChangeListener { _, value, fromUser ->
            val coerced = value.roundToInt().coerceIn(min, max)
            label.text = format(coerced)
            if (fromUser && !isBindingUi) {
                editPrefs { putInt(key, coerced) }
            }
        }
    }

    private fun bindChipGroup(group: ChipGroup, onSelected: (Int) -> Unit) {
        group.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isBindingUi || checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
            HapticHelper.contextClick(group)
            onSelected(checkedIds.first())
        }
    }

    private fun setIntSlider(
        slider: Slider,
        label: TextView,
        value: Int,
        format: (Int) -> String
    ) {
        slider.value = value.toFloat()
        label.text = format(value)
    }

    private fun editPrefs(block: SharedPreferences.Editor.() -> Unit) {
        val prefs = remotePrefs ?: return
        prefs.edit().apply(block).apply()
    }

    private fun setControlsEnabled(enabled: Boolean) {
        isServiceReady = enabled
        val general = binding.pageGeneral
        val appearance = binding.pageAppearance
        val behavior = binding.pageBehavior
        val activities = binding.pageActivities

        val controls: List<View> = listOf(
            // General
            general.switchEnablePill,
            general.chipsStatusBarMode,
            general.chipModeCompactPill,
            general.chipModeFullBar,
            general.switchShowArt,
            general.switchShowMarquee,
            general.switchShowSyncedLyrics,
            general.switchLockscreenPill,
            // Appearance
            appearance.switchDynamicColors,
            appearance.chipsBackdropStyle,
            appearance.chipBackdropKenBurns,
            appearance.chipBackdropAmbientPulse,
            appearance.chipBackdropVinylArt,
            appearance.chipBackdropSolidDark,
            appearance.chipBackdropAuroraDrift,
            appearance.sliderExpandedArtworkSize,
            appearance.chipsProgressStyle,
            appearance.chipProgressSquiggly,
            appearance.chipProgressDouble,
            appearance.chipProgressEqualizer,
            appearance.chipProgressClassic,
            appearance.chipProgressComet,
            appearance.sliderWaveSpeed,
            appearance.sliderGlassBlur,
            appearance.sliderM3Tint,
            appearance.switchGlassMediaCard,
            // Behavior
            behavior.toggleSwipeAction,
            behavior.btnSwipeSkip,
            behavior.btnSwipePlayPause,
            behavior.btnSwipeDisabled,
            behavior.switchDoubleTapPlayPause,
            behavior.switchVolumeSwipeGesture,
            behavior.switchHapticFeedback,
            behavior.switchAutoExpandEnabled,
            // Activities
            activities.switchCatTimers,
            activities.switchCatNavigation,
            activities.switchCatLiveUpdates,
            activities.switchCatCalls,
            activities.switchCatDownloadsRecordings,
            activities.rowIgnoredApps,
            activities.switchHwFlashlight,
            activities.switchHwBluetooth,
            activities.switchHwCharging,
            activities.switchHwHotspot
        )
        controls.forEach { it.isEnabled = enabled }
        updateDependentStates(animateModeSwap = false)
    }

    private fun updateDependentStates(animateModeSwap: Boolean) {
        val general = binding.pageGeneral
        val behavior = binding.pageBehavior
        val activities = binding.pageActivities

        val isFullBar = general.chipsStatusBarMode.checkedChipId == R.id.chip_mode_full_bar
        val targetCompactVis = if (isFullBar) View.GONE else View.VISIBLE
        val targetFullVis = if (isFullBar) View.VISIBLE else View.GONE
        if (animateModeSwap &&
            (general.compactPillOptionsContainer.visibility != targetCompactVis ||
                general.fullBarOptionsContainer.visibility != targetFullVis)
        ) {
            TransitionManager.beginDelayedTransition(
                general.containerGeneral,
                AutoTransition().apply { duration = 180L }
            )
        }
        general.compactPillOptionsContainer.visibility = targetCompactVis
        general.fullBarOptionsContainer.visibility = targetFullVis

        val compactActive = isServiceReady && !isFullBar
        general.switchAbsorbSystemChips.isEnabled = compactActive
        general.sliderMaxWidth.isEnabled = compactActive
        general.sliderCornerRadius.isEnabled = compactActive
        general.sliderStatusBarHeight.isEnabled = compactActive
        general.sliderStatusBarScale.isEnabled = compactActive

        val fullActive = isServiceReady && isFullBar
        val syncedLyricsOn = general.switchShowSyncedLyrics.isChecked
        general.switchFullBarRestoreIdle.isEnabled = fullActive
        general.switchFullBarLyrics.isEnabled = fullActive && syncedLyricsOn
        general.rowFullBarLyrics.alpha = if (syncedLyricsOn) 1f else 0.45f
        general.subtitleFullBarLyrics.text = if (syncedLyricsOn) {
            "Keep track title on the left and stream lyrics on the right"
        } else {
            "Turn on Show Synced Lyrics below to use opposite-wing lyrics"
        }
        general.switchFullBarProgress.isEnabled = fullActive
        general.switchFullBarSystemInfo.isEnabled = fullActive
        general.switchFullBarStackDots.isEnabled = fullActive

        val lockscreenOn = general.switchLockscreenPill.isChecked
        general.lockscreenOptionsContainer.alpha = if (lockscreenOn) 1f else 0.42f
        val lockscreenActive = isServiceReady && lockscreenOn
        general.sliderLockscreenOffset.isEnabled = lockscreenActive
        general.sliderLockscreenMaxWidth.isEnabled = lockscreenActive
        general.sliderLockscreenHeight.isEnabled = lockscreenActive

        val autoExpandOn = behavior.switchAutoExpandEnabled.isChecked
        val autoExpandStyleQuiet = behavior.chipsAutoExpandStyle.checkedChipId == R.id.chip_auto_expand_none
        behavior.autoExpandOptionsContainer.alpha = if (autoExpandOn) 1f else 0.42f
        val styleActive = isServiceReady && autoExpandOn
        behavior.chipsAutoExpandStyle.isEnabled = styleActive
        behavior.chipAutoExpandNone.isEnabled = styleActive
        behavior.chipAutoExpandInline.isEnabled = styleActive
        behavior.chipAutoExpandFull.isEnabled = styleActive

        val autoDetailOn = autoExpandOn && !autoExpandStyleQuiet
        behavior.autoExpandDetailContainer.alpha = if (!autoExpandOn || autoDetailOn) 1f else 0.42f
        val detailActive = isServiceReady && autoDetailOn
        behavior.sliderAutoExpandDuration.isEnabled = detailActive
        behavior.switchAutoExpandTrack.isEnabled = detailActive
        behavior.switchAutoExpandBluetooth.isEnabled = detailActive
        behavior.switchAutoExpandCharging.isEnabled = detailActive
        behavior.switchAutoExpandTimerNav.isEnabled = detailActive

        val btOn = activities.switchHwBluetooth.isChecked
        activities.bluetoothOptionsContainer.alpha = if (btOn) 1f else 0.42f
        val btActive = isServiceReady && btOn
        activities.rowIgnoredBluetooth.isEnabled = btActive
        activities.sliderBtTimeout.isEnabled = btActive
    }

    private fun formatBtTimeout(sec: Int): String = if (sec <= 0) "Never" else "${sec}s"

    private fun updateIgnoredBluetoothSummary() {
        val count = ignoredBluetoothDevices.size
        binding.pageActivities.valueIgnoredBluetooth.text = when (count) {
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
        binding.pageActivities.valueIgnoredApps.text = when (count) {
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
        val btn = binding.pageGeneral.btnRestartSystemui
        btn.isEnabled = false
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
                btn.isEnabled = true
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

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).roundToInt()

    private companion object {
        const val KEY_ACTIVE_TAB = "active_tab_id"
    }
}
