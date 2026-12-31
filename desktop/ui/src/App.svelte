<script lang="ts">
  import { onMount } from 'svelte';
  import { backend } from './api';
  import Icon from './components/Icon.svelte';
  import PlanEditor from './components/PlanEditor.svelte';
  import type {
    BenchmarkReport,
    DesktopPolicyOverview,
    DiagnosticEntry,
    ExportFormat,
    OverlayExperimentResult,
    PendingChange,
    Plan,
    ProcessDiagnostics,
    ProtectionSettings,
    ThemeMode,
  } from './contracts/types';
  import {
    benchmarkStateLabel,
    computeWindowSpanMinutes,
    dismissReasonLabel,
    foregroundKindLabel,
    formatCountdown,
    formatCount,
    formatDaysSummary,
    formatDurationPersian,
    formatMb,
    formatMs,
    formatPercent,
    formatSignedCount,
    formatSignedMb,
    formatTehranClock,
    formatTehranDayAndClock,
    formatUptime,
    planStateLabel,
    planTypeLabel,
    targetStatusLabel,
    toPersianDigits,
  } from './lib/format';

  type SectionId = 'overview' | 'plans' | 'timer' | 'settings' | 'performance' | 'reports';

  let activeSection = $state<SectionId>('overview');
  let policy = $state<DesktopPolicyOverview | null>(null);
  let diag = $state<ProcessDiagnostics | null>(null);
  let benchmark = $state<BenchmarkReport | null>(null);
  let logs = $state<DiagnosticEntry[]>([]);
  let lastOverlay = $state<OverlayExperimentResult | null>(null);

  let loading = $state(true);
  let busyPolicy = $state(false);
  let busyOverlay = $state(false);
  let busyForeground = $state(false);
  let busyProbe = $state(false);
  let busyExport = $state<ExportFormat | null>(null);
  let benchmarkCycles = $state(50);
  let livePolling = $state(false);
  let copiedFeedback = $state(false);

  // Plan editor state
  let editorOpen = $state(false);
  let editingPlan = $state<Plan | null>(null);

  // One-shot timer form state
  let timerMinutes = $state(25);
  const TIMER_PRESETS = [15, 25, 45, 60, 90];

  // Settings form draft synced from policy
  let draftLockStart = $state('23:00');
  let draftLockEnd = $state('05:00');
  let draftMuteMessages = $state(false);

  // Smooth local clock tick for active timer / pending countdown display
  let nowTickMs = $state(Date.now());
  let policySyncedAtMs = $state(Date.now());

  // Browser-preview only overlay demonstration modal
  let previewOverlayOpen = $state(false);
  let previewOverlayCountdown = $state(5);
  let previewOverlayTimer: ReturnType<typeof setInterval> | null = null;

  let notice = $state<{ tone: 'info' | 'success' | 'warn' | 'error'; text: string } | null>(null);
  let liveInterval: ReturnType<typeof setInterval> | null = null;

  function showNotice(tone: 'info' | 'success' | 'warn' | 'error', text: string) {
    notice = { tone, text };
  }

  function applyPolicyState(next: DesktopPolicyOverview) {
    policy = next;
    policySyncedAtMs = Date.now();
    draftLockStart = next.settings.lockHoursStart;
    draftLockEnd = next.settings.lockHoursEnd;
    draftMuteMessages = next.settings.muteMessages;
  }

  $effect(() => {
    if (typeof document === 'undefined' || !policy) return;
    document.documentElement.dataset.theme = policy.ui.themeMode;
    document.documentElement.dataset.reducedMotion = policy.ui.reducedMotion ? 'true' : 'false';
  });

  async function refreshAll(silent = false) {
    try {
      const [p, d, b, l] = await Promise.all([
        backend.getPolicyState(),
        backend.getDiagnostics(),
        backend.getBenchmarkReport(),
        backend.getDiagnosticLogs(),
      ]);
      applyPolicyState(p);
      diag = d;
      benchmark = b;
      logs = l;
    } catch (err) {
      if (!silent) showNotice('error', `خطا در خواندن وضعیت برنامه: ${String(err)}`);
    } finally {
      loading = false;
    }
  }

  async function handleToggleMaster(nextEnabled: boolean) {
    if (!policy) return;
    busyPolicy = true;
    try {
      const prev: ProtectionSettings = { ...policy.settings };
      const next: ProtectionSettings = { ...prev, masterEnabled: nextEnabled };
      const res = await backend.updateSettings(next, prev);
      applyPolicyState(res.state);
      logs = await backend.getDiagnosticLogs();
      showNotice(res.outcome === 'APPLIED' ? 'success' : 'warn', res.messageFa);
    } catch (err) {
      showNotice('error', String(err instanceof Error ? err.message : err));
    } finally {
      busyPolicy = false;
    }
  }

  async function handleSaveSettings(e: SubmitEvent) {
    e.preventDefault();
    if (!policy) return;
    busyPolicy = true;
    try {
      const prev: ProtectionSettings = { ...policy.settings };
      const next: ProtectionSettings = {
        ...prev,
        lockHoursStart: draftLockStart,
        lockHoursEnd: draftLockEnd,
        muteMessages: draftMuteMessages,
      };
      const res = await backend.updateSettings(next, prev);
      applyPolicyState(res.state);
      logs = await backend.getDiagnosticLogs();
      showNotice(res.outcome === 'APPLIED' ? 'success' : 'warn', res.messageFa);
    } catch (err) {
      showNotice('error', String(err instanceof Error ? err.message : err));
    } finally {
      busyPolicy = false;
    }
  }

  async function handleSavePlan(plan: Plan, original: Plan | null) {
    busyPolicy = true;
    try {
      const res = await backend.savePlan(plan, original);
      applyPolicyState(res.state);
      logs = await backend.getDiagnosticLogs();
      editorOpen = false;
      editingPlan = null;
      showNotice(res.outcome === 'APPLIED' ? 'success' : 'warn', res.messageFa);
    } finally {
      busyPolicy = false;
    }
  }

  async function handleTogglePlanEnabled(plan: Plan) {
    busyPolicy = true;
    try {
      const updated: Plan = { ...plan, enabled: !plan.enabled };
      const res = await backend.savePlan(updated, plan);
      applyPolicyState(res.state);
      logs = await backend.getDiagnosticLogs();
      showNotice(res.outcome === 'APPLIED' ? 'success' : 'warn', res.messageFa);
    } catch (err) {
      showNotice('error', String(err instanceof Error ? err.message : err));
    } finally {
      busyPolicy = false;
    }
  }

  async function handleDeletePlan(plan: Plan) {
    busyPolicy = true;
    try {
      const res = await backend.deletePlan(plan);
      applyPolicyState(res.state);
      logs = await backend.getDiagnosticLogs();
      showNotice(res.outcome === 'APPLIED' ? 'success' : 'warn', res.messageFa);
    } catch (err) {
      showNotice('error', String(err instanceof Error ? err.message : err));
    } finally {
      busyPolicy = false;
    }
  }

  async function handleCancelPending(id: string) {
    busyPolicy = true;
    try {
      const res = await backend.cancelPendingChange(id);
      applyPolicyState(res.state);
      logs = await backend.getDiagnosticLogs();
      showNotice('success', res.messageFa);
    } catch (err) {
      showNotice('error', String(err instanceof Error ? err.message : err));
    } finally {
      busyPolicy = false;
    }
  }

  async function handleStartTimer() {
    busyPolicy = true;
    try {
      const mins = Math.round(Number(timerMinutes));
      const res = await backend.startOneShotTimer(mins);
      applyPolicyState(res.state);
      logs = await backend.getDiagnosticLogs();
      showNotice('success', res.messageFa);
    } catch (err) {
      showNotice('error', String(err instanceof Error ? err.message : err));
    } finally {
      busyPolicy = false;
    }
  }

  async function handleUiPreferences(themeMode: ThemeMode, reducedMotion: boolean) {
    try {
      const updated = await backend.setUiPreferences(themeMode, reducedMotion);
      applyPolicyState(updated);
    } catch (err) {
      showNotice('error', `ذخیره ترجیحات ظاهری ناموفق بود: ${String(err)}`);
    }
  }

  async function handleToggleAutostart(enabled: boolean) {
    busyPolicy = true;
    try {
      const updated = await backend.setAutostart(enabled);
      applyPolicyState(updated);
      showNotice(
        'success',
        enabled
          ? 'اجرای خودکار هنگام ورود به ویندوز فعال شد.'
          : 'اجرای خودکار هنگام ورود به ویندوز خاموش شد.',
      );
      logs = await backend.getDiagnosticLogs();
    } catch (err) {
      showNotice('error', String(err instanceof Error ? err.message : err));
    } finally {
      busyPolicy = false;
    }
  }

  async function handleToggleBrowserBridge(enabled: boolean) {
    busyPolicy = true;
    try {
      const updated = await backend.setBrowserBridge(enabled);
      applyPolicyState(updated);
      showNotice(
        'success',
        enabled
          ? 'پل محلی افزونه مرورگر (127.0.0.1:47921) فعال شد.'
          : 'پل محلی افزونه مرورگر خاموش شد.',
      );
      logs = await backend.getDiagnosticLogs();
    } catch (err) {
      showNotice('error', String(err instanceof Error ? err.message : err));
    } finally {
      busyPolicy = false;
    }
  }

  async function handleExportPolicyBundle() {
    busyPolicy = true;
    try {
      const res = await backend.exportPolicyBundle();
      applyPolicyState(res.state);
      showNotice(res.completed ? 'success' : 'info', res.messageFa);
      logs = await backend.getDiagnosticLogs();
    } catch (err) {
      showNotice('error', String(err instanceof Error ? err.message : err));
    } finally {
      busyPolicy = false;
    }
  }

  async function handleImportPolicyBundle() {
    busyPolicy = true;
    try {
      const res = await backend.importPolicyBundle();
      applyPolicyState(res.state);
      showNotice(res.completed ? 'success' : 'info', res.messageFa);
      logs = await backend.getDiagnosticLogs();
    } catch (err) {
      showNotice('error', String(err instanceof Error ? err.message : err));
    } finally {
      busyPolicy = false;
    }
  }

  async function handleQuickFocus(minutes: number) {
    busyPolicy = true;
    try {
      const res = await backend.startOneShotTimer(minutes);
      applyPolicyState(res.state);
      showNotice('success', res.messageFa);
      logs = await backend.getDiagnosticLogs();
    } catch (err) {
      showNotice('error', String(err instanceof Error ? err.message : err));
    } finally {
      busyPolicy = false;
    }
  }

  let analyticsMaxMinutes = $derived(
    Math.max(30, ...(policy?.analytics.last7Days.map((d) => d.focusMinutes) ?? [0])),
  );

  function openNewPlanEditor() {
    editingPlan = null;
    editorOpen = true;
    activeSection = 'plans';
  }

  function openEditPlanEditor(plan: Plan) {
    editingPlan = plan;
    editorOpen = true;
    activeSection = 'plans';
  }

  // ---------------- Diagnostics & Win32 PoC Handlers ----------------

  async function handleMemoryProbe() {
    busyProbe = true;
    try {
      diag = await backend.runMemoryProbe();
      logs = await backend.getDiagnosticLogs();
      showNotice('success', 'نمونه‌برداری حافظه و وضعیت پردازش‌های WebView2 ثبت شد.');
    } catch (err) {
      showNotice('error', `خطا در نمونه‌برداری حافظه: ${String(err)}`);
    } finally {
      busyProbe = false;
    }
  }

  async function handleToggleForeground() {
    if (!diag) return;
    busyForeground = true;
    try {
      const next = !diag.foregroundMonitoringEnabled;
      await backend.setForegroundMonitoring(next);
      await refreshAll(true);
      showNotice(
        'info',
        next
          ? 'پایش رویدادمحور برنامه فعال روشن شد (بدون خواندن عنوان پنجره یا محتوا).'
          : 'پایش برنامه فعال خاموش شد.',
      );
    } catch (err) {
      showNotice('error', `تغییر وضعیت پایش برنامه فعال ناموفق بود: ${String(err)}`);
    } finally {
      busyForeground = false;
    }
  }

  function openPreviewOverlay() {
    previewOverlayOpen = true;
    previewOverlayCountdown = 5;
    if (previewOverlayTimer) clearInterval(previewOverlayTimer);
    previewOverlayTimer = setInterval(() => {
      previewOverlayCountdown -= 1;
      if (previewOverlayCountdown <= 0) closePreviewOverlay();
    }, 1000);
  }

  function closePreviewOverlay() {
    previewOverlayOpen = false;
    if (previewOverlayTimer) {
      clearInterval(previewOverlayTimer);
      previewOverlayTimer = null;
    }
  }

  async function handleTriggerOverlay() {
    busyOverlay = true;
    try {
      if (backend.isPreviewMock) openPreviewOverlay();
      const res = await backend.triggerFocusOverlay();
      lastOverlay = res;
      await refreshAll(true);
      showNotice(
        'success',
        `صفحه تمرکز بومی روی ${toPersianDigits(res.monitorCount)} مانیتور اجرا شد (${formatMs(res.firstPaintMs)}).`,
      );
    } catch (err) {
      showNotice('error', `اجرای صفحه تمرکز بومی ناموفق بود: ${String(err)}`);
    } finally {
      busyOverlay = false;
    }
  }

  async function handleStartBenchmark() {
    try {
      benchmark = await backend.startBenchmark(benchmarkCycles);
      livePolling = true;
      showNotice(
        'info',
        `آزمایش ${toPersianDigits(benchmarkCycles)} مرحله‌ای باز و بسته شدن داشبورد آغاز شد.`,
      );
    } catch (err) {
      showNotice('error', `شروع آزمایش چرخه‌ای ناموفق بود: ${String(err)}`);
    }
  }

  async function handleCancelBenchmark() {
    try {
      benchmark = await backend.cancelBenchmark();
      showNotice('warn', 'درخواست لغو آزمایش ثبت شد.');
    } catch (err) {
      showNotice('error', `لغو آزمایش ناموفق بود: ${String(err)}`);
    }
  }

  async function handleExport(format: ExportFormat) {
    busyExport = format;
    try {
      const res = await backend.exportReport(format);
      logs = await backend.getDiagnosticLogs();
      if (res.saved) {
        showNotice(
          'success',
          `گزارش ${format.toUpperCase()} با دیالوگ ایزوله ذخیره شد (${res.fileName ?? ''}).`,
        );
      } else {
        showNotice('info', 'ذخیره گزارش توسط کاربر لغو شد.');
      }
    } catch (err) {
      showNotice('error', `ذخیره گزارش ناموفق بود: ${String(err)}`);
    } finally {
      busyExport = null;
    }
  }

  async function handleCopyDiagnostics() {
    try {
      const text = await backend.buildClipboardSummary();
      if (navigator.clipboard?.writeText) await navigator.clipboard.writeText(text);
      copiedFeedback = true;
      showNotice('success', 'اطلاعات عیب‌یابی (بدون اطلاعات حساس) در کلیپ‌بورد کپی شد.');
      setTimeout(() => {
        copiedFeedback = false;
      }, 2200);
    } catch (err) {
      showNotice('error', `کپی اطلاعات عیب‌یابی ناموفق بود: ${String(err)}`);
    }
  }

  function handleWindowKeydown(event: KeyboardEvent) {
    if (event.key === 'Escape' && previewOverlayOpen) closePreviewOverlay();
  }

  $effect(() => {
    if (liveInterval) {
      clearInterval(liveInterval);
      liveInterval = null;
    }
    if (livePolling) {
      liveInterval = setInterval(() => {
        void refreshAll(true);
      }, 2000);
    }
    return () => {
      if (liveInterval) {
        clearInterval(liveInterval);
        liveInterval = null;
      }
    };
  });

  // Live 1-second visual ticker ONLY while a countdown is active on screen.
  $effect(() => {
    const needsTick =
      Boolean(policy?.snapshot.timerActive) || Boolean(policy && policy.snapshot.pending.length > 0);
    if (!needsTick) return;
    nowTickMs = Date.now();
    const id = setInterval(() => {
      nowTickMs = Date.now();
      if (policy?.snapshot.timerActive) {
        const elapsedSinceSync = nowTickMs - policySyncedAtMs;
        if (elapsedSinceSync >= policy.snapshot.timerRemainingMs + 500) {
          void backend.reconcilePolicy().then(applyPolicyState);
        }
      }
    }, 1000);
    return () => clearInterval(id);
  });

  onMount(() => {
    void refreshAll();
    const unlisteners: Array<() => void> = [];

    void backend
      .onPolicyUpdated((state) => {
        applyPolicyState(state);
      })
      .then((fn) => unlisteners.push(fn));

    void backend
      .onForegroundChanged((info) => {
        if (diag) diag = { ...diag, currentForeground: info };
      })
      .then((fn) => unlisteners.push(fn));

    void backend
      .onOverlayFinished((res) => {
        lastOverlay = res;
        void refreshAll(true);
      })
      .then((fn) => unlisteners.push(fn));

    void backend
      .onBenchmarkUpdated((rep) => {
        benchmark = rep;
        void refreshAll(true);
      })
      .then((fn) => unlisteners.push(fn));

    void backend
      .onFocusSection((section) => {
        const mapped = section === 'status' ? 'overview' : section;
        if (
          mapped === 'overview' ||
          mapped === 'plans' ||
          mapped === 'timer' ||
          mapped === 'settings' ||
          mapped === 'performance' ||
          mapped === 'reports'
        ) {
          activeSection = mapped;
        }
      })
      .then((fn) => unlisteners.push(fn));

    return () => {
      for (const fn of unlisteners) fn();
      if (previewOverlayTimer) clearInterval(previewOverlayTimer);
      if (liveInterval) clearInterval(liveInterval);
    };
  });

  let liveTimerRemainingMs = $derived.by(() => {
    if (!policy?.snapshot.timerActive) return 0;
    const elapsed = Math.max(0, nowTickMs - policySyncedAtMs);
    return Math.max(0, policy.snapshot.timerRemainingMs - elapsed);
  });

  let timerProgressPct = $derived.by(() => {
    if (!policy || !policy.snapshot.timerActive || policy.timerDurationMs <= 0) return 0;
    const done = policy.timerDurationMs - liveTimerRemainingMs;
    return Math.max(0, Math.min(100, Math.round((done / policy.timerDurationMs) * 100)));
  });

  function pendingRemainingMs(item: PendingChange): number {
    return Math.max(0, item.deadline.dueWall - nowTickMs);
  }

  function pendingDescription(item: PendingChange): string {
    if (item.kind === 'plan') {
      if (item.target === null) return `حذف طرح «${item.base.name}»`;
      if (item.base.enabled && !item.target.enabled) return `خاموش کردن طرح «${item.base.name}»`;
      return `کاهش سخت‌گیری طرح «${item.base.name}»`;
    }
    if (item.base.masterEnabled && !item.target.masterEnabled) {
      return 'خاموش کردن محافظت اصلی';
    }
    return 'کاهش سخت‌گیری تنظیمات محافظت';
  }

  let benchmarkRunning = $derived(benchmark?.state === 'running');
  let benchmarkProgressPct = $derived(
    benchmark && benchmark.plannedCycles > 0
      ? Math.min(100, Math.round((benchmark.completedCycles / benchmark.plannedCycles) * 100))
      : 0,
  );
  let hostSharePct = $derived.by(() => {
    const h = diag?.hostMemory.privateWorkingSetBytes ?? 0;
    const w = diag?.webview2Memory.privateWorkingSetBytes ?? 0;
    if (h + w <= 0) return 100;
    return Math.round((h / (h + w)) * 100);
  });

  let draftLockSpan = $derived(computeWindowSpanMinutes(draftLockStart, draftLockEnd));

  const NAV_ITEMS: Array<{ id: SectionId; label: string; icon: import('./components/Icon.svelte').IconName }> = [
    { id: 'overview', label: 'نمای کلی', icon: 'status' },
    { id: 'plans', label: 'طرح‌های تمرکز', icon: 'plans' },
    { id: 'timer', label: 'تایمر تمرکز', icon: 'timer' },
    { id: 'settings', label: 'تنظیمات و ایمنی', icon: 'settings' },
    { id: 'performance', label: 'عملکرد و آزمایش‌ها', icon: 'performance' },
    { id: 'reports', label: 'گزارش‌ها و عیب‌یابی', icon: 'reports' },
  ];
