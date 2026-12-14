package ir.night.guard

import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import android.view.*
import android.widget.*

/**
 * Shared LRU cache for app icons and labels so neither AppPicker scrolling nor PlanEditor rendering
 * performs synchronous PackageManager IPC or bitmap decoding on the UI thread.
 */
object AppDisplayCache {
    private val icons = LruCache<String, Drawable>(128)
    private val labels = LruCache<String, String>(256)

    fun getCachedIcon(pkg: String): Drawable? = icons.get(pkg)

    fun putIcon(pkg: String, icon: Drawable) {
        icons.put(pkg, icon)
    }

    fun getCachedLabel(pkg: String): String? = labels.get(pkg)

    fun putLabel(pkg: String, label: String) {
        labels.put(pkg, label)
    }

    fun seedLabels(entries: List<AppEntry>) {
        for (e in entries) labels.put(e.packageName, e.label)
    }

    /** Formats cached labels immediately and resolves any misses off-thread on [GuardRuntime.iconExecutor]. */
    fun bindLabelsAsync(
        activity: MainActivity,
        packages: Set<String>,
        target: TextView
    ) {
        fun formatCurrent(): String = packages.map { pkg -> labels.get(pkg) ?: pkg }
            .sorted()
            .joinToString("، ")

        target.text = formatCurrent()
        val missing = packages.filter { labels.get(it) == null }
        if (missing.isEmpty()) return
        val pm = activity.packageManager
        GuardRuntime.iconExecutor.execute {
            for (pkg in missing) {
                val label = runCatching {
                    val info = if (android.os.Build.VERSION.SDK_INT >= 33) {
                        pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0L))
                    } else {
                        @Suppress("DEPRECATION")
                        pm.getApplicationInfo(pkg, 0)
                    }
                    pm.getApplicationLabel(info).toString()
                }.getOrNull() ?: pkg
                labels.put(pkg, label)
            }
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    target.text = formatCurrent()
                }
            }
        }
    }
}

