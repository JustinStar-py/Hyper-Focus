package ir.night.guard

import android.animation.ValueAnimator
import android.app.*
import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.*
import android.view.*
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import android.widget.*
import android.window.OnBackInvokedDispatcher

class MainActivity : Activity() {
    val controller by lazy { GuardRuntime.coordinator(this) }
    val store get() = controller.store
    lateinit var palette: PixelTheme
    lateinit var body: LinearLayout
    private var scroll: ScrollView? = null
    private var topBar: LinearLayout? = null
    private var tabBar: LinearLayout? = null
    private var snackbarView: TextView? = null
    private var shellLight: Boolean? = null
    private val handler = Handler(Looper.getMainLooper())
    private val tabTitles = listOf("طرح‌ها", "تایمر", "تنظیمات")
    private val tabIcons = listOf(R.drawable.ic_nav_plans, R.drawable.ic_nav_timer, R.drawable.ic_nav_settings)
    private var tab = 0
    private var busy = false
    private var introShowing = false
    private var resumed = false
    var timerDraft = "۲۵"
    var countdown: TextView? = null
    var timerMeter: FrameLayout? = null
    var timerTotalDurationMs: Long = 0L
    var nextPlanCountdown: TextView? = null
    var nextPlanTarget: java.time.Instant? = null
    var homePlanLimit: Int = 25
    var homePlanQuery: String = ""

    /** The open plan editor, if any. Use openEditor()/closeEditor(), do not assign directly. */
    var editorDraft: EditorDraft? = null
        private set

    /** Set by confirmDanger(); dismissed in onDestroy so no window leaks. */
    var dangerDialog: AlertDialog? = null

    /**
     * Back hook for full-screen pages. Return true = back was handled.
     * The editor sets it when it opens and clears it when it closes.
     */
    var backInterceptor: (() -> Boolean)? = null

    private var boundary: java.time.Instant? = null
    private var timerWasActive = false
    private var pendingCallRoleCheck = false

    private val hideSnackbar = Runnable {
        val sb = snackbarView ?: return@Runnable
        if (motionTier() == MotionTier.OFF) {
            sb.visibility = View.GONE
        } else {
            sb.animate().alpha(0f).translationY(dp(12).toFloat()).setDuration(140)
                .withEndAction { sb.visibility = View.GONE }
                .start()
        }
    }