</script>

<svelte:window onkeydown={handleWindowKeydown} />

<div class="shell">
  <aside class="sidebar" aria-label="ناوبری اصلی">
    <div class="brand">
      <div class="brand-icon-wrap">
        <img
          src="./assets/pixel_moon.png"
          alt="نشان هایپرفوکوس"
          class="pixel-art"
          width="32"
          height="32"
        />
      </div>
      <div class="brand-text">
        <h1>هایپرفوکوس</h1>
        <span class="version-tag">نسخه ۱.۰.۰</span>
      </div>
    </div>

    <nav class="nav-list">
      {#each NAV_ITEMS as item (item.id)}
        <button
          type="button"
          class="nav-item"
          class:active={activeSection === item.id}
          onclick={() => (activeSection = item.id)}
        >
          <Icon name={item.icon} size={17} />
          <span>{item.label}</span>
          {#if item.id === 'plans' && policy && policy.plans.length > 0}
            <span class="nav-pill tabular">{toPersianDigits(policy.plans.length)}</span>
          {:else if item.id === 'timer' && policy?.snapshot.timerActive}
            <span class="nav-pill pill-active tabular">فعال</span>
          {/if}
        </button>
      {/each}
    </nav>

    <div class="sidebar-footer">
      {#if backend.isPreviewMock}
        <div class="mode-badge mode-preview">
          <span class="dot dot-warn"></span>
          <span>پیش‌نمایش مرورگر</span>
        </div>
      {:else}
        <div class="mode-badge mode-native">
          <span class="dot dot-ok"></span>
          <span>موتور بومی Rust فعال</span>
        </div>
      {/if}

      <div class="mini-meta tabular">
        <div>
          <span>محافظت</span>
          <strong>
            {policy?.snapshot.timerActive
              ? 'تایمر فعال'
              : policy?.settings.masterEnabled
                ? 'روشن'
                : 'خاموش'}
          </strong>
        </div>
        <div>
          <span>طرح‌ها</span>
          <strong>{policy ? toPersianDigits(policy.plans.length) : '—'}</strong>
        </div>
        <div>
          <span>پردازش WebView2</span>
          <strong>{diag ? formatCount(diag.webview2ProcessCount) : '—'}</strong>
        </div>
      </div>
    </div>
  </aside>

  <main class="content">
    <header class="topbar">
      <div>
        <h2>
          {#if activeSection === 'overview'}
            نمای کلی محافظت و زمان‌بندی
          {:else if activeSection === 'plans'}
            طرح‌های تمرکز هفتگی
          {:else if activeSection === 'timer'}
            تایمر تمرکز یک‌باره
          {:else if activeSection === 'settings'}
            تنظیمات محافظت، ظاهر و ایمنی
          {:else if activeSection === 'performance'}
            عملکرد سیستم و آزمایش‌های بومی
          {:else}
            گزارش‌ها و عیب‌یابی
          {/if}
        </h2>
        <p class="subtitle">
          موتور مشترک اندروید و ویندوز (ساعت ایران <bdi dir="ltr">Asia/Tehran</bdi> · ذخیره‌سازی
          اتمیک <bdi dir="ltr">CRC32</bdi> · رهایی <bdi dir="ltr">WebView2</bdi> در حالت
          <bdi dir="ltr">Tray</bdi>)
        </p>
      </div>

      <div class="topbar-actions">
        {#if policy}
          <button
            type="button"
            class="btn btn-ghost"
            title={policy.ui.themeMode === 'dark' ? 'تغییر به تم روشن' : 'تغییر به تم تاریک'}
            onclick={() =>
              handleUiPreferences(
                policy?.ui.themeMode === 'dark' ? 'light' : 'dark',
                policy?.ui.reducedMotion ?? false,
              )}
          >
            <Icon name={policy.ui.themeMode === 'dark' ? 'sun' : 'moon'} size={15} />
            <span>{policy.ui.themeMode === 'dark' ? 'تم روشن' : 'تم تاریک'}</span>
          </button>
        {/if}
        <button type="button" class="btn btn-secondary" onclick={() => refreshAll()}>
          <Icon name="refresh" size={15} />
          <span>به‌روزرسانی</span>
        </button>
      </div>
    </header>

    {#if backend.isPreviewMock}
      <div class="banner banner-warn" role="status">
        <Icon name="warn" size={18} />
        <div>
          <strong>حالت پیش‌نمایش مرورگر (داده‌های نمایشی)</strong>
          <p>
            مدیریت طرح‌ها، تایمر و تم برای بررسی رابط کاربری در مرورگر شبیه‌سازی شده‌اند. ذخیره‌سازی
            دیسک، زمان‌بند بومی و آمار حافظه در نسخه واقعی ویندوز اجرا می‌شوند.
          </p>
        </div>
      </div>
    {/if}

    {#if policy?.snapshot.clockSuspect}
      <div class="banner banner-danger" role="alert">
        <Icon name="warn" size={18} />
        <div>
          <strong>ناهماهنگی ساعت سیستم شناسایی شد</strong>
          <p>
            به دلیل تغییر ناگهانی ساعت سیستم، تغییرات کاهشی به‌صورت ایمن قفل شده‌اند و پس از ۱ ساعت
            پایداری ساعت به‌طور خودکار آزاد می‌شوند.
          </p>
        </div>
      </div>
    {/if}

    {#if policy?.loadProblem}
      <div class="banner banner-warn" role="status">
        <Icon name="shield" size={18} />
        <div>
          <strong>گزارش بازیابی ذخیره‌سازی</strong>
          <p>{policy.loadProblem}</p>
        </div>
      </div>
    {/if}

    {#if notice}
      <div class={`toast toast-${notice.tone}`} role="status">
        <Icon name={notice.tone === 'error' || notice.tone === 'warn' ? 'warn' : 'check'} size={16} />
        <span>{notice.text}</span>
        <button
          type="button"
          class="toast-close"
          aria-label="بستن پیام"
          onclick={() => (notice = null)}
        >
          ×
        </button>
      </div>
    {/if}

    {#if loading || !policy || !diag}
      <section class="panel loading-box">در حال خواندن وضعیت موتور هایپرفوکوس...</section>
    {:else if activeSection === 'overview'}
      <section class="hero-strip">
        <div class="hero-main">
          <div class="art-frame">
            <img
              src={policy.snapshot.timerActive
                ? './assets/pixel_timer.png'
                : policy.settings.masterEnabled
                  ? './assets/pixel_lock.png'
                  : './assets/pixel_moon.png'}
              alt="وضعیت محافظت"
              class="pixel-art"
              width="48"
              height="48"
            />
          </div>
          <div>
            <div class="hero-title-row">
              <h3>
                {#if policy.snapshot.timerActive}
                  تایمر تمرکز یک‌باره فعال است
                {:else if policy.snapshot.activePlans.length > 0}
                  {toPersianDigits(policy.snapshot.activePlans.length)} طرح تمرکز در حال اجراست
                {:else if policy.snapshot.guardActive || policy.snapshot.lockHoursGuardActive}
                  در دوره گارد پیش از شروع تمرکز
                {:else if policy.settings.masterEnabled}
                  محافظت زمان‌بندی‌شده آماده است
                {:else}
                  محافظت زمان‌بندی‌شده خاموش است
                {/if}
              </h3>
              <span
                class="badge"
                class:badge-ok={policy.settings.masterEnabled || policy.snapshot.timerActive}
                class:badge-muted={!policy.settings.masterEnabled && !policy.snapshot.timerActive}
              >
                {policy.snapshot.strictEnabled ? 'حالت سخت‌گیر فعال' : 'حالت عادی'}
              </span>
            </div>
            <p class="muted">
              {#if policy.snapshot.timerActive}
                زمان باقی‌مانده:
                <strong class="tabular">{formatCountdown(liveTimerRemainingMs)}</strong>
              {:else if policy.snapshot.nextPlanStartEpochMs}
                برنامه بعدی:
                <strong>{policy.snapshot.nextPlanName}</strong> ·
                {formatTehranDayAndClock(policy.snapshot.nextPlanStartEpochMs)}
              {:else}
                برای شروع، محافظت اصلی را روشن کنید و یک طرح هفتگی بسازید یا تایمر فوری بزنید.
              {/if}
            </p>
          </div>
        </div>

        <div class="hero-controls">
          <button
            type="button"
            class="btn"
            class:btn-primary={!policy.settings.masterEnabled}
            class:btn-secondary={policy.settings.masterEnabled}
            disabled={busyPolicy || Boolean(policy.snapshot.settingsLockReasonFa)}
            onclick={() => handleToggleMaster(!policy?.settings.masterEnabled)}
          >
            <Icon name="shield" size={16} />
            <span>
              {policy.settings.masterEnabled ? 'درخواست خاموش کردن محافظت' : 'روشن کردن محافظت اصلی'}
            </span>
          </button>
          <button
            type="button"
            class="btn btn-primary"
            disabled={busyPolicy || policy.snapshot.timerActive}
            onclick={() => handleQuickFocus(15)}
          >
            <Icon name="lock" size={16} />
            <span>تمرکز فوری ۱۵ د</span>
          </button>
          <button
            type="button"
            class="btn btn-secondary"
            onclick={() => (activeSection = 'timer')}
          >
            <Icon name="timer" size={16} />
            <span>تایمر دلخواه</span>
          </button>
          <button type="button" class="btn btn-secondary" onclick={openNewPlanEditor}>
            <Icon name="plus" size={16} />
            <span>طرح جدید</span>
          </button>
        </div>
      </section>

      <section class="status-grid">
        <article class="panel panel-elevated">
          <div class="panel-head">
            <h3>وضعیت موتور و زمان‌بندی</h3>
            <span class="badge badge-accent">رویدادمحور · ۰٪ CPU بیکار</span>
          </div>
          <dl class="kv-list tabular">
            <div>
              <dt>مرز زمانی بعدی</dt>
              <dd>{formatTehranDayAndClock(policy.snapshot.nextBoundaryEpochMs)}</dd>
            </div>
            <div>
              <dt>ساعت‌های قفل روزانه</dt>
              <dd>
                {toPersianDigits(policy.settings.lockHoursStart)} تا
                {toPersianDigits(policy.settings.lockHoursEnd)}
              </dd>
            </div>
            <div>
              <dt>تعداد طرح‌های فعال</dt>
              <dd>
                {toPersianDigits(policy.plans.filter((p) => p.enabled).length)} از
                {toPersianDigits(policy.plans.length)} طرح
              </dd>
            </div>
            <div>
              <dt>درخواست‌های در صف ۶ ساعته</dt>
              <dd>{toPersianDigits(policy.snapshot.pending.length)}</dd>
            </div>
            <div>
              <dt>سلامت ساعت سیستم</dt>
              <dd>{policy.snapshot.clockSuspect ? 'مشکوک (قفل ایمن)' : 'هماهنگ و سالم'}</dd>
            </div>
          </dl>
        </article>

        <article class="panel">
          <div class="panel-head">
            <h3>ذخیره‌سازی محلی و منابع میزبان</h3>
            <span class="badge badge-ok">آفلاین · CRC32</span>
          </div>
          <dl class="kv-list tabular">
            <div>
              <dt>مسیر امن داده محلی</dt>
              <dd><code class="ltr-inline" dir="ltr">{policy.storageDirLabel}</code></dd>
            </div>
            <div>
              <dt>حافظه پروسه میزبان Rust</dt>
              <dd>{formatMb(diag.hostMemory.privateWorkingSetBytes)}</dd>
            </div>
            <div>
              <dt>حافظه پردازش‌های WebView2</dt>
              <dd>{formatMb(diag.webview2Memory.privateWorkingSetBytes)}</dd>
            </div>
            <div>
              <dt>مصرف CPU بیکار در حالت Tray</dt>
              <dd>{formatPercent(diag.idleTrayCpuPercent)}</dd>
            </div>
            <div>
              <dt>مدت اجرای موتور پس‌زمینه</dt>
              <dd>{formatUptime(diag.uptimeMs)}</dd>
            </div>
          </dl>
        </article>
      </section>

      <section class="panel">
        <div class="panel-head">
          <h3>وضعیت اجرای واقعی سخت‌گیر (Win32 Enforcement)</h3>
          <span
            class="badge"
            class:badge-danger={policy.enforcement.strictLockActive}
            class:badge-warn={policy.enforcement.activeMode === 'app_block'}
            class:badge-ok={policy.enforcement.enforcementHookActive && !policy.enforcement.strictLockActive}
          >
            {#if policy.enforcement.strictLockActive}
              قفل تمام‌صفحه سخت‌گیر فعال
            {:else if policy.enforcement.activeMode === 'app_block'}
              مسدودسازی برنامه‌های منتخب فعال
            {:else}
              هوک‌های بومی آماده اجرا
            {/if}
          </span>
        </div>
        <dl class="kv-list tabular">
          <div>
            <dt>هوک رویدادمحور پنجره فعال (<bdi dir="ltr" class="ltr-paren">SetWinEventHook</bdi>)</dt>
            <dd>{policy.enforcement.enforcementHookActive ? 'فعال و آماده' : 'غیرفعال'}</dd>
          </div>
          <div>
            <dt>
              شنودگر تغییر ساعت و Sleep
              <bdi dir="ltr" class="ltr-paren">(WM_TIMECHANGE / WM_POWERBROADCAST)</bdi>
            </dt>
            <dd>{policy.enforcement.systemEventsListening ? 'فعال' : 'غیرفعال'}</dd>
          </div>
          <div>
            <dt>تعداد تلاش‌های مسدودشده در این نشست</dt>
            <dd>
              {toPersianDigits(policy.enforcement.blockedAttemptsCount)}
              {#if policy.enforcement.lastBlockedApp}
                · آخرین مورد: <code class="ltr-inline" dir="ltr">{policy.enforcement.lastBlockedApp}</code>
              {/if}
            </dd>
          </div>
          <div>
            <dt>قفل خروج از سینی سیستم حین تمرکز سخت‌گیر</dt>
            <dd>{policy.enforcement.trayExitLocked ? 'قفل فعال است' : 'آماده (قفل هنگام جلسه سخت‌گیر)'}</dd>
          </div>
          <div>
            <dt>اجرای خودکار هنگام ورود به ویندوز (<bdi dir="ltr" class="ltr-paren">Startup .lnk</bdi>)</dt>
            <dd>{policy.enforcement.autoStartEnabled ? 'فعال (--background)' : 'غیرفعال'}</dd>
          </div>
          <div>
            <dt>پل محلی افزونه مرورگر (<bdi dir="ltr" class="ltr-paren">127.0.0.1:{policy.enforcement.browserBridgePort}</bdi>)</dt>
            <dd>
              {#if !policy.enforcement.browserBridgeEnabled}
                خاموش
              {:else if policy.enforcement.browserBridgeConnected}
                متصل به افزونه مرورگر
              {:else}
                روشن · در انتظار افزونه MV3
              {/if}
              {#if policy.enforcement.activeBlockedDomains.length > 0}
                · {toPersianDigits(policy.enforcement.activeBlockedDomains.length)} دامنه مسدود
              {/if}
            </dd>
          </div>
        </dl>
        <div class="action-row">
          <button
            type="button"
            class="btn btn-primary"
            disabled={busyOverlay}
            onclick={handleTriggerOverlay}
          >
            <Icon name="overlay" size={16} />
            <span>{busyOverlay ? 'در حال نمایش...' : 'آزمایش ۵ ثانیه‌ای صفحه تمرکز'}</span>
          </button>
          <button
            type="button"
            class="btn btn-secondary"
            onclick={() => (activeSection = 'performance')}
          >
            <Icon name="performance" size={16} />
            <span>مشاهده معیارهای عملکرد و بنچمارک</span>
          </button>
        </div>
      </section>

      <section class="panel panel-elevated">
        <div class="panel-head">
          <h3>آمار تمرکز و پیشرفت (۱۰۰٪ محلی)</h3>
          <span class="badge badge-accent tabular">
            پیاپی: {toPersianDigits(policy.analytics.currentStreakDays)} روز (رکورد:
            {toPersianDigits(policy.analytics.bestStreakDays)})
          </span>
        </div>
        <div class="analytics-grid tabular">
          <div class="kpi-tile">
            <span class="kpi-label">تمرکز امروز</span>
            <strong class="kpi-value">
              {toPersianDigits(policy.analytics.todayFocusMinutes)} دقیقه
            </strong>
          </div>
          <div class="kpi-tile">
            <span class="kpi-label">کل دقایق تمرکز</span>
            <strong class="kpi-value">
              {toPersianDigits(policy.analytics.totalFocusMinutes)} دقیقه
            </strong>
          </div>
          <div class="kpi-tile">
            <span class="kpi-label">جلسات تکمیل‌شده</span>
            <strong class="kpi-value">
              {toPersianDigits(policy.analytics.totalCompletedSessions)}
            </strong>
          </div>
          <div class="kpi-tile">
            <span class="kpi-label">حواس‌پرتی مسدودشده</span>
            <strong class="kpi-value">
              {toPersianDigits(policy.analytics.totalBlockedAttempts)}
            </strong>
          </div>
        </div>
        <div class="chart-bars" role="img" aria-label="نمودار دقایق تمرکز ۷ روز اخیر">
          {#each policy.analytics.last7Days as bucket (bucket.date)}
            {@const pct = Math.round((bucket.focusMinutes / analyticsMaxMinutes) * 100)}
            <div class="bar-col">
              <span class="bar-num tabular">{toPersianDigits(bucket.focusMinutes)}</span>
              <div class="bar-track">
                <div class="bar-fill" style:height={`${Math.max(bucket.focusMinutes > 0 ? 10 : 0, pct)}%`}></div>
              </div>
              <span class="bar-date tabular" dir="ltr">{bucket.date.slice(5)}</span>
            </div>
          {/each}
        </div>
      </section>
    {:else if activeSection === 'plans'}
      <section class="section-bar">
        <div>
          <p class="muted">
            طرح‌های هفتگی با پشتیبانی از عبور از نیمه‌شب، هم‌پوشانی چند طرح، گارد دست‌کم ۳۰ دقیقه
            برای طرح‌های سخت‌گیر و تأخیر ۶ ساعته در کاهش سخت‌گیری.
          </p>
        </div>
        <button
          type="button"
          class="btn btn-primary"
          disabled={policy.snapshot.timerActive || policy.snapshot.tamperLocked}
          onclick={openNewPlanEditor}
        >
          <Icon name="plus" size={16} />
          <span>ساخت طرح جدید</span>
        </button>
      </section>

      {#if policy.snapshot.pending.length > 0}
        <section class="panel pending-panel">
          <div class="panel-head">
            <h3>درخواست‌های در انتظار (تأخیر ۶ ساعته)</h3>
            <span class="badge badge-warn">
              {toPersianDigits(policy.snapshot.pending.length)} مورد در صف
            </span>
          </div>
          <div class="pending-list">
            {#each policy.snapshot.pending as req (req.id)}
              <div class="pending-item">
                <div>
                  <strong>{pendingDescription(req)}</strong>
                  <p class="muted tabular">
                    زمان اعمال تقریبی: {formatTehranDayAndClock(req.deadline.dueWall)} · باقی‌مانده:
                    <strong>{formatCountdown(pendingRemainingMs(req))}</strong>
                  </p>
                </div>
                <button
                  type="button"
                  class="btn btn-secondary"
                  disabled={busyPolicy}
                  onclick={() => handleCancelPending(req.id)}
                >
                  لغو درخواست
                </button>
              </div>
            {/each}
          </div>
        </section>
      {/if}

      {#if editorOpen}
        <PlanEditor
          initialPlan={editingPlan}
          busy={busyPolicy}
          onSave={handleSavePlan}
          onCancel={() => {
            editorOpen = false;
            editingPlan = null;
          }}
        />
      {/if}

      {#if policy.plans.length === 0}
        <section class="panel empty-panel">
          <img
            src="./assets/pixel_plan.png"
            alt="طرح تمرکز"
            class="pixel-art"
            width="44"
            height="44"
          />
          <h3>هنوز طرحی تعریف نشده است</h3>
          <p class="muted">
            یک طرح تمرکز شبانه یا کاری بسازید تا زمان‌بند آفلاین هایپرفوکوس به‌صورت خودکار آن را
            پیگیری کند.
          </p>
          <button type="button" class="btn btn-primary" onclick={openNewPlanEditor}>
            <Icon name="plus" size={16} />
            <span>ایجاد نخستین طرح</span>
          </button>
        </section>
      {:else}
        <section class="plans-list">
          {#each policy.plans as plan (plan.id)}
            {@const pState = policy.snapshot.planStates[plan.id] ?? 'OFF'}
            {@const lockReason = policy.planEditLockReasons[plan.id] ?? null}
            {@const span = computeWindowSpanMinutes(plan.startTime, plan.endTime)}
            <article class="panel plan-card">
              <div class="plan-top">
                <div class="plan-title-group">
                  <span
                    class="badge"
                    class:badge-ok={pState === 'ACTIVE'}
                    class:badge-warn={pState === 'GUARD'}
                    class:badge-accent={pState === 'SCHEDULED'}
                    class:badge-muted={pState === 'OFF'}
                  >
                    {planStateLabel(pState)}
                  </span>
                  <h3>{plan.name}</h3>
                  {#if plan.strict}
                    <span class="badge badge-warn">
                      <Icon name="lock" size={12} />
                      <span>سخت‌گیر · گارد {toPersianDigits(plan.guardMinutes)} د</span>
                    </span>
                  {:else}
                    <span class="badge badge-muted">عادی</span>
                  {/if}
                </div>

                <div class="plan-actions">
                  <button
                    type="button"
                    class="btn btn-ghost"
                    disabled={busyPolicy || Boolean(lockReason)}
                    onclick={() => handleTogglePlanEnabled(plan)}
                  >
                    {plan.enabled ? 'خاموش کردن' : 'روشن کردن'}
                  </button>
                  <button
                    type="button"
                    class="btn btn-secondary"
                    disabled={busyPolicy || Boolean(lockReason)}
                    onclick={() => openEditPlanEditor(plan)}
                  >
                    <Icon name="edit" size={14} />
                    <span>ویرایش</span>
                  </button>
                  <button
                    type="button"
                    class="btn btn-danger-outline"
                    disabled={busyPolicy || Boolean(lockReason)}
                    onclick={() => handleDeletePlan(plan)}
                  >
                    <Icon name="trash" size={14} />
                    <span>حذف</span>
                  </button>
                </div>
              </div>

              <div class="plan-meta tabular">
                <span>
                  <Icon name="clock" size={14} />
                  {toPersianDigits(plan.startTime)} تا {toPersianDigits(plan.endTime)}
                  {#if span?.overnight}
                    (شبانه)
                  {/if}
                </span>
                <span>{formatDaysSummary(plan.days)}</span>
                <span>{planTypeLabel(plan.type)}</span>
                {#if plan.packages.length > 0}
                  <span class="app-summary" dir="ltr">{plan.packages.join(', ')}</span>
                {/if}
                {#if plan.blockedDomains && plan.blockedDomains.length > 0}
                  <span class="domain-summary" dir="ltr">{plan.blockedDomains.join(', ')}</span>
                {/if}
              </div>

              {#if lockReason}
                <div class="lock-note">
                  <Icon name="lock" size={14} />
                  <span>{lockReason}</span>
                </div>
              {/if}
            </article>
          {/each}
        </section>
      {/if}
    {:else if activeSection === 'timer'}
      <section class="panel panel-elevated timer-panel">
        <div class="timer-header">
          <div class="art-frame">
            <img
              src="./assets/pixel_timer.png"
              alt="تایمر تمرکز"
              class="pixel-art"
              width="44"
              height="44"
            />
          </div>
          <div>
            <h3>تایمر تمرکز یک‌باره (ماندگار در برابر بستن و ری‌استارت)</h3>
            <p class="muted">
              مبتنی بر ساعت یکنوای <bdi dir="ltr">GetTickCount64</bdi>؛ تغییر دستی ساعت سیستم
              نمی‌تواند زمان تایمر را کوتاه کند.
            </p>
          </div>
        </div>

        {#if policy.snapshot.timerActive}
          <div class="timer-active-box">
            <div class="timer-clock tabular" dir="ltr">
              {formatCountdown(liveTimerRemainingMs)}
            </div>
            <p class="muted">
              زمان پایان:
              <strong>
                {formatTehranClock(policy.snapshot.nowEpochMs + policy.snapshot.timerRemainingMs)}
              </strong>
              · ویرایش طرح‌ها و شروع تایمر دوم تا پایان این جلسه قفل است.
            </p>
            <div class="progress-track">
              <div class="progress-fill" style:width={`${timerProgressPct}%`}></div>
            </div>
            <div class="action-row">
              <button
                type="button"
                class="btn btn-primary"
                disabled={busyOverlay}
                onclick={handleTriggerOverlay}
              >
                <Icon name="overlay" size={16} />
                <span>نمایش صفحه تمرکز بومی Win32</span>
              </button>
            </div>
          </div>
        {:else}
          <div class="timer-setup">
            <div class="preset-row">
              {#each TIMER_PRESETS as preset (preset)}
                <button
                  type="button"
                  class="preset-chip tabular"
                  class:active={timerMinutes === preset}
                  onclick={() => (timerMinutes = preset)}
                >
                  {toPersianDigits(preset)} دقیقه
                </button>
              {/each}
            </div>

            <div class="custom-timer-row">
              <label class="inline-field">
                <span>مدت دلخواه (۱ تا ۱۲۰ دقیقه)</span>
                <input
                  type="number"
                  min={1}
                  max={120}
                  bind:value={timerMinutes}
                  class="num-input tabular"
                />
              </label>
              <button
                type="button"
                class="btn btn-primary"
                disabled={busyPolicy}
                onclick={handleStartTimer}
              >
                <Icon name="timer" size={16} />
                <span>شروع تایمر {toPersianDigits(timerMinutes)} دقیقه‌ای</span>
              </button>
            </div>

            <p class="footnote">
              حالت سخت‌گیر نسخه ۱.۰.۰: با شروع تایمر یک‌باره، صفحه قفل تمام‌صفحه بومی Win32 بدون
              دکمه بستن، بدون Esc و بدون Alt+F4 فوراً روی تمام مانیتورها فعال می‌شود و تا پایان کامل
              زمان انتخابی باز می‌ماند.
            </p>
          </div>
        {/if}
      </section>
    {:else if activeSection === 'settings'}
      <section class="status-grid">
        <form class="panel panel-elevated" onsubmit={handleSaveSettings}>
          <div class="panel-head">
            <h3>تنظیمات محافظت و ساعت‌های قفل</h3>
            <span class="badge badge-accent">گارد ۳۰ دقیقه‌ای</span>
          </div>

          {#if policy.snapshot.settingsLockReasonFa}
            <div class="lock-note">
              <Icon name="lock" size={14} />
              <span>{policy.snapshot.settingsLockReasonFa}</span>
            </div>
          {/if}

          <div class="form-row-2">
            <label class="field-box">
              <span>شروع ساعت‌های قفل روزانه</span>
              <input type="time" bind:value={draftLockStart} dir="ltr" required />
            </label>
            <label class="field-box">
              <span>پایان ساعت‌های قفل روزانه</span>
              <input type="time" bind:value={draftLockEnd} dir="ltr" required />
            </label>
          </div>

          {#if draftLockSpan}
            <p class="muted">
              طول بازه قفل روزانه: <strong>{formatDurationPersian(draftLockSpan.minutes)}</strong>
              {#if draftLockSpan.overnight}
                (عبور از نیمه‌شب)
              {/if}
            </p>
          {/if}

          <label class="toggle-line">
            <input type="checkbox" bind:checked={draftMuteMessages} />
            <span>بی‌صدا کردن اعلان‌ها در بازه تمرکز (آماده‌سازی همگام‌سازی اندروید)</span>
          </label>

          <div class="action-row">
            <button
              type="submit"
              class="btn btn-primary"
              disabled={busyPolicy || Boolean(policy.snapshot.settingsLockReasonFa)}
            >
              <Icon name="check" size={15} />
              <span>ذخیره تنظیمات محافظت</span>
            </button>
          </div>
        </form>

        <article class="panel">
          <div class="panel-head">
            <h3>ظاهر، دسترسی‌پذیری و حریم خصوصی</h3>
            <span class="badge badge-ok">۱۰۰٪ آفلاین</span>
          </div>

          <div class="pref-block">
            <span class="pref-label">پوسته رنگ رابط کاربری</span>
            <div class="segmented-2">
              <button
                type="button"
                class="seg-opt"
                class:active={policy.ui.themeMode === 'dark'}
                onclick={() => handleUiPreferences('dark', policy?.ui.reducedMotion ?? false)}
              >
                <Icon name="moon" size={15} />
                <span>تاریک شبانه</span>
              </button>
              <button
                type="button"
                class="seg-opt"
                class:active={policy.ui.themeMode === 'light'}
                onclick={() => handleUiPreferences('light', policy?.ui.reducedMotion ?? false)}
              >
                <Icon name="sun" size={15} />
                <span>روشن روزانه</span>
              </button>
            </div>
          </div>

          <label class="toggle-line">
            <input
              type="checkbox"
              checked={policy.ui.reducedMotion}
              onchange={(e) =>
                handleUiPreferences(
                  policy?.ui.themeMode ?? 'dark',
                  (e.currentTarget as HTMLInputElement).checked,
                )}
            />
            <span>کاهش حرکت و انیمیشن‌ها (Reduced Motion)</span>
          </label>

          <label class="toggle-line">
            <input
              type="checkbox"
              checked={policy.enforcement.autoStartEnabled}
              disabled={busyPolicy ||
                (policy.enforcement.autoStartEnabled && policy.enforcement.autoStartLocked)}
              onchange={(e) =>
                handleToggleAutostart((e.currentTarget as HTMLInputElement).checked)}
            />
            <span>
              اجرای خودکار هنگام ورود به ویندوز (میانبر Startup بدون رجیستری)
              {#if policy.enforcement.autoStartLocked}
                · قفل هنگام جلسه سخت‌گیر
              {/if}
            </span>
          </label>

          <label class="toggle-line">
            <input
              type="checkbox"
              checked={policy.ui.browserBridgeEnabled}
              disabled={busyPolicy ||
                (policy.ui.browserBridgeEnabled && policy.enforcement.trayExitLocked)}
              onchange={(e) =>
                handleToggleBrowserBridge((e.currentTarget as HTMLInputElement).checked)}
            />
            <span>
              پل محلی افزونه مرورگر (<bdi dir="ltr">127.0.0.1:{policy.enforcement.browserBridgePort}</bdi>) برای
              مسدودسازی وب‌سایت‌ها
            </span>
          </label>

          <div class="sync-card">
            <div class="sync-head">
              <strong>همگام‌سازی آفلاین اندروید ↔ ویندوز (بسته CRC32)</strong>
              <p class="muted">
                خروجی و ورودی فایل تأییدشده طرح‌ها بین گوشی اندروید و ویندوز بدون سرور ابری.
              </p>
            </div>
            <div class="action-row">
              <button
                type="button"
                class="btn btn-secondary"
                disabled={busyPolicy}
                onclick={handleExportPolicyBundle}
              >
                <Icon name="download" size={15} />
                <span>خروجی بسته طرح‌ها (Export)</span>
              </button>
              <button
                type="button"
                class="btn btn-secondary"
                disabled={busyPolicy || policy.snapshot.lockWindowActive || policy.snapshot.tamperLocked}
                onclick={handleImportPolicyBundle}
              >
                <Icon name="plans" size={15} />
                <span>ورودی بسته طرح‌ها (Import)</span>
              </button>
            </div>
          </div>

          <dl class="kv-list">
            <div>
              <dt>ذخیره‌سازی امن داده</dt>
              <dd><code class="ltr-inline" dir="ltr">{policy.storageDirLabel}</code></dd>
            </div>
            <div>
              <dt>اصول حریم خصوصی</dt>
              <dd>بدون اینترنت، بدون تله‌متری، بدون خواندن عنوان پنجره یا کلیدها</dd>
            </div>
            <div>
              <dt>خروج و محافظت سخت‌گیر</dt>
              <dd>خروج کامل از سینی سیستم در حالت عادی؛ در زمان جلسه سخت‌گیر خروج قفل است</dd>
            </div>
          </dl>
        </article>
      </section>
    {:else if activeSection === 'performance'}
      <section class="status-grid">
        <article class="panel panel-elevated">
          <div class="panel-head">
            <h3>پروسه میزبان Rust</h3>
            <span class="badge badge-accent" dir="ltr">hyper-focus.exe</span>
          </div>
          <dl class="kv-list tabular">
            <div>
              <dt>حافظه اختصاصی فعال <bdi dir="ltr" class="ltr-paren">(Private Working Set)</bdi></dt>
              <dd>{formatMb(diag.hostMemory.privateWorkingSetBytes)}</dd>
            </div>
            <div>
              <dt>حافظه تخصیص‌یافته <bdi dir="ltr" class="ltr-paren">(Private Bytes)</bdi></dt>
              <dd>{formatMb(diag.hostMemory.privateBytes)}</dd>
            </div>
            <div>
              <dt>
                حافظه اولیه در حالت Tray
                <bdi dir="ltr" class="ltr-paren">
                  (<code class="ltr-inline" dir="ltr">--background</code>)
                </bdi>
              </dt>
              <dd>
                {#if diag.initialTrayMemory}
                  {formatMb(diag.initialTrayMemory.privateWorkingSetBytes)}
                {:else}
                  با <code class="ltr-inline" dir="ltr">--background</code> اجرا نشده
                {/if}
              </dd>
            </div>
            <div>
              <dt>
                حافظه پس از آخرین بستن داشبورد
                <bdi dir="ltr" class="ltr-paren">(Private WS / Bytes)</bdi>
              </dt>
              <dd>
                {#if diag.lastClosedHostMemory}
                  {formatMb(diag.lastClosedHostMemory.privateWorkingSetBytes)} · {formatMb(
                    diag.lastClosedHostMemory.privateBytes,
                  )}
                {:else}
                  هنوز بسته نشده
                {/if}
              </dd>
            </div>
            <div>
              <dt>مصرف پردازنده بیکار در حالت Tray</dt>
              <dd>{formatPercent(diag.idleTrayCpuPercent)}</dd>
            </div>
            <div>
              <dt>مصرف لحظه‌ای پردازنده (هنگام باز بودن UI)</dt>
              <dd>{formatPercent(diag.cpuUsagePercent)}</dd>
            </div>
            <div>
              <dt>تعداد Handle / اشیای GDI / اشیای USER</dt>
              <dd>
                {formatCount(diag.handleCount)} ·
                <bdi dir="ltr" class="ltr-paren">GDI {formatCount(diag.gdiObjectCount)}</bdi> ·
                <bdi dir="ltr" class="ltr-paren">USER {formatCount(diag.userObjectCount)}</bdi>
              </dd>
            </div>
            <div>
              <dt>تعداد Threadها</dt>
              <dd>{formatCount(diag.threadCount)}</dd>
            </div>
          </dl>
        </article>

        <article class="panel">
          <div class="panel-head">
            <h3>پردازش‌های WebView2 متعلق به برنامه</h3>
            <span class="badge badge-muted" dir="ltr">msedgewebview2.exe</span>
          </div>
          <dl class="kv-list tabular">
            <div>
              <dt>تعداد پردازش‌های فعال متعلق به برنامه</dt>
              <dd>{formatCount(diag.webview2ProcessCount)}</dd>
            </div>
            <div>
              <dt>مجموع <bdi dir="ltr" class="ltr-paren">Private Working Set</bdi></dt>
              <dd>{formatMb(diag.webview2Memory.privateWorkingSetBytes)}</dd>
            </div>
            <div>
              <dt>مجموع <bdi dir="ltr" class="ltr-paren">Private Bytes</bdi></dt>
              <dd>{formatMb(diag.webview2Memory.privateBytes)}</dd>
            </div>
            <div>
              <dt>زمان آخرین خروج کامل پس از بستن پنجره</dt>
              <dd>{formatMs(diag.webview2LastShutdownMs)}</dd>
            </div>
            <div>
              <dt>آخرین تأخیر نخستین ترسیم صفحه تمرکز بومی</dt>
              <dd>
                {formatMs(diag.lastOverlayFirstPaintMs)}
                {#if lastOverlay}
                  · {dismissReasonLabel(lastOverlay.dismissReason)}
                {/if}
              </dd>
            </div>
          </dl>

          <div class="split-bar" aria-label="نسبت حافظه میزبان به WebView2">
            <div class="split-host" style:width={`${Math.max(4, hostSharePct)}%`}></div>
            <div
              class="split-wv2"
              style:width={`${Math.max(0, 100 - Math.max(4, hostSharePct))}%`}
            ></div>
          </div>

          <div class="action-row">
            <button
              type="button"
              class="btn btn-secondary"
              disabled={busyProbe}
              onclick={handleMemoryProbe}
            >
              <Icon name="memory" size={15} />
              <span>نمونه‌برداری حافظه</span>
            </button>
            <button
              type="button"
              class="btn btn-secondary"
              disabled={busyForeground}
              onclick={handleToggleForeground}
            >
              <Icon name="eye" size={15} />
              <span>
                {diag.foregroundMonitoringEnabled ? 'توقف شناسایی برنامه فعال' : 'شناسایی برنامه فعال'}
              </span>
            </button>
            <label class="poll-toggle">
              <input type="checkbox" bind:checked={livePolling} />
              <span>به‌روزرسانی ۲ ثانیه‌ای</span>
            </label>
          </div>

          {#if diag.foregroundMonitoringEnabled}
            <div class="fg-box">
              {#if diag.currentForeground}
                <span class="badge badge-ok">{foregroundKindLabel(diag.currentForeground.appKind)}</span>
                <code class="ltr-inline" dir="ltr">{diag.currentForeground.executableName}</code>
              {:else}
                <span class="muted">در انتظار تغییر پنجره فعال...</span>
              {/if}
            </div>
          {/if}
        </article>
      </section>

      <section class="panel">
        <div class="exp-header">
          <div>
            <h3>آزمایش ۵۰ مرحله‌ای باز و بسته شدن داشبورد (WebView2 Teardown)</h3>
            <p class="muted">
              پنجره داشبورد به‌صورت متوالی ساخته و کاملاً تخریب می‌شود. قابل لغو از داشبورد یا منوی
              سینی سیستم.
            </p>
          </div>
          <div class="bench-controls">
            {#if !benchmarkRunning}
              <select bind:value={benchmarkCycles} class="select-input" aria-label="تعداد چرخه‌ها">
                <option value={50}>۵۰ چرخه (استاندارد)</option>
                <option value={25}>۲۵ چرخه (میانی)</option>
                <option value={10}>۱۰ چرخه (سریع)</option>
              </select>
              <button type="button" class="btn btn-primary" onclick={handleStartBenchmark}>
                <Icon name="benchmark" size={15} />
                <span>اجرای آزمایش</span>
              </button>
            {:else}
              <button type="button" class="btn btn-danger" onclick={handleCancelBenchmark}>
                <Icon name="stop" size={15} />
                <span>لغو آزمایش</span>
              </button>
            {/if}
          </div>
        </div>

        {#if benchmark}
          <div class="progress-wrap">
            <div class="progress-meta tabular">
              <span>وضعیت: <strong>{benchmarkStateLabel(benchmark.state)}</strong></span>
              <span>
                {toPersianDigits(benchmark.completedCycles)} از
                {toPersianDigits(benchmark.plannedCycles)} چرخه ({toPersianDigits(
                  benchmarkProgressPct,
                )}٪)
              </span>
            </div>
            <div class="progress-track">
              <div class="progress-fill" style:width={`${benchmarkProgressPct}%`}></div>
            </div>
          </div>

          <dl class="inline-metrics tabular">
            <div>
              <dt>پس از چرخه ۵۰ <bdi dir="ltr" class="ltr-paren">(WS / Bytes)</bdi></dt>
              <dd>
                {formatMb(benchmark.milestones.afterCycle50PrivateWsBytes)} · {formatMb(
                  benchmark.milestones.afterCycle50PrivateBytes,
                )}
              </dd>
            </div>
            <div>
              <dt>رشد ۱۰ تا ۵۰ <bdi dir="ltr" class="ltr-paren">(WS / Bytes)</bdi></dt>
              <dd>
                {formatSignedMb(benchmark.milestones.growth10To50Bytes)} · {formatSignedMb(
                  benchmark.milestones.growth10To50PrivateBytes,
                )}
              </dd>
            </div>
            <div>
              <dt>تغییر Handle (کل / ۱۰→۵۰)</dt>
              <dd>
                {formatSignedCount(benchmark.milestones.handleDeltaInitialToEnd)} · {formatSignedCount(
                  benchmark.milestones.handleDelta10To50,
                )}
              </dd>
            </div>
            <div>
              <dt>بیشینه خروج WebView2</dt>
              <dd>{formatMs(benchmark.milestones.maxWebview2ShutdownMs)}</dd>
            </div>
          </dl>
        {/if}
      </section>

      <section class="panel">
        <div class="panel-head">
          <h3>ارزیابی اهداف مهندسی</h3>
          <span class="muted">اهداف آزمایش‌نشده هرگز به‌عنوان موفق علامت نمی‌خورند</span>
        </div>
        <div class="table-wrap">
          <table class="data-table">
            <thead>
              <tr>
                <th>معیار</th>
                <th>هدف مهندسی</th>
                <th>مقدار اندازه‌گیری‌شده</th>
                <th>وضعیت</th>
                <th>توضیح</th>
              </tr>
            </thead>
            <tbody>
              {#each diag.targetEvaluations as item (item.id)}
                <tr>
                  <td><strong>{item.labelFa}</strong></td>
                  <td>{item.targetDescriptionFa}</td>
                  <td class="tabular">
                    {#if item.measuredValue !== null}
                      {toPersianDigits(item.measuredValue.toFixed(2))} {item.unit}
                    {:else}
                      —
                    {/if}
                  </td>
                  <td>
                    <span
                      class="badge"
                      class:badge-ok={item.status === 'pass'}
                      class:badge-danger={item.status === 'fail'}
                      class:badge-muted={item.status === 'untested' || item.status === 'unavailable'}
                    >
                      {targetStatusLabel(item.status)}
                    </span>
                  </td>
                  <td class="muted">{item.noteFa ?? '—'}</td>
                </tr>
              {/each}
            </tbody>
          </table>
        </div>
      </section>
    {:else if activeSection === 'reports'}
      <section class="panel">
        <div class="panel-head">
          <h3>خروجی گزارش و ابزار عیب‌یابی</h3>
          <span class="muted">دیالوگ ذخیره در پروسه کمکی ایزوله اجرا می‌شود</span>
        </div>
        <div class="action-row">
          <button
            type="button"
            class="btn btn-primary"
            disabled={busyExport !== null}
            onclick={() => handleExport('csv')}
          >
            <Icon name="download" size={15} />
            <span>{busyExport === 'csv' ? 'در حال ذخیره...' : 'ذخیره گزارش CSV'}</span>
          </button>
          <button
            type="button"
            class="btn btn-secondary"
            disabled={busyExport !== null}
            onclick={() => handleExport('json')}
          >
            <Icon name="download" size={15} />
            <span>{busyExport === 'json' ? 'در حال ذخیره...' : 'ذخیره گزارش JSON'}</span>
          </button>
          <button type="button" class="btn btn-secondary" onclick={handleCopyDiagnostics}>
            <Icon name={copiedFeedback ? 'check' : 'copy'} size={15} />
            <span>{copiedFeedback ? 'کپی شد!' : 'کپی اطلاعات عیب‌یابی'}</span>
          </button>
        </div>
      </section>

      <section class="panel">
        <div class="panel-head">
          <h3>مشاهده نتایج چرخه‌های آزمایش</h3>
          <span class="muted tabular">
            {benchmark ? toPersianDigits(benchmark.samples.length) : '۰'} نمونه ثبت‌شده
          </span>
        </div>
        {#if !benchmark || benchmark.samples.length === 0}
          <div class="empty-state">
            هنوز چرخه‌ای اجرا نشده است. از بخش «عملکرد و آزمایش‌ها» آزمایش ۵۰ مرحله‌ای را اجرا
            کنید.
          </div>
        {:else}
          <div class="table-wrap table-scroll">
            <table class="data-table tabular">
              <thead>
                <tr>
                  <th>چرخه</th>
                  <th>ساخت پنجره</th>
                  <th>میزبان (WS)</th>
                  <th>میزبان (Bytes)</th>
                  <th>WebView2 (بسته)</th>
                  <th>خروج WebView2</th>
                  <th>Handle</th>
                  <th>GDI / USER</th>
                </tr>
              </thead>
              <tbody>
                {#each benchmark.samples as row (row.cycle)}
                  <tr>
                    <td>{toPersianDigits(row.cycle)}</td>
                    <td>{formatMs(row.dashboardCreationMs)}</td>
                    <td>{formatMb(row.closedHostPrivateWsBytes)}</td>
                    <td>{formatMb(row.closedHostPrivateBytes)}</td>
                    <td>{formatCount(row.closedWebview2ProcessCount)}</td>
                    <td>{formatMs(row.webview2ShutdownMs)}</td>
                    <td>{formatCount(row.closedHandleCount)}</td>
                    <td>
                      {formatCount(row.closedGdiObjectCount)} /
                      {formatCount(row.closedUserObjectCount)}
                    </td>
                  </tr>
                {/each}
              </tbody>
            </table>
          </div>
        {/if}
      </section>

      <section class="panel">
        <div class="panel-head">
          <h3>رویدادهای تشخیصی ماندگار (حلقه ۵۰ موردی)</h3>
          <span class="muted">شامل رویدادهای طرح‌ها، ساعت، ذخیره‌سازی و چرخه حیات</span>
        </div>
        <div class="log-box tabular" aria-live="polite">
          {#each [...logs].reverse() as entry, idx (idx)}
            <div class="log-row">
              <span class="log-time">{formatUptime(entry.uptimeMs)}</span>
              <span
                class="log-level"
                class:lvl-warn={entry.level === 'WARN'}
                class:lvl-err={entry.level === 'ERROR'}
              >
                {entry.level}
              </span>
              <span class="log-cat">{entry.category}</span>
              <span class="log-msg">{entry.message}</span>
            </div>
          {/each}
        </div>
      </section>
    {/if}
  </main>
</div>

{#if previewOverlayOpen}
  <div class="preview-overlay" role="dialog" aria-modal="true" aria-label="پیش‌نمایش صفحه تمرکز">
    <div class="preview-overlay-card">
      <div class="brand-icon-wrap">
        <img
          src="./assets/pixel_moon.png"
          alt="نشان هایپرفوکوس"
          class="pixel-art"
          width="36"
          height="36"
        />
      </div>
      <h2>پیش‌نمایش صفحه تمرکز بومی هایپرفوکوس</h2>
      <p class="muted">
        در نسخه واقعی ویندوز این صفحه با پنجره بومی Win32 و مستقل از WebView2 روی تمام مانیتورها
        نمایش داده می‌شود.
      </p>
      <p class="overlay-countdown tabular">
        خروج خودکار تا {toPersianDigits(previewOverlayCountdown)} ثانیه دیگر
      </p>
      <button type="button" class="btn btn-primary" onclick={closePreviewOverlay}>
        بستن صفحه تمرکز (Esc)
      </button>
    </div>
  </div>
{/if}

<style>
  .shell {
    display: grid;
    grid-template-columns: 256px minmax(0, 1fr);
    min-height: 100vh;
    background: var(--bg);
  }

  .sidebar {
    background: var(--surface);
    border-inline-end: 1px solid var(--border);
    padding: 20px 14px;
    display: flex;
    flex-direction: column;
    gap: 18px;
  }

  .brand {
    display: flex;
    align-items: center;
    gap: 12px;
    padding: 4px 6px 14px;
    border-bottom: 1px solid var(--border);
  }

  .brand-icon-wrap {
    width: 44px;
    height: 44px;
    border-radius: var(--radius-md);
    background: var(--accent-container);
    border: 1px solid var(--border-strong);
    display: grid;
    place-items: center;
    flex-shrink: 0;
  }

  .brand-text h1 {
    margin: 0;
    font-size: 16px;
    font-weight: 700;
  }

  .version-tag {
    display: inline-block;
    font-size: 12px;
    color: var(--subtle);
  }

  .nav-list {
    display: flex;
    flex-direction: column;
    gap: 5px;
    flex: 1;
  }

  .nav-item {
    display: flex;
    align-items: center;
    gap: 10px;
    width: 100%;
    padding: 10px 12px;
    border-radius: var(--radius-md);
    border: 1px solid transparent;
    background: transparent;
    color: var(--subtle);
    font-weight: 500;
    text-align: start;
    cursor: pointer;
    transition: background var(--transition-fast), color var(--transition-fast);
  }

  .nav-item:hover {
    background: var(--inset);
    color: var(--ink);
  }

  .nav-item.active {
    background: var(--accent-container);
    border-color: var(--border-strong);
    color: var(--accent);
    font-weight: 600;
  }

  .nav-pill {
    margin-inline-start: auto;
    padding: 1px 8px;
    border-radius: var(--radius-pill);
    background: var(--inset);
    color: var(--subtle);
    font-size: 11.5px;
    font-weight: 700;
  }

  .nav-pill.pill-active {
    background: var(--success-container);
    color: var(--success);
  }

  .sidebar-footer {
    border-top: 1px solid var(--border);
    padding-top: 14px;
    display: flex;
    flex-direction: column;
    gap: 10px;
  }

  .mode-badge {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    padding: 6px 10px;
    border-radius: var(--radius-pill);
    font-size: 12px;
    font-weight: 600;
    width: fit-content;
  }

  .mode-native {
    background: var(--success-container);
    color: var(--success);
  }

  .mode-preview {
    background: var(--warning-container);
    color: var(--warning);
  }

  .dot {
    width: 7px;
    height: 7px;
    border-radius: 50%;
  }

  .dot-ok {
    background: var(--success);
  }

  .dot-warn {
    background: var(--warning);
  }

  .mini-meta {
    display: flex;
    flex-direction: column;
    gap: 5px;
    font-size: 12px;
    color: var(--subtle);
  }

  .mini-meta div {
    display: flex;
    justify-content: space-between;
    gap: 8px;
  }

  .mini-meta strong {
    color: var(--ink);
  }

  .content {
    padding: 24px 28px 36px;
    display: flex;
    flex-direction: column;
    gap: 18px;
    max-width: 1160px;
    width: 100%;
    margin-inline: auto;
  }

  .topbar {
    display: flex;
    justify-content: space-between;
    align-items: flex-start;
    gap: 16px;
    flex-wrap: wrap;
  }

  .topbar h2 {
    margin: 0;
    font-size: 20px;
    font-weight: 700;
  }

  .subtitle {
    margin: 4px 0 0;
    color: var(--subtle);
    font-size: 12.5px;
  }

  .topbar-actions {
    display: flex;
    align-items: center;
    gap: 10px;
    flex-wrap: wrap;
  }

  .banner {
    display: flex;
    align-items: flex-start;
    gap: 12px;
    padding: 12px 16px;
    border-radius: var(--radius-md);
    border: 1px solid var(--border);
  }

  .banner-warn {
    background: var(--warning-container);
    border-color: var(--warning);
    color: var(--warning);
  }

  .banner-danger {
    background: var(--danger-container);
    border-color: var(--danger);
    color: var(--danger);
  }

  .banner p {
    margin: 3px 0 0;
    color: var(--ink);
    font-size: 12.5px;
  }

  .toast {
    display: flex;
    align-items: center;
    gap: 10px;
    padding: 10px 14px;
    border-radius: var(--radius-md);
    font-size: 13px;
    border: 1px solid var(--border);
    background: var(--surface-elevated);
  }

  .toast-success {
    background: var(--success-container);
    border-color: var(--success);
    color: var(--success);
  }

  .toast-warn {
    background: var(--warning-container);
    border-color: var(--warning);
    color: var(--warning);
  }

  .toast-error {
    background: var(--danger-container);
    border-color: var(--danger);
    color: var(--danger);
  }

  .toast-close {
    margin-inline-start: auto;
    border: 0;
    background: transparent;
    color: inherit;
    font-size: 18px;
    line-height: 1;
    cursor: pointer;
    padding: 0 4px;
  }

  .hero-strip {
    background: var(--surface-elevated);
    border: 1px solid var(--border-strong);
    border-radius: var(--radius-lg);
    padding: 20px;
    display: flex;
    justify-content: space-between;
    align-items: center;
    gap: 18px;
    flex-wrap: wrap;
  }

  .hero-main {
    display: flex;
    align-items: center;
    gap: 14px;
  }

  .hero-title-row {
    display: flex;
    align-items: center;
    gap: 10px;
    flex-wrap: wrap;
  }

  .hero-title-row h3 {
    margin: 0;
    font-size: 16.5px;
  }

  .hero-main p {
    margin: 4px 0 0;
    font-size: 13px;
  }

  .hero-controls {
    display: flex;
    gap: 8px;
    flex-wrap: wrap;
  }

  .status-grid {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 16px;
  }

  .panel {
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: var(--radius-lg);
    padding: 18px 20px;
    display: flex;
    flex-direction: column;
    gap: 14px;
  }

  .panel-elevated {
    background: var(--surface-elevated);
    border-color: var(--border-strong);
  }

  .panel-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    flex-wrap: wrap;
  }

  .panel-head h3 {
    margin: 0;
    font-size: 15px;
    font-weight: 700;
  }

  .art-frame {
    background: var(--inset);
    border: 1px solid var(--border);
    border-radius: var(--radius-md);
    padding: 6px;
    flex-shrink: 0;
    display: grid;
    place-items: center;
  }

  .section-bar {
    display: flex;
    justify-content: space-between;
    align-items: center;
    gap: 14px;
    flex-wrap: wrap;
  }

  .section-bar p {
    margin: 0;
    max-width: 68ch;
    font-size: 13px;
  }

  .pending-panel {
    border-color: var(--warning);
    background: var(--warning-container);
  }

  .pending-list {
    display: flex;
    flex-direction: column;
    gap: 10px;
  }

  .pending-item {
    display: flex;
    justify-content: space-between;
    align-items: center;
    gap: 12px;
    flex-wrap: wrap;
    background: var(--surface);
    border: 1px solid var(--border);
    border-radius: var(--radius-md);
    padding: 12px 14px;
  }

  .pending-item p {
    margin: 3px 0 0;
    font-size: 12.5px;
  }

  .plans-list {
    display: flex;
    flex-direction: column;
    gap: 12px;
  }

  .plan-card {
    gap: 10px;
  }

  .plan-top {
    display: flex;
    justify-content: space-between;
    align-items: center;
    gap: 12px;
    flex-wrap: wrap;
  }

  .plan-title-group {
    display: flex;
    align-items: center;
    gap: 10px;
    flex-wrap: wrap;
  }

  .plan-title-group h3 {
    margin: 0;
    font-size: 15.5px;
  }

  .plan-actions {
    display: flex;
    gap: 8px;
    flex-wrap: wrap;
  }

  .plan-meta {
    display: flex;
    align-items: center;
    gap: 16px;
    flex-wrap: wrap;
    font-size: 13px;
    color: var(--subtle);
  }

  .plan-meta > span {
    display: inline-flex;
    align-items: center;
    gap: 6px;
  }

  .app-summary {
    font-family: var(--font-mono);
    font-size: 12px;
    background: var(--inset);
    padding: 2px 8px;
    border-radius: var(--radius-sm);
    color: var(--ink);
  }

  .lock-note {
    display: flex;
    align-items: center;
    gap: 8px;
    padding: 8px 12px;
    border-radius: var(--radius-sm);
    background: var(--inset);
    color: var(--warning);
    font-size: 12.5px;
  }

  .empty-panel {
    align-items: center;
    text-align: center;
    padding: 32px 24px;
  }

  .empty-panel h3 {
    margin: 4px 0 0;
  }

  .empty-panel p {
    margin: 0;
    max-width: 48ch;
  }

  .timer-panel {
    gap: 18px;
  }

  .timer-header {
    display: flex;
    align-items: center;
    gap: 14px;
  }

  .timer-header h3 {
    margin: 0;
    font-size: 16px;
  }

  .timer-header p {
    margin: 4px 0 0;
    font-size: 13px;
  }

  .timer-active-box {
    display: flex;
    flex-direction: column;
    gap: 14px;
    align-items: center;
    text-align: center;
    padding: 18px;
    background: var(--inset);
    border-radius: var(--radius-md);
  }

  .timer-clock {
    font-size: 44px;
    font-weight: 700;
    letter-spacing: 0.04em;
    color: var(--accent);
    line-height: 1.1;
  }

  .timer-setup {
    display: flex;
    flex-direction: column;
    gap: 16px;
  }

  .preset-row {
    display: flex;
    flex-wrap: wrap;
    gap: 10px;
  }

  .preset-chip {
    padding: 9px 16px;
    border-radius: var(--radius-md);
    border: 1px solid var(--border-strong);
    background: var(--code-bg);
    color: var(--ink);
    font-weight: 600;
    cursor: pointer;
  }

  .preset-chip.active {
    background: var(--accent-container);
    border-color: var(--accent);
    color: var(--accent);
  }

  .custom-timer-row {
    display: flex;
    align-items: flex-end;
    gap: 14px;
    flex-wrap: wrap;
  }

  .inline-field,
  .field-box {
    display: flex;
    flex-direction: column;
    gap: 6px;
  }

  .inline-field span,
  .field-box span,
  .pref-label {
    font-size: 12.5px;
    color: var(--subtle);
    font-weight: 600;
  }

  .num-input,
  .field-box input {
    background: var(--code-bg);
    color: var(--ink);
    border: 1px solid var(--border-strong);
    border-radius: var(--radius-sm);
    padding: 8px 12px;
    min-height: 38px;
  }

  .num-input {
    width: 140px;
  }

  .form-row-2 {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 12px;
  }

  .toggle-line {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    font-size: 13px;
    cursor: pointer;
  }

  .pref-block {
    display: flex;
    flex-direction: column;
    gap: 8px;
  }

  .segmented-2 {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 8px;
    background: var(--code-bg);
    padding: 4px;
    border-radius: var(--radius-md);
    border: 1px solid var(--border);
  }

  .seg-opt {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: 8px;
    padding: 8px 12px;
    border: 0;
    border-radius: 8px;
    background: transparent;
    color: var(--subtle);
    font-weight: 600;
    cursor: pointer;
  }

  .seg-opt.active {
    background: var(--accent-container);
    color: var(--accent);
  }

  .ltr-inline {
    font-family: var(--font-mono);
    font-size: 0.92em;
    unicode-bidi: isolate;
    white-space: nowrap;
    color: var(--ink);
  }

  .ltr-paren {
    unicode-bidi: isolate;
    white-space: nowrap;
  }

  .kv-list {
    margin: 0;
    display: flex;
    flex-direction: column;
    gap: 10px;
  }

  .kv-list div {
    display: flex;
    justify-content: space-between;
    align-items: baseline;
    gap: 16px;
    padding-bottom: 8px;
    border-bottom: 1px solid var(--border);
  }

  .kv-list div:last-child {
    border-bottom: 0;
    padding-bottom: 0;
  }

  .kv-list dt {
    color: var(--subtle);
    font-size: 13px;
  }

  .kv-list dd {
    margin: 0;
    font-weight: 600;
    text-align: end;
  }

  .split-bar {
    height: 10px;
    border-radius: var(--radius-pill);
    background: var(--inset);
    overflow: hidden;
    display: flex;
  }

  .split-host {
    background: var(--success);
  }

  .split-wv2 {
    background: var(--accent);
    opacity: 0.72;
  }

  .fg-box {
    display: flex;
    align-items: center;
    gap: 10px;
    padding: 10px 12px;
    border-radius: var(--radius-sm);
    background: var(--code-bg);
    border: 1px solid var(--border);
  }

  .exp-header {
    display: flex;
    justify-content: space-between;
    align-items: flex-start;
    gap: 14px;
    flex-wrap: wrap;
  }

  .exp-header h3 {
    margin: 0;
    font-size: 15px;
  }

  .exp-header p {
    margin: 4px 0 0;
    font-size: 13px;
  }

  .bench-controls {
    display: flex;
    align-items: center;
    gap: 10px;
  }

  .select-input {
    background: var(--inset);
    color: var(--ink);
    border: 1px solid var(--border-strong);
    border-radius: var(--radius-sm);
    padding: 7px 10px;
    font-size: 13px;
  }

  .progress-wrap {
    display: flex;
    flex-direction: column;
    gap: 6px;
  }

  .progress-meta {
    display: flex;
    justify-content: space-between;
    font-size: 12.5px;
    color: var(--subtle);
  }

  .progress-track {
    width: 100%;
    height: 8px;
    border-radius: var(--radius-pill);
    background: var(--inset);
    overflow: hidden;
  }

  .progress-fill {
    height: 100%;
    background: var(--accent);
    transition: width var(--transition-fast);
  }

  .inline-metrics {
    margin: 0;
    display: grid;
    grid-template-columns: repeat(4, minmax(0, 1fr));
    gap: 10px;
  }

  .inline-metrics div {
    background: var(--inset);
    border: 1px solid var(--border);
    border-radius: var(--radius-md);
    padding: 10px 12px;
  }

  .inline-metrics dt {
    color: var(--subtle);
    font-size: 11.5px;
    margin-bottom: 4px;
  }

  .inline-metrics dd {
    margin: 0;
    font-size: 13px;
    font-weight: 700;
  }

  .action-row {
    display: flex;
    flex-wrap: wrap;
    align-items: center;
    gap: 10px;
  }

  .poll-toggle {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    font-size: 12.5px;
    color: var(--subtle);
    cursor: pointer;
  }

  .btn {
    display: inline-flex;
    align-items: center;
    justify-content: center;
    gap: 7px;
    border-radius: var(--radius-sm);
    padding: 8px 14px;
    font-weight: 600;
    font-size: 13px;
    cursor: pointer;
    border: 1px solid transparent;
    transition: background var(--transition-fast), border-color var(--transition-fast);
  }

  .btn:disabled {
    opacity: 0.55;
    cursor: not-allowed;
  }

  .btn-primary {
    background: var(--accent);
    color: var(--on-accent);
  }

  .btn-secondary {
    background: var(--inset);
    color: var(--ink);
    border-color: var(--border-strong);
  }

  .btn-ghost {
    background: transparent;
    color: var(--subtle);
    border-color: var(--border);
  }

  .btn-ghost:hover:not(:disabled) {
    color: var(--ink);
    background: var(--inset);
  }

  .btn-danger {
    background: var(--danger);
    color: #fff;
  }

  .btn-danger-outline {
    background: var(--danger-container);
    color: var(--danger);
    border-color: var(--danger);
  }

  .badge {
    display: inline-flex;
    align-items: center;
    gap: 5px;
    padding: 3px 10px;
    border-radius: var(--radius-pill);
    font-size: 11.5px;
    font-weight: 600;
    white-space: nowrap;
  }

  .badge-accent {
    background: var(--accent-container);
    color: var(--accent);
  }

  .badge-ok {
    background: var(--success-container);
    color: var(--success);
  }

  .badge-warn {
    background: var(--warning-container);
    color: var(--warning);
  }

  .badge-danger {
    background: var(--danger-container);
    color: var(--danger);
  }

  .badge-muted {
    background: var(--inset);
    color: var(--subtle);
  }

  .table-wrap {
    overflow-x: auto;
    border: 1px solid var(--border);
    border-radius: var(--radius-md);
  }

  .table-scroll {
    max-height: 320px;
    overflow-y: auto;
  }

  .data-table {
    width: 100%;
    border-collapse: collapse;
    font-size: 13px;
  }

  .data-table th,
  .data-table td {
    padding: 10px 12px;
    text-align: start;
    border-bottom: 1px solid var(--border);
    vertical-align: middle;
  }

  .data-table th {
    background: var(--inset);
    color: var(--subtle);
    font-weight: 600;
    position: sticky;
    top: 0;
  }

  .data-table tr:last-child td {
    border-bottom: 0;
  }

  .log-box {
    background: var(--code-bg);
    border: 1px solid var(--border);
    border-radius: var(--radius-md);
    padding: 12px;
    max-height: 250px;
    overflow-y: auto;
    display: flex;
    flex-direction: column;
    gap: 6px;
    font-size: 12.5px;
  }

  .log-row {
    display: grid;
    grid-template-columns: 74px 56px 86px minmax(0, 1fr);
    gap: 10px;
    align-items: baseline;
  }

  .log-time,
  .log-cat {
    font-family: var(--font-mono);
    color: var(--subtle);
  }

  .log-level {
    font-family: var(--font-mono);
    font-weight: 700;
    color: var(--accent);
  }

  .log-level.lvl-warn {
    color: var(--warning);
  }

  .log-level.lvl-err {
    color: var(--danger);
  }

  .empty-state,
  .loading-box {
    padding: 20px;
    text-align: center;
    background: var(--code-bg);
    border: 1px dashed var(--border-strong);
    border-radius: var(--radius-md);
    color: var(--subtle);
  }

  .muted {
    color: var(--subtle);
  }

  .footnote {
    margin: 0;
    font-size: 12px;
    color: var(--subtle);
  }

  .preview-overlay {
    position: fixed;
    inset: 0;
    background: rgba(7, 11, 20, 0.96);
    display: grid;
    place-items: center;
    z-index: 1000;
    padding: 24px;
  }

  .preview-overlay-card {
    background: var(--surface);
    border: 2px solid var(--border-strong);
    border-radius: var(--radius-lg);
    padding: 32px;
    max-width: 480px;
    width: 100%;
    text-align: center;
    display: flex;
    flex-direction: column;
    gap: 14px;
    align-items: center;
  }

  .preview-overlay-card h2 {
    margin: 0;
    font-size: 19px;
  }

  .overlay-countdown {
    margin: 0;
    color: var(--success);
    font-weight: 700;
  }

  .analytics-grid {
    display: grid;
    grid-template-columns: repeat(4, minmax(0, 1fr));
    gap: 10px;
  }

  .kpi-tile {
    background: var(--inset);
    border: 1px solid var(--border);
    border-radius: var(--radius-md);
    padding: 12px 14px;
    display: flex;
    flex-direction: column;
    gap: 4px;
  }

  .kpi-label {
    font-size: 12px;
    color: var(--subtle);
  }

  .kpi-value {
    font-size: 17px;
    color: var(--ink);
  }

  .chart-bars {
    display: grid;
    grid-template-columns: repeat(7, minmax(0, 1fr));
    gap: 10px;
    align-items: end;
    padding: 10px 6px 2px;
    background: var(--code-bg);
    border: 1px solid var(--border);
    border-radius: var(--radius-md);
  }

  .bar-col {
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 6px;
  }

  .bar-num {
    font-size: 11px;
    color: var(--subtle);
  }

  .bar-track {
    width: 100%;
    max-width: 34px;
    height: 82px;
    border-radius: 8px;
    background: var(--inset);
    display: flex;
    align-items: flex-end;
    overflow: hidden;
  }

  .bar-fill {
    width: 100%;
    background: var(--accent);
    border-radius: 8px 8px 0 0;
    transition: height var(--transition-fast);
  }

  .bar-date {
    font-size: 11px;
    color: var(--subtle);
    font-family: var(--font-mono);
  }

  .domain-summary {
    padding: 2px 8px;
    border-radius: var(--radius-pill);
    background: var(--danger-container);
    color: var(--danger);
    font-family: var(--font-mono);
    font-size: 11.5px;
  }

  .sync-card {
    background: var(--inset);
    border: 1px solid var(--border);
    border-radius: var(--radius-md);
    padding: 12px 14px;
    display: flex;
    flex-direction: column;
    gap: 10px;
  }

  .sync-head p {
    margin: 4px 0 0;
    font-size: 12px;
  }

  @media (max-width: 960px) {
    .analytics-grid {
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }
    .shell {
      grid-template-columns: 1fr;
    }

    .sidebar {
      border-inline-end: 0;
      border-bottom: 1px solid var(--border);
    }

    .nav-list {
      flex-direction: row;
      flex-wrap: wrap;
    }

    .nav-item {
      width: auto;
    }

    .status-grid {
      grid-template-columns: 1fr;
    }

    .inline-metrics {
      grid-template-columns: repeat(2, minmax(0, 1fr));
    }
  }
</style>