fun MainActivity.appPicker(initial: Set<String>, done: (Set<String>) -> Unit) {
    val selected = initial.toMutableSet()
    val search = field("جست‌وجوی برنامه…", "")
    val filters = row()
    val emptyView = hint("برنامه‌ای با این جست‌وجو پیدا نشد.").apply {
        gravity = Gravity.CENTER
        setPadding(dp(Space.LG), dp(Space.XL), dp(Space.LG), dp(Space.XL))
        visibility = View.GONE
    }
    val list = ListView(this).apply {
        divider = ColorDrawable(palette.border)
        dividerHeight = dp(1)
    }
    val panel = column().apply {
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        setBackgroundColor(palette.surface)
        setPadding(dp(Space.MD), dp(Space.MD), dp(Space.MD), dp(Space.SM))
        addView(search, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(Space.SM) })
        addView(filters, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(Space.SM) })
        addView(emptyView, LinearLayout.LayoutParams(-1, -2))
        addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
    }
    val dialog = dialog().setTitle("انتخاب برنامه‌ها").setView(panel)
        .setPositiveButton("تأیید") { _, _ -> done(selected.toSet()) }
        .setNegativeButton("انصراف", null).show()
    dialog.window?.setLayout(-1, -1)

    val iconSizePx = dp(34)
    var all = emptyList<AppEntry>()
    var visible = all
    var filter = 0
    var loaded = false

    val filterTitles = listOf("همه", "منتخب", "سیستمی")
    val filterButtons = ArrayList<Button>(3)

    fun paintFilterPills() {
        filterButtons.forEachIndexed { idx, btn ->
            val active = idx == filter
            btn.isSelected = active
            btn.setTextColor(if (active) palette.onAccent else palette.ink)
            btn.background = pressable(
                box(if (active) palette.accent else palette.inset, Radius.MD, if (active) Color.TRANSPARENT else palette.border),
                Radius.MD
            )
        }
    }

    val rows = object : BaseAdapter() {
        override fun getCount() = visible.size
        override fun getItem(position: Int) = visible[position]
        override fun getItemId(position: Int) = visible[position].packageName.hashCode().toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val item = getItem(position)
            val check = convertView as? CheckBox ?: CheckBox(this@appPicker).apply {
                minimumHeight = dp(60)
                textSize = 15.5f
                setTextColor(palette.ink)
                setPadding(dp(Space.SM), dp(Space.SM), dp(Space.SM), dp(Space.SM))
                compoundDrawablePadding = dp(Space.MD)
                buttonTintList = android.content.res.ColorStateList.valueOf(palette.accent)
            }
            val pkg = item.packageName
            check.tag = pkg
            check.text = item.label
            check.isChecked = pkg in selected

            val cachedIcon = AppDisplayCache.getCachedIcon(pkg)
            if (cachedIcon != null) {
                val drawable = cachedIcon.constantState?.newDrawable(resources) ?: cachedIcon
                drawable.setBounds(0, 0, iconSizePx, iconSizePx)
                check.setCompoundDrawablesRelative(null, null, drawable, null)
            } else {
                check.setCompoundDrawablesRelative(null, null, null, null)
                val pm = packageManager
                GuardRuntime.iconExecutor.execute {
                    val loadedIcon = runCatching { pm.getApplicationIcon(pkg) }.getOrNull()
                    if (loadedIcon != null) {
                        AppDisplayCache.putIcon(pkg, loadedIcon)
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed && check.tag == pkg) {
                                val drawable = loadedIcon.constantState?.newDrawable(resources) ?: loadedIcon
                                drawable.setBounds(0, 0, iconSizePx, iconSizePx)
                                check.setCompoundDrawablesRelative(null, null, drawable, null)
                            }
                        }
                    }
                }
            }

            check.setOnClickListener {
                if (check.isChecked) selected.add(pkg) else selected.remove(pkg)
                if (filter == 1) visible = visible.filter { it.packageName in selected }
                notifyDataSetChanged()
                emptyView.visibility = if (loaded && visible.isEmpty()) View.VISIBLE else View.GONE
                dialog.setTitle("انتخاب برنامه‌ها  ·  ${selected.size}".fa())
            }
            return check
        }
    }
    list.adapter = rows

    fun update() {
        paintFilterPills()
        val normQuery = PersianSearch.normalize(search.text.toString())
        val base = all.filter {
            filter == 0 ||
                (filter == 1 && it.packageName in selected) ||
                (filter == 2 && it.system)
        }
        visible = if (normQuery.isEmpty()) {
            base
        } else {
            base.mapNotNull { entry ->
                val labelRank = PersianSearch.rankMatch(entry.normalizedLabel, normQuery)
                val pkgRank = PersianSearch.rankMatch(entry.normalizedPackage, normQuery)?.plus(50)
                val best = when {
                    labelRank != null && pkgRank != null -> minOf(labelRank, pkgRank)
                    labelRank != null -> labelRank
                    else -> pkgRank
                }
                best?.let { entry to it }
            }.sortedWith(compareBy<Pair<AppEntry, Int>> { it.second }.thenBy { it.first.normalizedLabel })
                .map { it.first }
        }
        rows.notifyDataSetChanged()
        emptyView.visibility = if (loaded && visible.isEmpty()) View.VISIBLE else View.GONE
        dialog.setTitle("انتخاب برنامه‌ها  ·  ${selected.size}".fa())
    }

    filterTitles.forEachIndexed { i, title ->
        val btn = chip(title, i == filter) { filter = i; update() }
        filterButtons += btn
        filters.addView(
            btn,
            LinearLayout.LayoutParams(0, -2, 1f).apply {
                if (i > 0) marginStart = dp(6)
            }
        )
    }
    paintFilterPills()
    search.watch { update() }

    GuardRuntime.iconExecutor.execute {
        val entries = runCatching { controller.listUserLaunchableApps() }.getOrDefault(emptyList())
        AppDisplayCache.seedLabels(entries)
        val present = entries.map { it.packageName }.toSet()
        val missing = initial - present
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            loaded = true
            all = entries + missing.map { AppEntry(it, it, false) }
            update()
        }
    }
}