    private val tick = Runnable {
        val s = controller.snapshot()
        val unchanged = s.nextBoundary == boundary && s.timerActive == timerWasActive
        when {
            // Editing: never rebuild the form (keyboard, focus, unsaved draft stay put).
            editorDraft != null -> schedule(s)
            // Running timer on screen: update only the countdown text (and meter if present).
            s.timerActive && countdown != null && unchanged -> {
                countdown?.text = countdownText(s)
                timerMeter?.let { container ->
                    if (timerTotalDurationMs > 0L) {
                        val frac = (1f - s.timerRemainingMillis.toFloat() / timerTotalDurationMs.toFloat()).coerceIn(0f, 1f)
                        container.removeAllViews()
                        container.addView(meter(frac, palette.accent), FrameLayout.LayoutParams(-1, dp(8)))
                    }
                }
                schedule(s)
            }
            // Home tab with no boundary crossed: update only the next-plan countdown text without rebuilding all cards.
            unchanged && nextPlanCountdown != null && nextPlanTarget != null && currentFocus !is EditText -> {
                nextPlanCountdown?.text = nextPlanCountdownText(s.now, nextPlanTarget!!)
                schedule(s)
            }
            // User is typing and nothing relevant changed: keep the view (and keyboard/focus).
            unchanged && currentFocus is EditText -> schedule(s)
            else -> render()
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        // Initialize palette eagerly so callbacks before onResume (e.g. onActivityResult after recreation)
        // never hit UninitializedPropertyAccessException.
        palette = PixelTheme(store.themeMode == GuardStore.THEME_LIGHT)
        tab = state?.getInt("tab") ?: 0
        timerDraft = state?.getString("timerDraft") ?: timerDraft
        homePlanLimit = state?.getInt("homePlanLimit", 25) ?: 25
        homePlanQuery = state?.getString("homePlanQuery") ?: ""
        if (state != null) restoreDraft(state)?.let { setEditor(it) }
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
                navigateBack()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("tab", tab)
        outState.putString("timerDraft", timerDraft)
        outState.putInt("homePlanLimit", homePlanLimit)
        outState.putString("homePlanQuery", homePlanQuery)
        editorDraft?.writeTo(outState)
        super.onSaveInstanceState(outState)
    }

    @Deprecated("Legacy Android")
    override fun onBackPressed() = navigateBack()

    private fun navigateBack() {
        if (backInterceptor?.invoke() == true) return
        if (tab != 0) select(0)
        else if (!controller.snapshot().phoneLockActive) finish()
    }

    override fun onResume() {
        super.onResume()
        GuardRuntime.endSelfSystemDialog()
        resumed = true
        render()
        if (pendingCallRoleCheck) {
            pendingCallRoleCheck = false
            handleCallRoleReturn()
        }
        if (store.needsIntro && !introShowing) intro()
        GuardRuntime.runPolicySafe(this, "resume") { controller.reconcile("resume", true) }
    }

    override fun onPause() {
        resumed = false
        handler.removeCallbacks(tick)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacks(hideSnackbar)
        dangerDialog?.dismiss()
        dangerDialog = null
        super.onDestroy()
    }

    fun select(index: Int) {
        if (editorDraft != null) return // tabs are inert while editing
        if (index == tab) {
            scroll?.smoothScrollTo(0, 0)
            return
        }
        tab = index
        render(true)
    }

    fun motionTier(): MotionTier = when {
        store.reducedMotion || !ValueAnimator.areAnimatorsEnabled() -> MotionTier.OFF
        getSystemService(ActivityManager::class.java)?.isLowRamDevice == true -> MotionTier.LITE
        else -> MotionTier.FULL
    }

    /** Non-blocking transient feedback banner floating above the bottom bar. */
    fun showSnackbar(message: String) {
        val sb = snackbarView ?: run {
            alert(message)
            return
        }
        handler.removeCallbacks(hideSnackbar)
        sb.animate().cancel()
        sb.text = message
        sb.visibility = View.VISIBLE
        if (motionTier() == MotionTier.OFF) {
            sb.alpha = 1f
            sb.translationY = 0f
        } else {
            sb.alpha = 0f
            sb.translationY = dp(12).toFloat()
            sb.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(180)
                .setInterpolator(EASE_OUT)
                .start()
        }
        handler.postDelayed(hideSnackbar, 3_200L)
    }

    // ───────────── editor state ─────────────

    private fun setEditor(draft: EditorDraft?) {
        editorDraft = draft
        backInterceptor = if (draft != null) ({ requestEditorExit(); true }) else null
    }

    /** Opens the full-screen editor. original = null for a new plan. */
    fun openEditor(original: Plan?) {
        if (editorDraft != null) return
        if (original != null && controller.snapshot().pendingFor(original.id) != null) {
            alert(PENDING_PLAN_MESSAGE)
            return
        }
        setEditor(EditorDraft.fresh(original))
        render(true)
    }

    /**
     * Closes the editor. From change()'s onDone leave [rerender] false (change renders right after);
     * from cancel/discard paths pass true.
     */
    fun closeEditor(rerender: Boolean = false) {
        setEditor(null)
        scroll?.scrollTo(0, 0)
        if (rerender) render(true)
    }

    fun requestEditorExit() {
        val draft = editorDraft ?: return
        if (!draft.isDirty()) {
            closeEditor(true)
            return
        }
        dialog().setMessage("تغییرات ذخیره نشده‌اند. خارج شوی؟")
            .setNegativeButton("ادامهٔ ویرایش", null)
            .setPositiveButton("خروج بدون ذخیره") { _, _ -> closeEditor(true) }
            .show()
    }

    private fun saveEditor(draft: EditorDraft) {
        val original = draft.original
        if (original != null && controller.snapshot().pendingFor(original.id) != null) {
            alert(PENDING_PLAN_MESSAGE)
            return
        }
        draft.attempted = true
        val issues = draft.issues()
        if (issues.isNotEmpty()) {
            draft.light?.invoke()
            scroll?.smoothScrollTo(0, 0)
            return
        }
        if (original != null && !draft.isDirty()) {
            closeEditor(true) // nothing to save
            return
        }
        // Closes the editor only when savePlan succeeded (onSaved runs in change's onDone).
        savePreview(draft.toPlan(), original) { closeEditor() }
    }

    // ───────────── shell ─────────────

    private fun styleSystemBars() {
        @Suppress("DEPRECATION")
        window.statusBarColor = palette.background
        @Suppress("DEPRECATION")
        window.navigationBarColor = palette.surfaceElevated
        if (Build.VERSION.SDK_INT >= 30) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (palette.light) mask else 0, mask)
        } else {
            @Suppress("DEPRECATION")
            val flags = window.decorView.systemUiVisibility
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (palette.light) {
                flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            } else {
                flags and (View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR).inv()
            }
        }
    }

    /** Built once per theme. render() only swaps the content of [body], [topBar], and [tabBar]. */
    private fun buildShell() {
        styleSystemBars()
        val overlayRoot = FrameLayout(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(palette.background)
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
                ) else {
                    @Suppress("DEPRECATION")
                    insets.systemWindowInsets
                }
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }

        val root = column().apply {
            setBackgroundColor(palette.background)
        }

        // Contextual top app bar (shown for full-screen flows like Plan Editor).
        val header = column().apply {
            setBackgroundColor(palette.surfaceElevated)
            visibility = View.GONE
        }
        topBar = header
        root.addView(header, LinearLayout.LayoutParams(-1, -2))

        // Adaptive readable width on tablets / landscape (>= 600dp), full-bleed on phones.
        val wideScreen = resources.configuration.screenWidthDp >= 600
        body = column().apply {
            setPadding(dp(Space.LG), dp(Space.LG), dp(Space.LG), dp(Space.XL))
        }
        val scrollHost = FrameLayout(this).apply {
            val lp = if (wideScreen) {
                FrameLayout.LayoutParams(dp(560), -2, Gravity.CENTER_HORIZONTAL)
            } else {
                FrameLayout.LayoutParams(-1, -2)
            }
            addView(body, lp)
        }
        val sv = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(scrollHost, FrameLayout.LayoutParams(-1, -2))
        }
        scroll = sv
        root.addView(sv, LinearLayout.LayoutParams(-1, 0, 1f))

        root.addView(View(this).apply { setBackgroundColor(palette.border) }, LinearLayout.LayoutParams(-1, dp(1)))
        val bar = row().apply {
            setBackgroundColor(palette.surfaceElevated)
            setPadding(dp(Space.SM), dp(Space.XS), dp(Space.SM), dp(Space.XS))
        }
        tabBar = bar
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))

        overlayRoot.addView(root, FrameLayout.LayoutParams(-1, -1))

        // Floating Snackbar above the bottom bar (polite live region announces automatically for TalkBack).
        val sb = TextView(this).apply {
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.ink)
            textDirection = View.TEXT_DIRECTION_RTL
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            background = box(palette.surfaceElevated, Radius.MD, palette.accent, strokeDp = 1)
            elevation = dp(6).toFloat()
            setPadding(dp(Space.LG), dp(Space.MD), dp(Space.LG), dp(Space.MD))
            setOnClickListener {
                handler.removeCallbacks(hideSnackbar)
                visibility = View.GONE
            }
        }
        snackbarView = sb
        overlayRoot.addView(
            sb,
            FrameLayout.LayoutParams(if (wideScreen) dp(480) else -1, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                marginStart = dp(Space.LG)
                marginEnd = dp(Space.LG)
                bottomMargin = dp(76)
            }
        )

        setContentView(overlayRoot)
        overlayRoot.requestApplyInsets()
        shellLight = palette.light
    }

    private fun updateTopBar() {
        val bar = topBar ?: return
        bar.removeAllViews()
        val draft = editorDraft
        if (draft == null) {
            bar.visibility = View.GONE
            return
        }
        bar.visibility = View.VISIBLE
        bar.addView(row().apply {
            minimumHeight = dp(56)
            setPadding(dp(Space.SM), dp(Space.XS), dp(Space.LG), dp(Space.XS))
            val backBtn = FrameLayout(context).apply {
                minimumWidth = dp(48)
                minimumHeight = dp(48)
                isClickable = true
                isFocusable = true
                contentDescription = "بازگشت"
                background = pressable(box(android.graphics.Color.TRANSPARENT, Radius.PILL, strokeDp = 0), Radius.PILL)
                addView(iconView(R.drawable.ic_back, 22, palette.ink), FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
                setOnClickListener { requestEditorExit() }
            }
            addView(backBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(hSpacer(Space.XS))
            flex(heading(if (draft.original == null) "طرح جدید" else "ویرایش طرح", 20))
        })
        bar.addView(View(this).apply { setBackgroundColor(palette.border) }, LinearLayout.LayoutParams(-1, dp(1)))
    }

    /** Bottom bar: Material-style icon+label tabs normally, "انصراف | ذخیره طرح" while editing. */
    private fun updateTabs() {
        val bar = tabBar ?: return
        bar.removeAllViews()
        val draft = editorDraft
        if (draft != null) {
            bar.setPadding(dp(Space.MD), dp(Space.SM), dp(Space.MD), dp(Space.SM))
            fun lp() = LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4); marginEnd = dp(4) }
            bar.addView(action2("انصراف") { requestEditorExit() }, lp())
            bar.addView(action("ذخیره طرح", primary = true, iconRes = R.drawable.ic_check) { saveEditor(draft) }, lp())
            return
        }
        bar.setPadding(dp(Space.SM), dp(Space.XS), dp(Space.SM), dp(Space.XS))
        tabTitles.forEachIndexed { index, title ->
            bar.addView(
                tabItem(title, tabIcons[index], tab == index) { select(index) },
                LinearLayout.LayoutParams(0, -2, 1f)
            )
        }
    }

    fun render(transition: Boolean = false) {
        if (isFinishing || isDestroyed) return
        palette = PixelTheme(store.themeMode == GuardStore.THEME_LIGHT)
        if (shellLight != palette.light) buildShell()
        val sv = scroll ?: return
        val position = if (transition) 0 else sv.scrollY
        val s = controller.snapshot()
        countdown = null
        timerMeter = null
        timerTotalDurationMs = 0L
        nextPlanCountdown = null
        nextPlanTarget = null
        body.animate().cancel()
        body.alpha = 1f
        body.translationY = 0f
        body.removeAllViews()
        updateTopBar()
        updateTabs()
        val draft = editorDraft
        if (draft != null) {
            draft.refresh = { render() }
            editorPage(s, draft)
        } else {
            when (tab) {
                0 -> home(s)
                1 -> timer(s)
                else -> settings(s)
            }
        }
        sv.post { sv.scrollTo(0, position) }
        val motion = motionTier()
        if (transition && motion != MotionTier.OFF) {
            body.alpha = 0.72f
            if (motion == MotionTier.FULL) body.translationY = dp(6).toFloat()
            body.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(180)
                .setInterpolator(EASE_OUT)
                .start()
        }
        if (transition) {
            body.post { body.getChildAt(0)?.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }
        }
        schedule(s)
    }

    private fun schedule(s: ProtectionSnapshot) {
        handler.removeCallbacks(tick)
        boundary = s.nextBoundary
        timerWasActive = s.timerActive
        val delay = if (countdown != null) 1000L else 60000L
        if (resumed) handler.postDelayed(
            tick,
            (boundary?.toEpochMilli()?.minus(System.currentTimeMillis()) ?: delay).coerceIn(50L, delay)
        )
    }

    /**
     * Runs [work] on the policy executor (never on the UI thread).
     * If [work] returns a [ChangeOutcome], shows the appropriate user feedback message.
     */
    fun change(
        note: ChangeNote? = null,
        onDone: (ChangeOutcome?) -> Unit = {},
        work: () -> Any?
    ) {
        if (busy) {
            showSnackbar("ثبت تغییر قبلی در حال انجام است.")
            return
        }
        busy = true
        GuardRuntime.policyExecutor.execute {
            val result = runCatching(work)
            runOnUiThread {
                busy = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                val outcome = result.getOrNull() as? ChangeOutcome
                result.onSuccess { onDone(outcome) }
                render()
                result.onFailure { alert(it.message ?: "ثبت تغییرات ممکن نشد.") }
                if (result.isSuccess) outcomeMessage(outcome, note)?.let { alert(it) }
            }
        }
    }

    /** Immediate cancel of a waiting request (no delay, no confirmation countdown). */
    fun cancelRequest(request: PendingChange) {
        change(onDone = { showSnackbar("درخواست لغو شد.") }) {
            if (!controller.cancelPending(request.id)) {
                throw IllegalStateException("این درخواست دیگر در انتظار نیست.")
            }
        }
    }

    fun appVersionName(): String = runCatching {
        val info = if (Build.VERSION.SDK_INT >= 33) {
            packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0)
        }
        info.versionName ?: "unknown"
    }.getOrDefault("unknown")

    fun copyDiagnosticReport(s: ProtectionSnapshot) {
        val extra = listOf(
            "focusAlive=${GuardRuntime.focusService != null} exactAlarm=${exact()}",
            "master=${s.settings.masterEnabled} strict=${s.strictEnabled} plans=${controller.plans.size} pending=${s.pending.size}",
            "clockSuspect=${s.clockSuspect} tamperLocked=${s.tamperLocked} failOpen=${s.failOpenProblem != null}",
            "adaptiveHomeToLockMs=${store.adaptiveHomeToLockMs} adaptiveLockRetryMs=${store.adaptiveLockRetryMs}",
            "lastHeartbeatMs=${store.lastHeartbeatMillis}"
        )
        val report = store.diagnostics.formatReport(appVersionName(), extra)
        val clipboard = getSystemService(ClipboardManager::class.java)
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("Hyper Focus Diagnostics", report))
            showSnackbar("گزارش عیب‌یابی در کلیپ‌بورد کپی شد.")
        } else {
            alert(report)
        }
    }

    fun safeStart(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure { showSnackbar("این گزینه روی گوشی در دسترس نیست.") }
    }

    fun safeStartForResult(intent: Intent, requestCode: Int) {
        GuardRuntime.beginSelfSystemDialog()
        runCatching {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, requestCode)
        }.onFailure {
            GuardRuntime.endSelfSystemDialog()
            showSnackbar("این گزینه روی گوشی در دسترس نیست.")
        }
    }

    fun requestRuntimePermissions(permissions: Array<String>, requestCode: Int) {
        GuardRuntime.beginSelfSystemDialog()
        runCatching {
            requestPermissions(permissions, requestCode)
        }.onFailure {
            GuardRuntime.endSelfSystemDialog()
            showSnackbar("پنجرهٔ درخواست مجوز روی این گوشی در دسترس نیست.")
        }
    }

    fun dialog() = AlertDialog.Builder(
        this,
        if (palette.light) android.R.style.Theme_Material_Light_Dialog_Alert
        else android.R.style.Theme_Material_Dialog_Alert
    )

    fun alert(message: String) { dialog().setMessage(message).setPositiveButton("باشه", null).show() }

    fun confirm(message: String, ok: () -> Unit) {
        dialog().setMessage(message).setNegativeButton("انصراف", null)
            .setPositiveButton("تأیید") { _, _ -> ok() }.show()
    }

    private fun intro(step: Int = 0) {
        introShowing = true
        val upgrade = store.upgradeNotice
        val text = if (upgrade) "خواب شبانه به طرح روزانه تبدیل شد. برنامه‌های منتخب قبلی در طرحی خاموش هستند. ساعت‌ها را بررسی و سپس طرح را روشن کن. اگر قبلاً توقف موقت داشتی، محافظت کلی خاموش مانده است. سخت‌گیری قبلی را می‌توانی در طرح تغییر بدهی."
        else if (step == 0) "برای گوشی یا برنامه‌ها یک طرح بساز. روزها و ساعت‌ها به وقت تهران هستند. سخت‌کردن قوانین همان لحظه اعمال می‌شود؛ شل‌کردنشان یک درخواست ثبت می‌کند که بعد از $LOOSENING_DELAY_HOURS ساعت و در اولین فرصت خارج از گارد یا اجرای طرح اعمال می‌شود، و تا آن موقع می‌توانی لغوش کنی.".fa()
        else "تایمر یک‌باره مستقل از طرح‌هاست و لغو نمی‌شود. برای اجرای محدودیت‌ها دسترسی‌پذیری را در تنظیمات بررسی کن."
        val artWrap = column().apply {
            gravity = Gravity.CENTER
            setPadding(dp(Space.LG), dp(Space.MD), dp(Space.LG), dp(Space.XS))
            addView(artBadge(if (step == 0) R.drawable.pixel_plan else R.drawable.pixel_timer, 76))
        }
        dialog().setTitle(if (upgrade) "طرح‌های قبلی" else "هایپر فوکوس")
            .setView(artWrap)
            .setMessage(text).setCancelable(false)
            .setPositiveButton(if (upgrade || step == 1) "متوجه شدم" else "بعدی") { _, _ ->
                if (!upgrade && step == 0) intro(1) else change { store.acknowledgeIntro() }
            }.show()
    }

    @Deprecated("Legacy Android")
    public override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CALL_ROLE) {
            GuardRuntime.endSelfSystemDialog()
            if (resumed) {
                handleCallRoleReturn()
            } else {
                // Activity may be returning after recreation before onResume/buildShell has run.
                pendingCallRoleCheck = true
            }
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        GuardRuntime.endSelfSystemDialog()
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            REQ_NOTIF_PERM -> if (resumed) {
                render()
                showSnackbar(if (granted) "مجوز اعلان‌ها فعال شد." else "مجوز اعلان‌ها داده نشد.")
            }
            REQ_CONTACTS_PERM -> if (resumed) {
                showSnackbar(if (granted) "مجوز مخاطبین فعال شد." else "مجوز مخاطبین داده نشد.")
            }
        }
    }

    private fun handleCallRoleReturn() {
        val roles = getSystemService(RoleManager::class.java)
        if (roles?.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) == true) {
            applyRejectCallsAfterRole()
        } else {
            showSnackbar("نقش مدیریت تماس داده نشد؛ رد تماس روشن نشد.")
        }
    }

    companion object {
        private val EASE_OUT = PathInterpolator(0.2f, 0f, 0f, 1f)

        /** Request code for runtime notification permission (Android 13+). */
        const val REQ_NOTIF_PERM = 22

        /** Request code for optional contacts permission used with call screening. */
        const val REQ_CONTACTS_PERM = 23

        /** Request code for the call-screening role request (see SettingsScreen). */
        const val REQ_CALL_ROLE = 24
    }
}
