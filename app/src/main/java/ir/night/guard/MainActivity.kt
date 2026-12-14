// Hyper Focus 0.3.7 — MainActivity.kt (UI batch, part 2/5 — merged with the editor). UNCOMPILED.
// Base = part 1 (shell once per theme, change(note,onDone,work), backInterceptor, dangerDialog).
// Added from the editor draft:
//  - editorDraft state, openEditor(), saveEditor(), requestEditorExit(), closeEditor()
//  - back goes through backInterceptor (navigateBack unchanged)
//  - rotation: draft saved/restored by hand (EditorDraft.writeTo / restoreDraft)
//  - select() inert while editing; bottom bar becomes "انصراف | ذخیره طرح"
//  - tick never rebuilds the form while editing
//  - ime() added to the insets
// Screens home(s)/timer(s)/settings(s) come in parts 3-5; home must call openEditor(plan or null).
package ir.night.guard

import android.animation.ValueAnimator
import android.app.*
import android.content.Intent
import android.os.*
import android.view.*
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.*
import android.window.OnBackInvokedDispatcher

class MainActivity : Activity() {
    val controller by lazy { GuardRuntime.coordinator(this) }
    val store get() = controller.store
    lateinit var palette: PixelTheme
    lateinit var body: LinearLayout
    private var scroll: ScrollView? = null
    private var tabBar: LinearLayout? = null
    private var shellLight: Boolean? = null
    private val handler = Handler(Looper.getMainLooper())
    private val tabTitles = listOf("طرح‌ها", "تایمر", "تنظیمات")
    private var tab = 0
    private var busy = false
    private var introShowing = false
    private var resumed = false
    var timerDraft = "۲۵"
    var countdown: TextView? = null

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

    private val tick = Runnable {
        val s = controller.snapshot()
        val unchanged = s.nextBoundary == boundary && s.timerActive == timerWasActive
        when {
            // Editing: never rebuild the form (keyboard, focus, unsaved draft stay put).
            editorDraft != null -> schedule(s)
            // Running timer on screen: update only the countdown text.
            s.timerActive && countdown != null && unchanged -> {
                countdown?.text = countdownText(s)
                schedule(s)
            }
            // User is typing and nothing relevant changed: keep the view (and keyboard/focus).
            unchanged && currentFocus is EditText -> schedule(s)
            else -> render()
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        tab = state?.getInt("tab") ?: 0
        timerDraft = state?.getString("timerDraft") ?: timerDraft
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
        resumed = true
        render()
        if (store.needsIntro && !introShowing) intro()
        GuardRuntime.runPolicySafe(this, "resume") { controller.reconcile("resume", true) }
    }

    override fun onPause() {
        resumed = false
        handler.removeCallbacks(tick)
        super.onPause()
    }

    override fun onDestroy() {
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

    private fun requestEditorExit() {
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
            body.announceForAccessibility(issues.first())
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

    /** Built once per theme. render() only swaps the content of [body]. */
    private fun buildShell() {
        val root = column().apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(palette.background)
            setOnApplyWindowInsetsListener { v, insets ->
                // ime() keeps the editor's bottom bar above the keyboard. If HyperOS doubles the
                // bottom padding, drop ime() here and use adjustResize instead.
                val bars = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                else insets.systemWindowInsets
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(if (palette.light) mask else 0, mask)
        }
        body = column().apply { setPadding(dp(16), dp(18), dp(16), dp(16)) }
        val sv = ScrollView(this).apply { addView(body) }
        scroll = sv
        root.addView(sv, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(View(this).apply { setBackgroundColor(palette.border) }, LinearLayout.LayoutParams(-1, dp(1)))
        val bar = row().apply {
            setBackgroundColor(palette.surface)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        tabBar = bar
        root.addView(bar)
        setContentView(root)
        root.requestApplyInsets()
        shellLight = palette.light
    }

    /** Bottom bar: tabs normally, "انصراف | ذخیره طرح" while the editor is open. */
    private fun updateTabs() {
        val bar = tabBar ?: return
        bar.removeAllViews()
        fun lp() = LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4); marginEnd = dp(4) }
        val draft = editorDraft
        if (draft != null) {
            bar.addView(action2("انصراف") { requestEditorExit() }, lp())
            bar.addView(action("ذخیره طرح", true) { saveEditor(draft) }, lp())
            return
        }
        tabTitles.forEachIndexed { index, title ->
            bar.addView(tabItem(title, tab == index) { select(index) }, lp())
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
        body.animate().cancel()
        body.alpha = 1f
        body.translationY = 0f
        body.removeAllViews()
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
        val motion = when {
            store.reducedMotion || !ValueAnimator.areAnimatorsEnabled() -> MotionTier.OFF
            getSystemService(ActivityManager::class.java)?.isLowRamDevice == true -> MotionTier.LITE
            else -> MotionTier.FULL
        }
        if (transition && motion != MotionTier.OFF) {
            body.alpha = .65f
            if (motion == MotionTier.FULL) body.translationY = dp(8).toFloat()
            body.animate().alpha(1f).translationY(0f).setDuration(160).start()
        }
        if (transition) {
            // Move TalkBack focus to the new page's heading (no-op when TalkBack is off).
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
     * Runs [work] on the policy executor (it may wait behind effectsLock, never on the UI thread).
     * If [work] returns a [ChangeOutcome] (savePlan/deletePlan/updateSettings), the user is told
     * whether it was applied, filed as a request, or split (PARTIAL; give a [note] to say which
     * part is which). Any other return value is ignored.
     * [onDone] runs on the UI thread after success, before the re-render
     * (e.g. close the editor). On failure the exception message is shown and [onDone] is NOT called.
     */
    fun change(
        note: ChangeNote? = null,
        onDone: (ChangeOutcome?) -> Unit = {},
        work: () -> Any?
    ) {
        if (busy) {
            alert("ثبت تغییر قبلی در حال انجام است. دوباره تلاش کن.")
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
        change {
            if (!controller.cancelPending(request.id)) {
                throw IllegalStateException("این درخواست دیگر در انتظار نیست.")
            }
        }
    }

    fun safeStart(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure { alert("این گزینه روی گوشی در دسترس نیست.") }
    }

    fun dialog() = AlertDialog.Builder(this, if (palette.light)
        android.R.style.Theme_Material_Light_Dialog_Alert else android.R.style.Theme_Material_Dialog_Alert)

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
        dialog().setTitle(if (upgrade) "طرح‌های قبلی" else "هایپر فوکوس")
            .setView(column().apply { addView(art(if (step == 0) R.drawable.pixel_plan else R.drawable.pixel_timer, 96)) })
            .setMessage(text).setCancelable(false)
            .setPositiveButton(if (upgrade || step == 1) "متوجه شدم" else "بعدی") { _, _ ->
                if (!upgrade && step == 0) intro(1) else change { store.acknowledgeIntro() }
            }.show()
    }
}
