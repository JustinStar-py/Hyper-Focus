<script lang="ts">
  import { onMount } from 'svelte';
  import { backend } from './api';
  import Icon, { type IconName } from './components/Icon.svelte';
  import type {
    BenchmarkReport,
    DiagnosticEntry,
    ExportFormat,
    OverlayExperimentResult,
    ProcessDiagnostics,
  } from './contracts/types';
  import {
    benchmarkStateLabel,
    dismissReasonLabel,
    foregroundKindLabel,
    formatCount,
    formatMb,
    formatMs,
    formatPercent,
    formatSignedCount,
    formatSignedMb,
    formatUptime,
    targetStatusLabel,
    toPersianDigits,
  } from './lib/format';

  type SectionId = 'status' | 'performance' | 'experiments' | 'reports';

  const navItems: Array<{ id: SectionId; label: string; icon: IconName }> = [
    { id: 'status', label: 'وضعیت برنامه', icon: 'status' },
    { id: 'performance', label: 'عملکرد و منابع', icon: 'performance' },
    { id: 'experiments', label: 'آزمایش‌های بومی', icon: 'experiments' },
    { id: 'reports', label: 'گزارش‌ها و عیب‌یابی', icon: 'reports' },
  ];

  let activeSection = $state<SectionId>('status');
  let diag = $state<ProcessDiagnostics | null>(null);
  let benchmark = $state<BenchmarkReport | null>(null);
  let logs = $state<DiagnosticEntry[]>([]);
  let lastOverlay = $state<OverlayExperimentResult | null>(null);

  let loading = $state(true);
  let busyRefresh = $state(false);
  let busyOverlay = $state(false);
  let busyForeground = $state(false);
  let busyProbe = $state(false);
  let busyBenchmark = $state(false);
  let busyExport = $state<ExportFormat | null>(null);
  let copiedFeedback = $state(false);

  let selectedCycles = $state<number>(50);
  let livePolling = $state(false);
  let statusNotice = $state<{ tone: 'info' | 'success' | 'warn' | 'error'; text: string } | null>(
    null,
  );
  let previewOverlayOpen = $state(false);
  let previewOverlaySeconds = $state(5);

  let previewOverlayTimer: ReturnType<typeof setInterval> | null = null;
  let liveInterval: ReturnType<typeof setInterval> | null = null;

  function showNotice(tone: 'info' | 'success' | 'warn' | 'error', text: string) {
    statusNotice = { tone, text };
  }

  async function refreshAll(silent = false) {
    if (!silent) busyRefresh = true;
    try {
      const [d, b, l] = await Promise.all([
        backend.getDiagnostics(),
        backend.getBenchmarkReport(),
        backend.getDiagnosticLogs(),
      ]);
      diag = d;
      benchmark = b;
      logs = l;
    } catch (err) {
      showNotice('error', `دریافت داده‌های وضعیت ناموفق بود: ${String(err)}`);
    } finally {
      loading = false;
      busyRefresh = false;
    }
  }

  async function handleMemoryProbe() {
    busyProbe = true;
    try {
      diag = await backend.runMemoryProbe();
      logs = await backend.getDiagnosticLogs();
      showNotice('success', 'نمونه‌برداری لحظه‌ای حافظه و منابع با موفقیت ثبت شد.');
    } catch (err) {
      showNotice('error', `خطا در نمونه‌برداری حافظه: ${String(err)}`);
    } finally {
      busyProbe = false;
    }
  }

  async function handleToggleForeground() {
    if (!diag) return;
    busyForeground = true;
    const target = !diag.foregroundMonitoringEnabled;
    try {
      const active = await backend.setForegroundMonitoring(target);
      diag = {
        ...diag,
        foregroundMonitoringEnabled: active,
        currentForeground: active ? diag.currentForeground : null,
      };
      logs = await backend.getDiagnosticLogs();
      showNotice(
        'info',
        active
          ? 'شناسایی رویدادمحور برنامه فعال روشن شد (بدون خواندن عنوان پنجره یا محتوا).'
          : 'شناسایی برنامه فعال خاموش شد.',
      );
    } catch (err) {
      showNotice('error', `تغییر وضعیت شناسایی برنامه فعال ناموفق بود: ${String(err)}`);
    } finally {
      busyForeground = false;
    }
  }

  function closePreviewOverlay() {
    if (previewOverlayTimer) {
      clearInterval(previewOverlayTimer);
      previewOverlayTimer = null;
    }
    previewOverlayOpen = false;
  }

  async function handleTriggerOverlay() {
    busyOverlay = true;
    try {
      if (backend.isPreviewMock) {
        previewOverlaySeconds = 5;
        previewOverlayOpen = true;
        if (previewOverlayTimer) clearInterval(previewOverlayTimer);
        previewOverlayTimer = setInterval(() => {
          previewOverlaySeconds -= 1;
          if (previewOverlaySeconds <= 0) {
            closePreviewOverlay();
          }
        }, 1000);
      }
      const res = await backend.triggerFocusOverlay();
      lastOverlay = res;
      await refreshAll(true);
      showNotice(
        'success',
        `آزمایش صفحه تمرکز روی ${toPersianDigits(res.monitorCount)} مانیتور ثبت شد (${formatMs(res.firstPaintMs)}).`,
      );
    } catch (err) {
      showNotice('error', `اجرای صفحه تمرکز ناموفق بود: ${String(err)}`);
    } finally {
      busyOverlay = false;
    }
  }

  async function handleStartBenchmark() {
    busyBenchmark = true;
    try {
      benchmark = await backend.startBenchmark(selectedCycles);
      logs = await backend.getDiagnosticLogs();
      showNotice(
        'info',
        `آزمایش ${toPersianDigits(selectedCycles)} مرحله‌ای آغاز شد. برای لغو حین اجرا می‌توانید از منوی سینی سیستم نیز استفاده کنید.`,
      );
    } catch (err) {
      showNotice('error', `شروع آزمایش چرخه‌ای ناموفق بود: ${String(err)}`);
    } finally {
      busyBenchmark = false;
    }
  }

  async function handleCancelBenchmark() {
    try {
      benchmark = await backend.cancelBenchmark();
      logs = await backend.getDiagnosticLogs();
      showNotice('warn', 'درخواست لغو آزمایش چرخه‌ای ثبت شد.');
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
      if (navigator.clipboard?.writeText) {
        await navigator.clipboard.writeText(text);
      }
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
    if (event.key === 'Escape' && previewOverlayOpen) {
      closePreviewOverlay();
    }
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

  onMount(() => {
    void refreshAll();

    const unlisteners: Array<() => void> = [];

    void backend
      .onForegroundChanged((info) => {
        if (diag) {
          diag = { ...diag, currentForeground: info };
        }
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
        if (
          section === 'status' ||
          section === 'performance' ||
          section === 'experiments' ||
          section === 'reports'
        ) {
          activeSection = section;
        }
      })
      .then((fn) => unlisteners.push(fn));

    return () => {
      for (const fn of unlisteners) fn();
      if (previewOverlayTimer) clearInterval(previewOverlayTimer);
      if (liveInterval) clearInterval(liveInterval);
    };
  });

  let benchmarkRunning = $derived(benchmark?.state === 'running');
  let benchmarkProgressPct = $derived(
    benchmark && benchmark.plannedCycles > 0
      ? Math.min(100, Math.round((benchmark.completedCycles / benchmark.plannedCycles) * 100))
      : 0,
  );
  let hostWsBytes = $derived(diag?.hostMemory.privateWorkingSetBytes ?? 0);
  let wv2WsBytes = $derived(diag?.webview2Memory.privateWorkingSetBytes ?? 0);
  let totalWsBytes = $derived(Math.max(1, hostWsBytes + wv2WsBytes));
  let hostSharePct = $derived(Math.round((hostWsBytes / totalWsBytes) * 100));
</script>

<svelte:window onkeydown={handleWindowKeydown} />

<div class="shell" dir="rtl">
  <aside class="sidebar" aria-label="ناوبری اصلی">
    <div class="brand">
      <div class="brand-badge">
        <img
          src="./assets/pixel_moon.png"
          alt="نشان هایپرفوکوس"
          width="36"
          height="36"
          class="pixel-art"
        />
      </div>
      <div class="brand-text">
        <h1>هایپرفوکوس</h1>
        <p class="version-tag">نسخه آزمایشی ۰.۰.۲</p>
      </div>
    </div>

    <nav class="nav-list">
      {#each navItems as item}
        <button
          type="button"
          class="nav-item"
          class:active={activeSection === item.id}
          aria-current={activeSection === item.id ? 'page' : undefined}
          onclick={() => (activeSection = item.id)}
        >
          <Icon name={item.icon} size={17} />
          <span>{item.label}</span>
        </button>
      {/each}
    </nav>

    <div class="sidebar-footer">
      <div class="engine-pill" class:demo={diag?.isPreviewMock}>
        <span class="dot"></span>
        <span>{diag?.isPreviewMock ? 'پیش‌نمایش مرورگر' : 'موتور بومی فعال'}</span>
      </div>

      {#if diag}
        <dl class="mini-facts tabular">
          <div>
            <dt>شناسه پردازش</dt>
            <dd>{diag.pid > 0 ? toPersianDigits(diag.pid) : 'نمایشی'}</dd>
          </div>
          <div>
            <dt>مدت اجرا</dt>
            <dd>{formatUptime(diag.uptimeMs)}</dd>
          </div>
          <div>
            <dt>پردازش WebView2</dt>
            <dd>{formatCount(diag.webview2ProcessCount)}</dd>
          </div>
        </dl>
      {/if}
    </div>
  </aside>

  <main class="content">
    <header class="topbar">
      <div>
        <h2>
          {#if activeSection === 'status'}
            وضعیت برنامه و چرخه حیات
          {:else if activeSection === 'performance'}
            مصرف منابع و ارزیابی اهداف مهندسی
          {:else if activeSection === 'experiments'}
            آزمایش‌های بومی ویندوز و پایداری حافظه
          {:else}
            نتایج، گزارش‌ها و عیب‌یابی
          {/if}
        </h2>
        <p class="subtitle">
          پایش معماری ترکیبی Rust + Tauri v2 (رهایی کامل WebView2 هنگام بستن پنجره و صفحه تمرکز بومی Win32)
        </p>
      </div>

      <div class="topbar-actions">
        <label class="toggle-chip">
          <input type="checkbox" bind:checked={livePolling} />
          <span>به‌روزرسانی ۲ ثانیه‌ای</span>
        </label>
        <button
          type="button"
          class="btn btn-secondary"
          disabled={busyRefresh}
          onclick={() => refreshAll()}
        >
          <Icon name="refresh" size={16} />
          <span>{busyRefresh ? 'در حال خواندن...' : 'به‌روزرسانی'}</span>
        </button>
      </div>
    </header>

    {#if diag?.isPreviewMock}
      <div class="banner banner-warn" role="status">
        <Icon name="warn" size={18} />
        <div>
          <strong>حالت پیش‌نمایش مرورگر (داده‌های نمایشی)</strong>
          <p>
            این نسخه صرفاً برای بررسی رابط کاربری فارسی در مرورگر است. مقادیر حافظه، پردازنده و
            آزمایش‌ها شبیه‌سازی شده‌اند و هیچ هدفی تا زمان اجرای باینری واقعی در ویندوز «تأییدشده»
            محسوب نمی‌شود.
          </p>
        </div>
      </div>
    {/if}

    {#if statusNotice}
      <div
        class="banner"
        class:banner-info={statusNotice.tone === 'info'}
        class:banner-success={statusNotice.tone === 'success'}
        class:banner-warn={statusNotice.tone === 'warn'}
        class:banner-error={statusNotice.tone === 'error'}
        role="status"
      >
        <Icon
          name={statusNotice.tone === 'success'
            ? 'check'
            : statusNotice.tone === 'error' || statusNotice.tone === 'warn'
              ? 'warn'
              : 'shield'}
          size={17}
        />
        <span>{statusNotice.text}</span>
        <button
          type="button"
          class="banner-close"
          aria-label="بستن اعلان"
          onclick={() => (statusNotice = null)}
        >
          ×
        </button>
      </div>
    {/if}

    {#if loading || !diag}
      <section class="panel">
        <p class="muted">در حال دریافت وضعیت اولیه موتور برنامه...</p>
      </section>
    {:else if activeSection === 'status'}
      <section class="status-grid">
        <article class="panel panel-elevated">
          <div class="panel-head">
            <h3>وضعیت موتور برنامه</h3>
            <span class="badge badge-success">
              {diag.launchedInBackground ? 'شروع در پس‌زمینه' : 'شروع با داشبورد'}
            </span>
          </div>
          <dl class="kv-list tabular">
            <div>
              <dt>بستر اجرا</dt>
              <dd><span dir="ltr">{diag.platform}</span></dd>
            </div>
            <div>
              <dt>شناسه پردازش (PID)</dt>
              <dd>{diag.pid > 0 ? toPersianDigits(diag.pid) : 'نمایشی (مرورگر)'}</dd>
            </div>
            <div>
              <dt>مدت زمان اجرا</dt>
              <dd>{formatUptime(diag.uptimeMs)}</dd>
            </div>
            <div>
              <dt>حالت سینی سیستم</dt>
              <dd>بستن پنجره، WebView2 را آزاد می‌کند و موتور Rust فعال می‌ماند</dd>
            </div>
          </dl>
        </article>

        <article class="panel">
          <div class="panel-head">
            <h3>وضعیت رابط گرافیکی (WebView2)</h3>
            <span class="badge badge-accent">
              {diag.dashboardOpen ? 'داشبورد باز' : 'داشبورد بسته'}
            </span>
          </div>
          <dl class="kv-list tabular">
            <div>
              <dt>دفعات باز / بسته شدن</dt>
              <dd>
                {toPersianDigits(diag.dashboardOpenCount)} باز · {toPersianDigits(
                  diag.dashboardCloseCount,
                )} بسته
              </dd>
            </div>
            <div>
              <dt>زمان آخرین ساخت داشبورد</dt>
              <dd>{formatMs(diag.lastDashboardCreationMs)}</dd>
            </div>
            <div>
              <dt>آخرین زمان خروج WebView2</dt>
              <dd>{formatMs(diag.webview2LastShutdownMs)}</dd>
            </div>
            <div>
              <dt>پردازش‌های WebView2 این برنامه</dt>
              <dd>{formatCount(diag.webview2ProcessCount)}</dd>
            </div>
          </dl>
        </article>
      </section>

      <section class="panel">
        <div class="panel-head">
          <h3>تفکیک لحظه‌ای حافظه: میزبان Rust در برابر WebView2</h3>
          <span class="muted tabular">
            میزبان: {formatMb(diag.hostMemory.privateWorkingSetBytes)} · WebView2: {formatMb(
              diag.webview2Memory.privateWorkingSetBytes,
            )}
          </span>
        </div>
        <div class="split-bar" aria-label="نسبت حافظه میزبان به WebView2">
          <div class="split-host" style:width={`${Math.max(4, hostSharePct)}%`}></div>
          <div
            class="split-wv2"
            style:width={`${Math.max(0, 100 - Math.max(4, hostSharePct))}%`}
          ></div>
        </div>
        <div class="split-legend">
          <span><i class="swatch swatch-host"></i>پروسه میزبان Rust (بخش ماندگار در Tray)</span>
          <span>
            <i class="swatch swatch-wv2"></i>پردازش‌های WebView2 (بخش موقت؛ آزادشده پس از بستن
            داشبورد)
          </span>
        </div>
      </section>

      <section class="panel">
        <div class="panel-head">
          <h3>دسترسی سریع به آزمایش‌ها</h3>
          <span class="muted">تمام آزمایش‌ها داوطلبانه و با کنترل کامل کاربر اجرا می‌شوند</span>
        </div>
        <div class="action-row">
          <button
            type="button"
            class="btn btn-primary"
            disabled={busyOverlay}
            onclick={handleTriggerOverlay}
          >
            <Icon name="overlay" size={16} />
            <span>{busyOverlay ? 'در حال نمایش...' : 'آزمایش صفحه تمرکز'}</span>
          </button>
          <button
            type="button"
            class="btn btn-secondary"
            disabled={busyForeground}
            onclick={handleToggleForeground}
          >
            <Icon name="eye" size={16} />
            <span>
              {diag.foregroundMonitoringEnabled
                ? 'توقف شناسایی برنامه فعال'
                : 'آزمایش شناسایی برنامه فعال'}
            </span>
          </button>
          <button
            type="button"
            class="btn btn-secondary"
            disabled={busyProbe}
            onclick={handleMemoryProbe}
          >
            <Icon name="memory" size={16} />
            <span>آزمایش مصرف حافظه</span>
          </button>
          <button
            type="button"
            class="btn btn-secondary"
            onclick={() => (activeSection = 'experiments')}
          >
            <Icon name="benchmark" size={16} />
            <span>اجرای آزمایش ۵۰ مرحله‌ای</span>
          </button>
        </div>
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
              <dt>حافظه اختصاصی فعال (Private Working Set)</dt>
              <dd>{formatMb(diag.hostMemory.privateWorkingSetBytes)}</dd>
            </div>
            <div>
              <dt>حافظه تخصیص‌یافته (Private Bytes)</dt>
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
              <dt>مجموع Private Working Set</dt>
              <dd>{formatMb(diag.webview2Memory.privateWorkingSetBytes)}</dd>
            </div>
            <div>
              <dt>مجموع Private Bytes</dt>
              <dd>{formatMb(diag.webview2Memory.privateBytes)}</dd>
            </div>
            <div>
              <dt>زمان آخرین خروج کامل پس از بستن پنجره</dt>
              <dd>{formatMs(diag.webview2LastShutdownMs)}</dd>
            </div>
            <div>
              <dt>آخرین تأخیر نخستین ترسیم صفحه تمرکز بومی</dt>
              <dd>{formatMs(diag.lastOverlayFirstPaintMs)}</dd>
            </div>
          </dl>
          <p class="footnote">
            شمارش WebView2 با ردیابی PIDهای مشاهده‌شده از ریشه پردازش همین برنامه انجام می‌شود تا نه
            مرورگر Edge دخالت کند و نه خروج زودهنگام پروسه والد باعث ثبت موفقیت کاذب شود.
          </p>
        </article>
      </section>

      <section class="panel">
        <div class="panel-head">
          <h3>ارزیابی اهداف مهندسی نسخه ۰.۰.۲</h3>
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
            <tbody class="tabular">
              {#each diag.targetEvaluations as item}
                <tr>
                  <td>{item.labelFa}</td>
                  <td>{item.targetDescriptionFa}</td>
                  <td>
                    {#if item.measuredValue !== null}
                      {toPersianDigits(item.measuredValue.toFixed(2))} {item.unit}
                    {:else}
                      —
                    {/if}
                  </td>
                  <td>
                    <span
                      class="badge"
                      class:badge-success={item.status === 'pass'}
                      class:badge-danger={item.status === 'fail'}
                      class:badge-warn={item.status === 'unavailable'}
                      class:badge-muted={item.status === 'untested'}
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
    {:else if activeSection === 'experiments'}
      <section class="exp-stack">
        <article class="panel panel-elevated">
          <div class="exp-header">
            <div class="exp-title">
              <img
                src="./assets/pixel_lock.png"
                alt="نشان صفحه تمرکز"
                width="42"
                height="42"
                class="pixel-art art-frame"
              />
              <div>
                <h3>آزمایش صفحه تمرکز بومی (Native Win32 Overlay)</h3>
                <p class="muted">
                  نمایش پنجره بومی Win32 مستقل از WebView2 روی تمام مانیتورها با احترام به DPI،
                  پشتیبانی کامل از <code class="ltr-inline" dir="ltr">Esc</code>،
                  <code class="ltr-inline" dir="ltr">Alt+F4</code>، دکمه بستن و خروج خودکار پس از ۵
                  ثانیه. هیچ برنامه‌ای مسدود یا بسته نمی‌شود.
                </p>
              </div>
            </div>
            <button
              type="button"
              class="btn btn-primary"
              disabled={busyOverlay}
              onclick={handleTriggerOverlay}
            >
              <Icon name="overlay" size={16} />
              <span>{busyOverlay ? 'در حال نمایش صفحه...' : 'اجرای آزمایش صفحه تمرکز'}</span>
            </button>
          </div>

          <dl class="inline-metrics tabular">
            <div>
              <dt>تعداد مانیتورها</dt>
              <dd>{formatCount(lastOverlay?.monitorCount ?? diag.lastOverlayMonitorCount)}</dd>
            </div>
            <div>
              <dt>زمان ساخت پنجره</dt>
              <dd>{formatMs(lastOverlay?.creationMs ?? diag.lastOverlayCreationMs)}</dd>
            </div>
            <div>
              <dt>تأخیر نخستین ترسیم</dt>
              <dd>{formatMs(lastOverlay?.firstPaintMs ?? diag.lastOverlayFirstPaintMs)}</dd>
            </div>
            <div>
              <dt>دلیل آخرین خروج</dt>
              <dd>{lastOverlay ? dismissReasonLabel(lastOverlay.dismissReason) : 'ثبت نشده'}</dd>
            </div>
          </dl>
        </article>

        <article class="panel">
          <div class="exp-header">
            <div class="exp-title">
              <img
                src="./assets/pixel_plan.png"
                alt="نشان شناسایی برنامه"
                width="42"
                height="42"
                class="pixel-art art-frame"
              />
              <div>
                <h3>آزمایش شناسایی برنامه فعال (رویدادمحور)</h3>
                <p class="muted">
                  با استفاده از <code class="ltr-inline" dir="ltr">SetWinEventHook</code> بدون حلقه
                  Polling؛ فقط نام فایل اجرایی نمایش داده می‌شود و هیچ عنوان پنجره، متن، کلید
                  صفحه‌کلید، اسکرین‌شات یا تاریخچه‌ای ذخیره نمی‌شود.
                </p>
              </div>
            </div>
            <button
              type="button"
              class="btn"
              class:btn-primary={!diag.foregroundMonitoringEnabled}
              class:btn-danger={diag.foregroundMonitoringEnabled}
              disabled={busyForeground}
              onclick={handleToggleForeground}
            >
              <Icon name="eye" size={16} />
              <span>
                {diag.foregroundMonitoringEnabled ? 'خاموش کردن پایش' : 'روشن کردن پایش'}
              </span>
            </button>
          </div>

          <div class="fg-box">
            {#if !diag.foregroundMonitoringEnabled}
              <span class="muted">پایش برنامه فعال خاموش است. برای آزمایش، آن را روشن کنید.</span>
            {:else if diag.currentForeground}
              <div class="fg-reading">
                <span class="badge badge-success">
                  {foregroundKindLabel(diag.currentForeground.appKind)}
                </span>
                <code class="mono-val" dir="auto">{diag.currentForeground.executableName}</code>
                {#if diag.isPreviewMock}
                  <span class="badge badge-warn">داده نمایشی</span>
                {/if}
              </div>
            {:else}
              <span class="muted">پایش فعال است؛ برای مشاهده تغییر، به یک پنجره دیگر بروید.</span>
            {/if}
          </div>
        </article>

        <article class="panel">
          <div class="exp-header">
            <div class="exp-title">
              <img
                src="./assets/pixel_timer.png"
                alt="نشان آزمایش چرخه‌ای"
                width="42"
                height="42"
                class="pixel-art art-frame"
              />
              <div>
                <h3>آزمایش ۵۰ مرحله‌ای باز و بسته شدن داشبورد</h3>
                <p class="muted">
                  پنجره داشبورد به‌صورت متوالی ساخته و کاملاً تخریب می‌شود تا رهایی حافظه WebView2،
                  ثبات Handleها و اشیای GDI/USER و CPU بیکار پس از پایان بررسی شود. قابل لغو از
                  داشبورد یا منوی سینی سیستم.
                </p>
              </div>
            </div>

            <div class="bench-controls">
              <select
                aria-label="تعداد چرخه‌ها"
                bind:value={selectedCycles}
                disabled={benchmarkRunning}
                class="select-input"
              >
                <option value={50}>۵۰ چرخه (استاندارد)</option>
                <option value={25}>۲۵ چرخه</option>
                <option value={10}>۱۰ چرخه (سریع)</option>
              </select>

              {#if benchmarkRunning}
                <button type="button" class="btn btn-danger" onclick={handleCancelBenchmark}>
                  <Icon name="stop" size={16} />
                  <span>لغو آزمایش</span>
                </button>
              {:else}
                <button
                  type="button"
                  class="btn btn-primary"
                  disabled={busyBenchmark}
                  onclick={handleStartBenchmark}
                >
                  <Icon name="benchmark" size={16} />
                  <span>اجرای آزمایش</span>
                </button>
              {/if}
            </div>
          </div>

          {#if benchmark}
            <div class="progress-block">
              <div class="progress-meta tabular">
                <span>وضعیت: {benchmarkStateLabel(benchmark.state)}</span>
                <span>
                  {toPersianDigits(benchmark.completedCycles)} از {toPersianDigits(
                    benchmark.plannedCycles,
                  )} چرخه ({toPersianDigits(benchmarkProgressPct)}٪)
                </span>
              </div>
              <div class="progress-track">
                <div class="progress-fill" style:width={`${benchmarkProgressPct}%`}></div>
              </div>
            </div>

            <dl class="inline-metrics tabular">
              <div>
                <dt>حافظه اولیه میزبان (WS / Bytes)</dt>
                <dd>
                  {formatMb(benchmark.milestones.initialHostPrivateWsBytes)} · {formatMb(
                    benchmark.milestones.initialHostPrivateBytes,
                  )}
                </dd>
              </div>
              <div>
                <dt>پس از نخستین بستن (WS)</dt>
                <dd>{formatMb(benchmark.milestones.afterFirstClosePrivateWsBytes)}</dd>
              </div>
              <div>
                <dt>پس از چرخه ۱۰ (WS)</dt>
                <dd>{formatMb(benchmark.milestones.afterCycle10PrivateWsBytes)}</dd>
              </div>
              <div>
                <dt>پس از چرخه ۲۵ (WS)</dt>
                <dd>{formatMb(benchmark.milestones.afterCycle25PrivateWsBytes)}</dd>
              </div>
              <div>
                <dt>پس از چرخه ۵۰ (WS / Bytes)</dt>
                <dd>
                  {formatMb(benchmark.milestones.afterCycle50PrivateWsBytes)} · {formatMb(
                    benchmark.milestones.afterCycle50PrivateBytes,
                  )}
                </dd>
              </div>
              <div>
                <dt>رشد حافظه ۱۰ تا ۵۰ (WS / Bytes)</dt>
                <dd>
                  {formatSignedMb(benchmark.milestones.growth10To50Bytes)} · {formatSignedMb(
                    benchmark.milestones.growth10To50PrivateBytes,
                  )}
                </dd>
              </div>
              <div>
                <dt>تغییر Handle (کل / ۱۰ تا ۵۰)</dt>
                <dd>
                  {formatSignedCount(benchmark.milestones.handleDeltaInitialToEnd)} · {formatSignedCount(
                    benchmark.milestones.handleDelta10To50,
                  )}
                </dd>
              </div>
              <div>
                <dt>تغییر GDI / USER · Handle پس از ۳ ثانیه</dt>
                <dd>
                  {formatSignedCount(benchmark.milestones.gdiDeltaInitialToEnd)} / {formatSignedCount(
                    benchmark.milestones.userDeltaInitialToEnd,
                  )} · {formatCount(benchmark.milestones.postSettleHandleCount)}
                </dd>
              </div>
              <div>
                <dt>بیشینه خروج WebView2</dt>
                <dd>{formatMs(benchmark.milestones.maxWebview2ShutdownMs)}</dd>
              </div>
              <div>
                <dt>CPU بیکار پس از آزمایش (Tray)</dt>
                <dd>{formatPercent(benchmark.milestones.postSettleIdleCpuPercent)}</dd>
              </div>
            </dl>
          {/if}
        </article>
      </section>
    {:else}
      <section class="panel">
        <div class="panel-head">
          <h3>خروجی گزارش و ابزار عیب‌یابی</h3>
          <span class="muted">
            دیالوگ ذخیره در پروسه کمکی ایزوله اجرا می‌شود تا حافظه میزبان افزایش نیابد
          </span>
        </div>
        <div class="action-row">
          <button
            type="button"
            class="btn btn-primary"
            disabled={busyExport !== null}
            onclick={() => handleExport('csv')}
          >
            <Icon name="download" size={16} />
            <span>{busyExport === 'csv' ? 'در حال ذخیره...' : 'ذخیره گزارش CSV'}</span>
          </button>
          <button
            type="button"
            class="btn btn-secondary"
            disabled={busyExport !== null}
            onclick={() => handleExport('json')}
          >
            <Icon name="download" size={16} />
            <span>{busyExport === 'json' ? 'در حال ذخیره...' : 'ذخیره گزارش JSON'}</span>
          </button>
          <button type="button" class="btn btn-secondary" onclick={handleCopyDiagnostics}>
            <Icon name={copiedFeedback ? 'check' : 'copy'} size={16} />
            <span>{copiedFeedback ? 'کپی شد' : 'کپی اطلاعات عیب‌یابی'}</span>
          </button>
        </div>
      </section>

      <section class="panel">
        <div class="panel-head">
          <h3>مشاهده نتایج چرخه‌های آزمایش</h3>
          <span class="muted tabular">
            {toPersianDigits(benchmark?.samples.length ?? 0)} نمونه ثبت‌شده
          </span>
        </div>

        {#if !benchmark || benchmark.samples.length === 0}
          <div class="empty-state">
            <p>هنوز چرخه‌ای اجرا نشده است. از بخش «آزمایش‌های بومی» آزمایش ۵۰ مرحله‌ای را اجرا کنید.</p>
          </div>
        {:else}
          <div class="table-wrap table-scroll">
            <table class="data-table">
              <thead>
                <tr>
                  <th>چرخه</th>
                  <th>ساخت پنجره</th>
                  <th>میزبان WS (بسته)</th>
                  <th>میزبان Bytes (بسته)</th>
                  <th>WebView2 (باز/بسته)</th>
                  <th>خروج WebView2</th>
                  <th>Handle</th>
                  <th>GDI / USER</th>
                  <th>خطا</th>
                </tr>
              </thead>
              <tbody class="tabular">
                {#each benchmark.samples as row}
                  <tr>
                    <td>{toPersianDigits(row.cycle)}</td>
                    <td>{formatMs(row.dashboardCreationMs)}</td>
                    <td>{formatMb(row.closedHostPrivateWsBytes)}</td>
                    <td>{formatMb(row.closedHostPrivateBytes)}</td>
                    <td>
                      {formatCount(row.openWebview2ProcessCount)} / {formatCount(
                        row.closedWebview2ProcessCount,
                      )}
                    </td>
                    <td>{formatMs(row.webview2ShutdownMs)}</td>
                    <td>{formatCount(row.closedHandleCount)}</td>
                    <td>
                      {formatCount(row.closedGdiObjectCount)} / {formatCount(
                        row.closedUserObjectCount,
                      )}
                    </td>
                    <td class={row.error ? 'text-danger' : 'muted'}>{row.error ?? '—'}</td>
                  </tr>
                {/each}
              </tbody>
            </table>
          </div>
        {/if}
      </section>

      <section class="panel">
        <div class="panel-head">
          <h3>رویدادهای تشخیصی اخیر</h3>
          <span class="muted tabular">حداکثر ۵۰ رویداد در حافظه</span>
        </div>
        <div class="log-box">
          {#if logs.length === 0}
            <p class="muted">رویدادی ثبت نشده است.</p>
          {:else}
            {#each [...logs].reverse() as entry}
              <div class="log-row">
                <span class="log-time tabular">{formatUptime(entry.uptimeMs)}</span>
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
          {/if}
        </div>
      </section>
    {/if}
  </main>
</div>

{#if previewOverlayOpen}
  <div class="preview-overlay" role="dialog" aria-modal="true" aria-label="پیش‌نمایش صفحه تمرکز">
    <div class="preview-overlay-card">
      <div class="brand-badge large">
        <img
          src="./assets/pixel_moon.png"
          alt="نشان هایپرفوکوس"
          width="48"
          height="48"
          class="pixel-art"
        />
      </div>
      <h2>آزمایش صفحه تمرکز بومی هایپرفوکوس</h2>
      <p class="muted">
        پیش‌نمایش مرورگر — در نسخه واقعی ویندوز این صفحه با پنجره بومی Win32 و بدون WebView2 روی
        تمام مانیتورها نمایش داده می‌شود.
      </p>
      <p class="overlay-countdown tabular">
        خروج خودکار تا {toPersianDigits(previewOverlaySeconds)} ثانیه دیگر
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
    grid-template-columns: 244px minmax(0, 1fr);
    min-height: 100vh;
    background: var(--bg);
    color: var(--ink);
  }

  .sidebar {
    background: var(--surface);
    border-inline-end: 1px solid var(--border);
    padding: 20px 16px;
    display: flex;
    flex-direction: column;
    gap: 20px;
  }

  .brand {
    display: flex;
    align-items: center;
    gap: 12px;
    padding-bottom: 16px;
    border-bottom: 1px solid var(--border);
  }

  .brand-badge {
    width: 46px;
    height: 46px;
    border-radius: var(--radius-md);
    background: var(--accent-container);
    border: 1px solid var(--border-strong);
    display: grid;
    place-items: center;
    flex-shrink: 0;
  }

  .brand-badge.large {
    width: 64px;
    height: 64px;
    margin-inline: auto;
  }

  .brand-text h1 {
    margin: 0;
    font-size: 17px;
    font-weight: 700;
    line-height: 1.3;
  }

  .version-tag {
    margin: 2px 0 0;
    font-size: 12px;
    color: var(--subtle);
  }

  .nav-list {
    display: flex;
    flex-direction: column;
    gap: 6px;
  }

  .nav-item {
    display: flex;
    align-items: center;
    gap: 10px;
    width: 100%;
    padding: 10px 12px;
    border: 1px solid transparent;
    border-radius: var(--radius-md);
    background: transparent;
    color: var(--subtle);
    cursor: pointer;
    text-align: start;
    transition:
      background var(--transition-fast),
      color var(--transition-fast),
      border-color var(--transition-fast);
  }

  .nav-item:hover {
    background: var(--surface-elevated);
    color: var(--ink);
  }

  .nav-item.active {
    background: var(--accent-container);
    border-color: var(--border-strong);
    color: var(--accent);
    font-weight: 600;
  }

  .sidebar-footer {
    margin-top: auto;
    padding-top: 16px;
    border-top: 1px solid var(--border);
    display: flex;
    flex-direction: column;
    gap: 12px;
  }

  .engine-pill {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    padding: 6px 10px;
    border-radius: var(--radius-pill);
    background: var(--success-container);
    color: var(--success);
    font-size: 12px;
    font-weight: 600;
    width: fit-content;
  }

  .engine-pill.demo {
    background: var(--warning-container);
    color: var(--warning);
  }

  .dot {
    width: 7px;
    height: 7px;
    border-radius: 50%;
    background: currentColor;
  }

  .mini-facts {
    margin: 0;
    display: flex;
    flex-direction: column;
    gap: 6px;
    font-size: 12px;
  }

  .mini-facts div {
    display: flex;
    justify-content: space-between;
    gap: 8px;
  }

  .mini-facts dt {
    color: var(--subtle);
  }

  .mini-facts dd {
    margin: 0;
    color: var(--ink);
    font-weight: 600;
  }

  .content {
    padding: 24px 28px;
    display: flex;
    flex-direction: column;
    gap: 18px;
    min-width: 0;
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
    font-size: 13px;
  }

  .topbar-actions {
    display: flex;
    align-items: center;
    gap: 10px;
    flex-wrap: wrap;
  }

  .toggle-chip {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    padding: 7px 12px;
    border-radius: var(--radius-md);
    background: var(--surface);
    border: 1px solid var(--border);
    color: var(--subtle);
    font-size: 13px;
    cursor: pointer;
  }

  .toggle-chip input {
    accent-color: var(--accent);
  }

  .banner {
    display: flex;
    align-items: flex-start;
    gap: 10px;
    padding: 12px 14px;
    border-radius: var(--radius-md);
    border: 1px solid var(--border);
    font-size: 13px;
  }

  .banner p {
    margin: 2px 0 0;
    color: var(--ink);
  }

  .banner-info {
    background: var(--accent-container);
    border-color: var(--border-strong);
    color: var(--accent);
  }

  .banner-success {
    background: var(--success-container);
    border-color: #1f6b55;
    color: var(--success);
  }

  .banner-warn {
    background: var(--warning-container);
    border-color: #6b4e1c;
    color: var(--warning);
  }

  .banner-error {
    background: var(--danger-container);
    border-color: #6e2b36;
    color: var(--danger);
  }

  .banner-close {
    margin-inline-start: auto;
    border: 0;
    background: transparent;
    color: inherit;
    font-size: 18px;
    line-height: 1;
    cursor: pointer;
    padding: 0 4px;
  }

  .status-grid {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 16px;
  }

  .exp-stack {
    display: flex;
    flex-direction: column;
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

  .panel-head h3,
  .exp-title h3 {
    margin: 0;
    font-size: 15px;
    font-weight: 700;
  }

  .exp-header {
    display: flex;
    align-items: flex-start;
    justify-content: space-between;
    gap: 16px;
    flex-wrap: wrap;
  }

  .exp-title {
    display: flex;
    align-items: flex-start;
    gap: 12px;
    max-width: 68ch;
  }

  .exp-title p {
    margin: 4px 0 0;
    font-size: 13px;
  }

  .art-frame {
    background: var(--inset);
    border: 1px solid var(--border);
    border-radius: var(--radius-md);
    padding: 4px;
    flex-shrink: 0;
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
    border-bottom: 1px solid rgba(38, 54, 84, 0.55);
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
    font-size: 12px;
  }

  .inline-metrics dd {
    margin: 4px 0 0;
    font-weight: 700;
    font-size: 13.5px;
  }

  .split-bar {
    display: flex;
    height: 12px;
    border-radius: var(--radius-pill);
    overflow: hidden;
    background: var(--inset);
    border: 1px solid var(--border);
  }

  .split-host {
    background: var(--success);
  }

  .split-wv2 {
    background: var(--accent);
  }

  .split-legend {
    display: flex;
    gap: 18px;
    flex-wrap: wrap;
    font-size: 12px;
    color: var(--subtle);
  }

  .swatch {
    display: inline-block;
    width: 10px;
    height: 10px;
    border-radius: 3px;
    margin-inline-end: 6px;
    vertical-align: middle;
  }

  .swatch-host {
    background: var(--success);
  }

  .swatch-wv2 {
    background: var(--accent);
  }

  .action-row,
  .bench-controls {
    display: flex;
    align-items: center;
    gap: 10px;
    flex-wrap: wrap;
  }

  .btn {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    padding: 9px 14px;
    border-radius: var(--radius-md);
    border: 1px solid var(--border);
    font-weight: 600;
    font-size: 13px;
    cursor: pointer;
    transition:
      background var(--transition-fast),
      border-color var(--transition-fast),
      transform var(--transition-fast);
  }

  .btn:disabled {
    opacity: 0.55;
    cursor: not-allowed;
  }

  .btn-primary {
    background: var(--accent);
    border-color: var(--accent);
    color: var(--on-accent);
  }

  .btn-primary:hover:not(:disabled) {
    filter: brightness(1.06);
  }

  .btn-secondary {
    background: var(--inset);
    border-color: var(--border-strong);
    color: var(--ink);
  }

  .btn-secondary:hover:not(:disabled) {
    background: var(--accent-container);
  }

  .btn-danger {
    background: var(--danger-container);
    border-color: var(--danger);
    color: var(--danger);
  }

  .btn-danger:hover:not(:disabled) {
    filter: brightness(1.08);
  }

  .select-input {
    background: var(--inset);
    border: 1px solid var(--border-strong);
    border-radius: var(--radius-md);
    color: var(--ink);
    padding: 8px 12px;
    font-size: 13px;
  }

  .badge {
    display: inline-flex;
    align-items: center;
    padding: 3px 10px;
    border-radius: var(--radius-pill);
    font-size: 12px;
    font-weight: 600;
    border: 1px solid transparent;
  }

  .badge-accent {
    background: var(--accent-container);
    color: var(--accent);
    border-color: var(--border-strong);
  }

  .badge-success {
    background: var(--success-container);
    color: var(--success);
    border-color: #1f6b55;
  }

  .badge-warn {
    background: var(--warning-container);
    color: var(--warning);
    border-color: #6b4e1c;
  }

  .badge-danger {
    background: var(--danger-container);
    color: var(--danger);
    border-color: #6e2b36;
  }

  .badge-muted {
    background: var(--inset);
    color: var(--subtle);
    border-color: var(--border);
  }

  .fg-box {
    background: var(--code-bg);
    border: 1px solid var(--border);
    border-radius: var(--radius-md);
    padding: 12px 14px;
  }

  .fg-reading {
    display: flex;
    align-items: center;
    gap: 12px;
    flex-wrap: wrap;
  }

  .mono-val {
    font-family: var(--font-mono);
    font-size: 13px;
    color: var(--ink);
    unicode-bidi: plaintext;
  }

  .progress-block {
    display: flex;
    flex-direction: column;
    gap: 6px;
  }

  .progress-meta {
    display: flex;
    justify-content: space-between;
    font-size: 12px;
    color: var(--subtle);
  }

  .progress-track {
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
    z-index: 1;
  }

  .data-table tr:last-child td {
    border-bottom: 0;
  }

  .log-box {
    background: var(--code-bg);
    border: 1px solid var(--border);
    border-radius: var(--radius-md);
    padding: 12px;
    max-height: 240px;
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

  .empty-state {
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

  .text-danger {
    color: var(--danger);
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

  @media (max-width: 960px) {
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
