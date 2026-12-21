package com.sidemediapill

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

internal data class ActivityPageHolder(
    val root: FrameLayout,
    val bgView: View,
    val headerRow: LinearLayout,
    val iconView: ImageView,
    val titleView: TextView,
    val subtitleView: TextView,
    val readoutView: TextView,
    val progressView: SegmentedProgressView,
    val torchSlider: TorchBrightnessSlider,
    val actionsRow: LinearLayout
)

/**
 * Builds and binds non-media Live Activity card pages (timers, navigation, calls,
 * flashlight, hotspot, Bluetooth audio, etc.) for [ExpandedMediaCard].
 */
internal object ActivityPageBinder {

    fun createPage(
        context: Context,
        activity: LiveActivityManager.LiveActivity,
        palette: Material3ThemeHelper.Material3Palette,
        dynamicColors: Boolean,
        fallbackArtProvider: (Int) -> Bitmap,
        onDismiss: () -> Unit
    ): ActivityPageHolder {
        val pageRoot = FrameLayout(context)

        // Transparent host so the root card's frosted Material 3 glass & backgroundBlurRadius shine through
        val tintedBg = View(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
        }
        pageRoot.addView(
            tintedBg,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 16), dp(context, 12), dp(context, 16), dp(context, 16))
        }

        // Header row: App/Turn/Caller icon + Title + Subtitle (clickable to open app)
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val iconView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            clipToOutline = true
        }
        headerRow.addView(iconView, LinearLayout.LayoutParams(dp(context, 38), dp(context, 38)))

        val labelCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 10), 0, 0, 0)
        }
        val titleTv = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        val subTv = TextView(context).apply {
            setTextColor(0xB8FFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        labelCol.addView(titleTv)
        labelCol.addView(subTv)
        headerRow.addView(labelCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        content.addView(headerRow)

        // Middle area: Live readout (mm:ss / ETA / %) + optional SegmentedProgressView
        val middleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val readoutTv = TextView(context).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            fontFeatureSettings = "tnum"
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
        }
        middleCol.addView(
            readoutTv,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val progressBar = SegmentedProgressView(context).apply {
            visibility = View.GONE
        }
        middleCol.addView(
            progressBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(context, 10)
            ).apply {
                topMargin = dp(context, 6)
            }
        )

        val torchSlider = TorchBrightnessSlider(context).apply {
            visibility = View.GONE
        }
        middleCol.addView(
            torchSlider,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(context, 26)
            ).apply {
                topMargin = dp(context, 6)
            }
        )

        content.addView(
            middleCol,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        // Action pills row wired to Notification.Action PendingIntents or hardware actions
        val actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        content.addView(
            actionsRow,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        pageRoot.addView(
            content,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        val holder = ActivityPageHolder(
            root = pageRoot,
            bgView = tintedBg,
            headerRow = headerRow,
            iconView = iconView,
            titleView = titleTv,
            subtitleView = subTv,
            readoutView = readoutTv,
            progressView = progressBar,
            torchSlider = torchSlider,
            actionsRow = actionsRow
        )
        bind(context, holder, activity, palette, dynamicColors, fallbackArtProvider, onDismiss)
        return holder
    }

    fun bind(
        context: Context,
        holder: ActivityPageHolder,
        activity: LiveActivityManager.LiveActivity,
        palette: Material3ThemeHelper.Material3Palette,
        dynamicColors: Boolean,
        fallbackArtProvider: (Int) -> Bitmap,
        onDismiss: () -> Unit
    ) {
        holder.bgView.setBackgroundColor(Color.TRANSPARENT)
        holder.headerRow.setOnClickListener {
            try {
                activity.contentIntent?.send()
                onDismiss()
            } catch (_: Throwable) {
            }
        }

        val isNav = activity.type == LiveActivityManager.ActivityType.NAVIGATION
        holder.iconView.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                if (isNav) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(context, 10).toFloat())
                } else {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
        }
        holder.iconView.invalidateOutline()

        if (activity.appIcon != null) {
            holder.iconView.setImageBitmap(activity.appIcon)
        } else {
            holder.iconView.setImageBitmap(fallbackArtProvider(dp(context, 38)))
        }

        holder.titleView.text = activity.title
        holder.subtitleView.text = activity.subtitle
        holder.subtitleView.visibility = if (activity.subtitle.isBlank()) View.GONE else View.VISIBLE

        val accent = if (dynamicColors) activity.vibrantAccent else palette.accent1_200

        val hasProgress = activity.progressMax > 0 || activity.progressSegments.isNotEmpty()
        val hasTimer = activity.baseElapsedRealtimeMs > 0L ||
            activity.type == LiveActivityManager.ActivityType.TIMER_STOPWATCH
        val hasTorchSlider = activity.type == LiveActivityManager.ActivityType.FLASHLIGHT &&
            activity.torchMaxStrengthLevel > 1

        when {
            hasTimer -> {
                holder.readoutView.visibility = View.VISIBLE
                val readoutSp = if (hasTorchSlider) 24f else 32f
                holder.readoutView.setTextSize(TypedValue.COMPLEX_UNIT_SP, readoutSp)
                holder.readoutView.text = activity.formatTimerReadout()
            }
            hasProgress -> {
                val pct = if (activity.progressMax > 0) {
                    ((activity.progressValue * 100f) / activity.progressMax).toInt().coerceIn(0, 100)
                } else {
                    0
                }
                holder.readoutView.visibility = View.VISIBLE
                holder.readoutView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                holder.readoutView.text = activity.statusBadgeText ?: "$pct%"
            }
            !activity.statusBadgeText.isNullOrBlank() -> {
                holder.readoutView.visibility = View.VISIBLE
                holder.readoutView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
                holder.readoutView.text = activity.statusBadgeText
            }
            else -> {
                holder.readoutView.visibility = View.GONE
            }
        }

        if (hasProgress) {
            holder.progressView.visibility = View.VISIBLE
            holder.progressView.progress = activity.progressValue
            holder.progressView.progressMax = activity.progressMax
            holder.progressView.segments = activity.progressSegments
            holder.progressView.accentColor = accent
        } else {
            holder.progressView.visibility = View.GONE
        }

        if (hasTorchSlider) {
            holder.torchSlider.visibility = View.VISIBLE
            holder.torchSlider.maxLevel = activity.torchMaxStrengthLevel
            holder.torchSlider.accentColor = accent
            if (!holder.torchSlider.isDragging) {
                holder.torchSlider.level = activity.torchStrengthLevel
            }
            holder.torchSlider.onLevelChangedListener = { newLevel ->
                HardwareActivityController.setTorchStrength(activity.torchCameraId, newLevel)
            }
        } else {
            holder.torchSlider.visibility = View.GONE
            holder.torchSlider.onLevelChangedListener = null
        }

        holder.actionsRow.removeAllViews()
        when (activity.type) {
            LiveActivityManager.ActivityType.FLASHLIGHT -> {
                val btn = createActionPillButton(
                    context = context,
                    label = "Turn Off",
                    bgColor = accent,
                    textColor = if (dynamicColors) activity.onAccentColor else palette.neutral1_900
                ) { view ->
                    HapticHelper.toggle(view, false)
                    HardwareActivityController.turnOffTorch(activity.torchCameraId)
                }
                holder.actionsRow.addView(btn)
            }

            LiveActivityManager.ActivityType.HOTSPOT -> {
                val btn = createActionPillButton(
                    context = context,
                    label = "Turn Off",
                    bgColor = accent,
                    textColor = if (dynamicColors) activity.onAccentColor else palette.neutral1_900
                ) { view ->
                    HapticHelper.toggle(view, false)
                    HardwareActivityController.turnOffHotspot()
                }
                holder.actionsRow.addView(btn)
            }

            LiveActivityManager.ActivityType.BLUETOOTH_AUDIO -> {
                val outputBtn = createActionPillButton(
                    context = context,
                    label = "Audio Output",
                    bgColor = accent,
                    textColor = if (dynamicColors) activity.onAccentColor else palette.neutral1_900
                ) { view ->
                    HapticHelper.contextClick(view)
                    HardwareActivityController.openMediaOutputDialog(context)
                    onDismiss()
                }
                val disconnectBtn = createActionPillButton(
                    context = context,
                    label = "Disconnect",
                    bgColor = Material3ThemeHelper.secondaryActionFill(palette),
                    textColor = palette.neutral1_900
                ) { view ->
                    HapticHelper.toggle(view, false)
                    HardwareActivityController.disconnectBluetoothDevice(activity.bluetoothDeviceAddress)
                }
                holder.actionsRow.addView(outputBtn)
                holder.actionsRow.addView(
                    disconnectBtn,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginStart = dp(context, 8)
                    }
                )
            }

            else -> {
                activity.actions.forEachIndexed { idx, action ->
                    val pillBgColor = if (idx == 0) {
                        if (dynamicColors) activity.vibrantAccent else palette.accent1_200
                    } else {
                        Material3ThemeHelper.secondaryActionFill(palette)
                    }
                    val textColor = if (idx == 0 && dynamicColors) {
                        activity.onAccentColor
                    } else {
                        palette.neutral1_900
                    }
                    val btn = createActionPillButton(
                        context = context,
                        label = action.label,
                        bgColor = pillBgColor,
                        textColor = textColor
                    ) {
                        try {
                            action.pendingIntent.send()
                        } catch (t: Throwable) {
                            Log.w(ModuleMain.TAG, "Failed to fire action ${action.label}: ${t.message}")
                        }
                    }
                    val lp = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        if (idx > 0) marginStart = dp(context, 8)
                    }
                    holder.actionsRow.addView(btn, lp)
                }
            }
        }
    }

    private fun createActionPillButton(
        context: Context,
        label: String,
        bgColor: Int,
        textColor: Int,
        onClick: (View) -> Unit
    ): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(context, 14), dp(context, 8), dp(context, 14), dp(context, 8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 18).toFloat()
                setColor(bgColor)
            }
            setOnClickListener { onClick(it) }
        }
    }

    private fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).toInt()
}
