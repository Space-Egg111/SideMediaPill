package com.sidemediapill

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.math.roundToInt

/**
 * Multi-select Material 3 picker dialogs used by [MainActivity] for ignored Bluetooth devices
 * and ignored apps.
 */
internal object IgnoredPickers {

    private data class BluetoothDeviceItem(
        val name: String,
        val address: String,
        val isConnected: Boolean
    )

    private data class InstalledAppItem(
        val packageName: String,
        val label: String,
        val isSystem: Boolean,
        val icon: Drawable?
    )

    @SuppressLint("MissingPermission")
    fun showBluetoothDialog(
        activity: AppCompatActivity,
        currentSelection: Set<String>,
        onSave: (Set<String>) -> Unit,
        onClearAll: () -> Unit
    ) {
        val workingSelection = currentSelection.mapTo(HashSet()) { it.uppercase(Locale.US) }
        val textPrimary = ContextCompat.getColor(activity, R.color.smp_text_primary)
        val textSecondary = ContextCompat.getColor(activity, R.color.smp_text_secondary)
        val primaryColor = ContextCompat.getColor(activity, R.color.smp_primary)

        val deviceMap = LinkedHashMap<String, BluetoothDeviceItem>()
        val btManager = activity.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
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

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 20), dp(activity, 8), dp(activity, 20), dp(activity, 4))
        }

        var adapterList: BaseAdapter? = null
        if (items.isEmpty()) {
            val emptyView = TextView(activity).apply {
                text = "No paired or connected Bluetooth devices found."
                setTextColor(textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(dp(activity, 4), dp(activity, 18), dp(activity, 4), dp(activity, 18))
            }
            container.addView(emptyView)
        } else {
            val subtitleView = TextView(activity).apply {
                text = "Ignored devices won't trigger pill pop-ins or stack cards."
                setTextColor(textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(dp(activity, 2), 0, dp(activity, 2), dp(activity, 6))
            }
            container.addView(subtitleView)

            val countView = TextView(activity).apply {
                setTextColor(primaryColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(dp(activity, 2), 0, dp(activity, 2), dp(activity, 6))
            }
            fun updateCount() {
                countView.text = formatSelectionCount(workingSelection.size, "device", "devices")
            }
            updateCount()
            container.addView(countView)

            val rippleBg = resolveSelectableRipple(activity)
            val listView = ListView(activity).apply {
                dividerHeight = 0
                if (rippleBg != 0) setSelector(rippleBg)
            }
            val listAdapter = object : BaseAdapter() {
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
                        row = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(activity, 4), dp(activity, 8), dp(activity, 4), dp(activity, 8))
                        }
                        val textCol = LinearLayout(activity).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(activity, 2), 0, dp(activity, 10), 0)
                        }
                        titleView = TextView(activity).apply {
                            setTextColor(textPrimary)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                            isSingleLine = true
                            ellipsize = TextUtils.TruncateAt.END
                        }
                        subView = TextView(activity).apply {
                            setTextColor(textSecondary)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                            isSingleLine = true
                            ellipsize = TextUtils.TruncateAt.END
                        }
                        textCol.addView(titleView)
                        textCol.addView(subView)
                        row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                        checkBox = MaterialCheckBox(activity).apply {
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
            adapterList = listAdapter
            listView.adapter = listAdapter
            listView.setOnItemClickListener { _, _, position, _ ->
                val item = items.getOrNull(position) ?: return@setOnItemClickListener
                HapticHelper.contextClick(listView)
                if (!workingSelection.remove(item.address)) {
                    workingSelection.add(item.address)
                }
                updateCount()
                listAdapter.notifyDataSetChanged()
            }

            val maxListHeight = (activity.resources.displayMetrics.heightPixels * 0.42f)
                .roundToInt()
                .coerceAtLeast(dp(activity, 180))
            container.addView(
                listView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    if (items.size <= 5) ViewGroup.LayoutParams.WRAP_CONTENT else maxListHeight
                )
            )
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Ignored Bluetooth Devices")
            .setView(container)
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Clear All") { _, _ -> onClearAll() }
            .setPositiveButton("Save") { _, _ -> onSave(workingSelection) }
            .create()

        dialog.show()

        // Also probe A2DP & Headset proxies to mark currently connected audio devices accurately
        val listAdapter = adapterList
        if (adapter != null && listAdapter != null) {
            val profileListener = object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    val connected = try {
                        proxy.connectedDevices
                    } catch (_: Throwable) {
                        emptyList()
                    }
                    var updated = false
                    activity.runOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed || !dialog.isShowing) {
                            return@runOnUiThread
                        }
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
                            listAdapter.notifyDataSetChanged()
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
                adapter.getProfileProxy(activity, profileListener, BluetoothProfile.A2DP)
                adapter.getProfileProxy(activity, profileListener, BluetoothProfile.HEADSET)
            } catch (_: Throwable) {
            }
        }
    }

    fun showAppsDialog(
        activity: AppCompatActivity,
        ioExecutor: Executor,
        currentSelection: Set<String>,
        onSave: (Set<String>) -> Unit,
        onClearAll: () -> Unit
    ) {
        val workingSelection = currentSelection.toMutableSet()
        val textPrimary = ContextCompat.getColor(activity, R.color.smp_text_primary)
        val textSecondary = ContextCompat.getColor(activity, R.color.smp_text_secondary)
        val primaryColor = ContextCompat.getColor(activity, R.color.smp_primary)
        val surfaceVariant = ContextCompat.getColor(activity, R.color.smp_surface_variant)
        val outlineColor = ContextCompat.getColor(activity, R.color.smp_outline)

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 20), dp(activity, 10), dp(activity, 20), dp(activity, 4))
        }

        val searchBox = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(activity, 12), dp(activity, 4), dp(activity, 4), dp(activity, 4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(activity, 14).toFloat()
                setColor(surfaceVariant)
                setStroke(dp(activity, 1), outlineColor)
            }
        }
        val searchIcon = ImageView(activity).apply {
            setImageResource(R.drawable.ic_search)
            setColorFilter(textSecondary)
        }
        val searchInput = EditText(activity).apply {
            hint = "Search apps or packages…"
            setHintTextColor(textSecondary)
            setTextColor(textPrimary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isSingleLine = true
            background = null
            setPadding(dp(activity, 8), dp(activity, 8), dp(activity, 8), dp(activity, 8))
        }
        val clearBtn = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(textSecondary)
            contentDescription = "Clear search"
            visibility = View.GONE
            val ripple = resolveSelectableRippleBorderless(activity)
            if (ripple != 0) setBackgroundResource(ripple) else background = null
            setOnClickListener {
                searchInput.text?.clear()
            }
        }
        searchBox.addView(searchIcon, LinearLayout.LayoutParams(dp(activity, 18), dp(activity, 18)))
        searchBox.addView(searchInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        searchBox.addView(clearBtn, LinearLayout.LayoutParams(dp(activity, 34), dp(activity, 34)))
        container.addView(
            searchBox,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val metaRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(activity, 2), dp(activity, 8), dp(activity, 2), dp(activity, 4))
        }
        val countView = TextView(activity).apply {
            setTextColor(primaryColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        fun updateCount() {
            countView.text = formatSelectionCount(workingSelection.size, "app", "apps")
        }
        updateCount()

        val systemLabel = TextView(activity).apply {
            text = "System apps"
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, 0, dp(activity, 8), 0)
        }
        val systemSwitch = MaterialSwitch(activity).apply {
            isChecked = false
        }
        metaRow.addView(countView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        metaRow.addView(systemLabel)
        metaRow.addView(systemSwitch)
        container.addView(metaRow)

        val loadingBar = ProgressBar(activity).apply {
            setPadding(0, dp(activity, 28), 0, dp(activity, 28))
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

        val emptySearchView = TextView(activity).apply {
            text = "No matching apps"
            gravity = Gravity.CENTER
            setTextColor(textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding(0, dp(activity, 28), 0, dp(activity, 28))
            visibility = View.GONE
        }
        container.addView(emptySearchView)

        val rippleBg = resolveSelectableRipple(activity)
        val listView = ListView(activity).apply {
            dividerHeight = 0
            visibility = View.GONE
            if (rippleBg != 0) setSelector(rippleBg)
        }
        val listHeightPx = (activity.resources.displayMetrics.heightPixels * 0.46f)
            .roundToInt()
            .coerceAtLeast(dp(activity, 220))
        container.addView(
            listView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                listHeightPx
            )
        )

        var allApps: List<InstalledAppItem> = emptyList()
        var filteredApps: List<InstalledAppItem> = emptyList()
        var appsLoaded = false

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
                    row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(activity, 4), dp(activity, 8), dp(activity, 4), dp(activity, 8))
                    }
                    iconView = ImageView(activity).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    }
                    row.addView(iconView, LinearLayout.LayoutParams(dp(activity, 34), dp(activity, 34)))

                    val textCol = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(activity, 12), 0, dp(activity, 8), 0)
                    }
                    titleView = TextView(activity).apply {
                        setTextColor(textPrimary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        isSingleLine = true
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    pkgView = TextView(activity).apply {
                        setTextColor(textSecondary)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        isSingleLine = true
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    textCol.addView(titleView)
                    textCol.addView(pkgView)
                    row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                    checkBox = MaterialCheckBox(activity).apply {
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
            clearBtn.visibility = if (query.isEmpty()) View.GONE else View.VISIBLE
            val showSystem = systemSwitch.isChecked
            filteredApps = allApps.filter { app ->
                val passesSystem = showSystem || !app.isSystem || app.packageName in workingSelection
                val passesQuery = query.isEmpty() ||
                    app.label.lowercase(Locale.US).contains(query) ||
                    app.packageName.lowercase(Locale.US).contains(query)
                passesSystem && passesQuery
            }
            if (appsLoaded) {
                val empty = filteredApps.isEmpty()
                emptySearchView.visibility = if (empty) View.VISIBLE else View.GONE
                listView.visibility = if (empty) View.GONE else View.VISIBLE
            }
            adapter.notifyDataSetChanged()
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            val item = filteredApps.getOrNull(position) ?: return@setOnItemClickListener
            HapticHelper.contextClick(listView)
            if (!workingSelection.remove(item.packageName)) {
                workingSelection.add(item.packageName)
            }
            updateCount()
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

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle("Ignored Apps")
            .setView(container)
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Clear All") { _, _ -> onClearAll() }
            .setPositiveButton("Save") { _, _ -> onSave(workingSelection) }
            .create()

        dialog.show()

        ioExecutor.execute {
            val pm = activity.packageManager
            val loaded = try {
                pm.getInstalledApplications(PackageManager.GET_META_DATA)
                    .asSequence()
                    .filter { it.packageName != activity.packageName }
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

            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed || !dialog.isShowing) {
                    return@runOnUiThread
                }
                allApps = loaded
                appsLoaded = true
                loadingBar.visibility = View.GONE
                applyFilter()
            }
        }
    }

    private fun formatSelectionCount(count: Int, singular: String, plural: String): String =
        when (count) {
            0 -> "No $plural selected"
            1 -> "1 $singular selected"
            else -> "$count $plural selected"
        }

    private fun resolveSelectableRipple(context: Context): Int {
        val out = TypedValue()
        return if (context.theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)) {
            out.resourceId
        } else {
            0
        }
    }

    private fun resolveSelectableRippleBorderless(context: Context): Int {
        val out = TypedValue()
        return if (context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, out, true)) {
            out.resourceId
        } else {
            0
        }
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

    private fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).roundToInt()
}
