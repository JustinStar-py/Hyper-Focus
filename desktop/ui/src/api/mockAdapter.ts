import type {
  BackendAdapter,
  BenchmarkCycleSample,
  BenchmarkReport,
  DiagnosticEntry,
  ExportFormat,
  ExportReportResult,
  ForegroundAppInfo,
  OverlayExperimentResult,
  ProcessDiagnostics,
  TargetEvaluation,
} from '../contracts/types';

// Sentinel verified by CI to prove this module is never included in production bundles.
export const MOCK_ADAPTER_SENTINEL = '__HYPERFOCUS_PREVIEW_MOCK_ONLY__';

const MB = 1024 * 1024;
const bootTime = Date.now();

let fgEnabled = false;
let fgTimer: ReturnType<typeof setInterval> | null = null;
let fgIndex = 0;
let benchTimer: ReturnType<typeof setInterval> | null = null;
let benchCancelled = false;

const demoApps: Array<{ name: string; kind: ForegroundAppInfo['appKind']; note: string | null }> = [
  { name: 'Code.exe (داده نمایشی)', kind: 'win32', note: 'demo_preview' },
  { name: 'chrome.exe (داده نمایشی)', kind: 'win32', note: 'demo_preview' },
  { name: 'Microsoft.WindowsCalculator_8wekyb3d8bbwe!App (داده نمایشی)', kind: 'packaged_msix', note: 'demo_preview' },
  { name: 'غیرقابل دسترسی — سطح دسترسی بالاتر (داده نمایشی)', kind: 'inaccessible', note: 'demo_uipi' },
];

let currentForeground: ForegroundAppInfo | null = null;
let lastOverlay: OverlayExperimentResult | null = null;

const fgListeners = new Set<(info: ForegroundAppInfo) => void>();
const overlayListeners = new Set<(res: OverlayExperimentResult) => void>();
const benchmarkListeners = new Set<(rep: BenchmarkReport) => void>();
const sectionListeners = new Set<(section: string) => void>();

const logs: DiagnosticEntry[] = [
  {
    uptimeMs: 0,
    level: 'INFO',
    category: 'preview',
    message: `حالت پیش‌نمایش مرورگر فعال است (${MOCK_ADAPTER_SENTINEL}). مقادیر نمایش‌داده‌شده صرفاً نمونه هستند.`,
  },
  {
    uptimeMs: 180,
    level: 'INFO',
    category: 'lifecycle',
    message: 'ساخت پنجره داشبورد شبیه‌سازی شد (داده‌های نمایشی).',
  },
];

let benchmarkReport: BenchmarkReport = {
  schemaVersion: 1,
  appVersion: '0.0.1',
  isPreviewMock: true,
  state: 'idle',
  plannedCycles: 50,
  completedCycles: 0,
  startedAtUptimeMs: 0,
  finishedAtUptimeMs: null,
  milestones: {
    initialHostPrivateWsBytes: null,
    initialHostPrivateBytes: null,
    initialHandleCount: null,
    afterFirstClosePrivateWsBytes: null,
    afterCycle10PrivateWsBytes: null,
    afterCycle25PrivateWsBytes: null,
    afterCycle50PrivateWsBytes: null,
    growth10To50Bytes: null,
    handleDeltaInitialToEnd: null,
    maxWebview2ShutdownMs: null,
    errorCount: 0,
  },
  samples: [],
  targetEvaluations: [],
  notes: ['داده‌های پیش‌نمایش مرورگر واقعی نیستند و فقط برای بررسی تجربه کاربری تولید شده‌اند.'],
};

function uptimeNow(): number {
  return Math.max(0, Date.now() - bootTime);
}

function pushLog(level: string, category: string, message: string): void {
  if (logs.length >= 50) logs.shift();
  logs.push({ uptimeMs: uptimeNow(), level, category, message });
}

function buildDemoTargets(): TargetEvaluation[] {
  return [
    {
      id: 'tray_initial_ram',
      labelFa: 'حافظه اولیه در حالت Tray',
      targetDescriptionFa: 'کمتر از ۱۸ مگابایت (شروع با --background)',
      measuredValue: null,
      unit: 'MB',
      status: 'untested',
      noteFa: 'در پیش‌نمایش مرورگر سنجیده نمی‌شود — نیازمند اجرای واقعی در ویندوز.',
    },
    {
      id: 'after_close_ram',
      labelFa: 'حافظه پس از بستن داشبورد',
      targetDescriptionFa: 'کمتر از ۲۵ مگابایت',
      measuredValue: null,
      unit: 'MB',
      status: 'untested',
      noteFa: 'نیازمند اجرای واقعی باینری ویندوز است.',
    },
    {
      id: 'webview2_shutdown',
      labelFa: 'زمان خروج پردازش‌های WebView2',
      targetDescriptionFa: 'کمتر از ۱۰ ثانیه',
      measuredValue: null,
      unit: 'ms',
      status: 'untested',
      noteFa: 'در محیط مرورگر رانتایم WebView2 وجود ندارد.',
    },
    {
      id: 'idle_cpu',
      labelFa: 'مصرف پردازنده در حالت بیکار',
      targetDescriptionFa: 'کمتر از ۰.۱ درصد',
      measuredValue: null,
      unit: '%',
      status: 'untested',
      noteFa: 'تنها در اجرای بومی ویندوز قابل اندازه‌گیری است.',
    },
    {
      id: 'growth_10_to_50',
      labelFa: 'رشد حافظه بین چرخه ۱۰ تا ۵۰',
      targetDescriptionFa: 'کمتر از ۵ مگابایت',
      measuredValue: null,
      unit: 'MB',
      status: 'untested',
      noteFa: 'داده‌های شبیه‌سازی‌شده هرگز به‌عنوان تأیید هدف ثبت نمی‌شوند.',
    },
    {
      id: 'resource_leaks',
      labelFa: 'عدم نشت پیوسته منابع (Handle)',
      targetDescriptionFa: 'رشد Handle کمتر از ۵۰ و بدون خطا در ۵۰ چرخه',
      measuredValue: null,
      unit: 'handles',
      status: 'untested',
      noteFa: 'نیازمند اجرای آزمایش ۵۰ مرحله‌ای روی ویندوز واقعی است.',
    },
    {
      id: 'overlay_first_paint',
      labelFa: 'تأخیر نخستین ترسیم صفحه تمرکز بومی',
      targetDescriptionFa: 'کمتر از ۱۵۰ میلی‌ثانیه',
      measuredValue: null,
      unit: 'ms',
      status: 'untested',
      noteFa: 'پنجره بومی Win32 فقط در سیستم‌عامل ویندوز اجرا می‌شود.',
    },
    {
      id: 'installer_size',
      labelFa: 'حجم فایل نصاب (بدون رانتایم WebView2)',
      targetDescriptionFa: 'کمتر از ۲۰ مگابایت',
      measuredValue: null,
      unit: 'MB',
      status: 'untested',
      noteFa: 'در خروجی GitHub Actions بررسی می‌شود.',
    },
  ];
}

function buildDiagnostics(): ProcessDiagnostics {
  return {
    appVersion: '0.0.1',
    platform: 'browser-preview',
    isPreviewMock: true,
    launchedInBackground: false,
    uptimeMs: uptimeNow(),
    pid: 0,
    hostMemory: {
      privateWorkingSetBytes: Math.round(14.6 * MB),
      privateBytes: Math.round(17.2 * MB),
      workingSetBytes: Math.round(22.4 * MB),
    },
    initialTrayMemory: null,
    lastClosedHostMemory: null,
    cpuUsagePercent: 0.04,
    handleCount: 284,
    threadCount: 11,
    dashboardOpen: true,
    dashboardOpenCount: 1,
    dashboardCloseCount: 0,
    lastDashboardCreationMs: 312.4,
    lastOverlayCreationMs: lastOverlay?.creationMs ?? null,
    lastOverlayFirstPaintMs: lastOverlay?.firstPaintMs ?? null,
    lastOverlayMonitorCount: lastOverlay?.monitorCount ?? null,
    webview2ProcessCount: 5,
    webview2Memory: {
      privateWorkingSetBytes: Math.round(162.8 * MB),
      privateBytes: Math.round(189.1 * MB),
      workingSetBytes: Math.round(198.5 * MB),
    },
    webview2LastShutdownMs: null,
    foregroundMonitoringEnabled: fgEnabled,
    currentForeground,
    targetEvaluations: buildDemoTargets(),
  };
}

function downloadBlob(filename: string, content: string, mime: string): void {
  if (typeof document === 'undefined' || typeof URL === 'undefined') return;
  const blob = new Blob([content], { type: mime });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = filename;
  a.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

export const backend: BackendAdapter = {
  isPreviewMock: true,

  async getDiagnostics(): Promise<ProcessDiagnostics> {
    return buildDiagnostics();
  },

  async runMemoryProbe(): Promise<ProcessDiagnostics> {
    pushLog('INFO', 'memory', 'نمونه‌برداری حافظه نمایشی ثبت شد (حالت پیش‌نمایش مرورگر).');
    return buildDiagnostics();
  },

  async setForegroundMonitoring(enabled: boolean): Promise<boolean> {
    fgEnabled = enabled;
    if (fgTimer) {
      clearInterval(fgTimer);
      fgTimer = null;
    }
    if (enabled) {
      const emitNext = () => {
        const item = demoApps[fgIndex % demoApps.length];
        fgIndex += 1;
        currentForeground = {
          executableName: item.name,
          appKind: item.kind,
          observedAtUptimeMs: uptimeNow(),
          note: item.note,
        };
        for (const cb of fgListeners) cb(currentForeground);
      };
      emitNext();
      fgTimer = setInterval(emitNext, 2500);
      pushLog('INFO', 'foreground', 'شبیه‌سازی شناسایی برنامه فعال در پیش‌نمایش روشن شد.');
    } else {
      currentForeground = null;
      pushLog('INFO', 'foreground', 'شبیه‌سازی شناسایی برنامه فعال خاموش شد.');
    }
    return fgEnabled;
  },

  async triggerFocusOverlay(): Promise<OverlayExperimentResult> {
    pushLog('INFO', 'overlay', 'آزمایش نمایشی صفحه تمرکز در پیش‌نمایش مرورگر اجرا شد.');
    const result: OverlayExperimentResult = {
      monitorCount: 1,
      creationMs: 8.4,
      firstPaintMs: 14.2,
      dismissReason: 'close_button',
      durationMs: 1200,
    };
    lastOverlay = result;
    for (const cb of overlayListeners) cb(result);
    return result;
  },

  async startBenchmark(cycles = 50): Promise<BenchmarkReport> {
    const bounded = Math.max(1, Math.min(50, Math.floor(cycles)));
    if (benchTimer) {
      clearInterval(benchTimer);
      benchTimer = null;
    }
    benchCancelled = false;
    const samples: BenchmarkCycleSample[] = [];
    const startedAt = uptimeNow();

    benchmarkReport = {
      schemaVersion: 1,
      appVersion: '0.0.1',
      isPreviewMock: true,
      state: 'running',
      plannedCycles: bounded,
      completedCycles: 0,
      startedAtUptimeMs: startedAt,
      finishedAtUptimeMs: null,
      milestones: {
        initialHostPrivateWsBytes: Math.round(13.2 * MB),
        initialHostPrivateBytes: Math.round(16.0 * MB),
        initialHandleCount: 280,
        afterFirstClosePrivateWsBytes: null,
        afterCycle10PrivateWsBytes: null,
        afterCycle25PrivateWsBytes: null,
        afterCycle50PrivateWsBytes: null,
        growth10To50Bytes: null,
        handleDeltaInitialToEnd: null,
        maxWebview2ShutdownMs: null,
        errorCount: 0,
      },
      samples,
      targetEvaluations: buildDemoTargets(),
      notes: ['این نتایج صرفاً شبیه‌سازی پیش‌نمایش مرورگر هستند و معیار تأیید واقعی محسوب نمی‌شوند.'],
    };

    pushLog('INFO', 'benchmark', `شبیه‌سازی آزمایش ${bounded} مرحله‌ای در پیش‌نمایش آغاز شد.`);

    let step = 0;
    benchTimer = setInterval(() => {
      if (benchCancelled) {
        if (benchTimer) clearInterval(benchTimer);
        benchTimer = null;
        benchmarkReport = {
          ...benchmarkReport,
          state: 'cancelled',
          finishedAtUptimeMs: uptimeNow(),
        };
        for (const cb of benchmarkListeners) cb(benchmarkReport);
        return;
      }

      step += 1;
      const closedWs = Math.round((15.2 + (step % 5) * 0.12) * MB);
      samples.push({
        cycle: step,
        dashboardCreationMs: Number((285 + (step % 7) * 9.4).toFixed(1)),
        openHostPrivateWsBytes: Math.round(21.4 * MB),
        openWebview2ProcessCount: 5,
        openWebview2PrivateWsBytes: Math.round(164 * MB),
        closedHostPrivateWsBytes: closedWs,
        closedHostPrivateBytes: Math.round(18.1 * MB),
        closedHandleCount: 282 + (step % 3),
        closedWebview2ProcessCount: 0,
        webview2ShutdownMs: 920 + (step % 6) * 85,
        error: null,
      });

      const getAt = (c: number) => samples.find((s) => s.cycle === c)?.closedHostPrivateWsBytes ?? null;
      const c10 = getAt(10);
      const c50 = getAt(50);

      benchmarkReport = {
        ...benchmarkReport,
        completedCycles: step,
        state: step >= bounded ? 'completed' : 'running',
        finishedAtUptimeMs: step >= bounded ? uptimeNow() : null,
        samples: [...samples],
        milestones: {
          ...benchmarkReport.milestones,
          afterFirstClosePrivateWsBytes: getAt(1),
          afterCycle10PrivateWsBytes: c10,
          afterCycle25PrivateWsBytes: getAt(25),
          afterCycle50PrivateWsBytes: c50,
          growth10To50Bytes: c10 !== null && c50 !== null ? c50 - c10 : null,
          handleDeltaInitialToEnd: (samples[samples.length - 1]?.closedHandleCount ?? 280) - 280,
          maxWebview2ShutdownMs: Math.max(...samples.map((s) => s.webview2ShutdownMs ?? 0)),
          errorCount: 0,
        },
      };

      for (const cb of benchmarkListeners) cb(benchmarkReport);

      if (step >= bounded && benchTimer) {
        clearInterval(benchTimer);
        benchTimer = null;
        pushLog('INFO', 'benchmark', 'شبیه‌سازی آزمایش پیش‌نمایش تکمیل شد (داده‌های نمایشی).');
      }
    }, 60);

    return benchmarkReport;
  },

  async cancelBenchmark(): Promise<BenchmarkReport> {
    benchCancelled = true;
    if (benchTimer) {
      clearInterval(benchTimer);
      benchTimer = null;
    }
    benchmarkReport = {
      ...benchmarkReport,
      state: 'cancelled',
      finishedAtUptimeMs: uptimeNow(),
    };
    pushLog('WARN', 'benchmark', 'آزمایش نمایشی لغو شد.');
    for (const cb of benchmarkListeners) cb(benchmarkReport);
    return benchmarkReport;
  },

  async getBenchmarkReport(): Promise<BenchmarkReport> {
    return benchmarkReport;
  },

  async exportReport(format: ExportFormat): Promise<ExportReportResult> {
    const isJson = format === 'json';
    const content = isJson
      ? JSON.stringify(benchmarkReport, null, 2)
      : [
          '# Hyper Focus Desktop UI Preview (DEMONSTRATION DATA ONLY)',
          'cycle,dashboard_creation_ms,closed_host_private_ws_bytes,closed_handle_count,webview2_shutdown_ms',
          ...benchmarkReport.samples.map(
            (s) =>
              `${s.cycle},${s.dashboardCreationMs ?? ''},${s.closedHostPrivateWsBytes ?? ''},${s.closedHandleCount ?? ''},${s.webview2ShutdownMs ?? ''}`,
          ),
        ].join('\n');
    const fileName = isJson ? 'hyperfocus-preview-demo.json' : 'hyperfocus-preview-demo.csv';
    downloadBlob(fileName, content, isJson ? 'application/json' : 'text/csv;charset=utf-8');
    pushLog('INFO', 'export', `فایل نمایشی ${fileName} آماده دانلود شد.`);
    return {
      saved: true,
      format,
      fileName,
      bytesWritten: content.length,
    };
  },

  async getDiagnosticLogs(): Promise<DiagnosticEntry[]> {
    return [...logs];
  },

  async buildClipboardSummary(): Promise<string> {
    return [
      'Hyper Focus Desktop PoC v0.0.1 (BROWSER PREVIEW - DEMONSTRATION DATA ONLY)',
      `Uptime: ${uptimeNow()} ms`,
      'Note: Real measurements require running the Windows executable.',
    ].join('\n');
  },

  async onForegroundChanged(cb: (info: ForegroundAppInfo) => void): Promise<() => void> {
    fgListeners.add(cb);
    return () => fgListeners.delete(cb);
  },

  async onOverlayFinished(cb: (res: OverlayExperimentResult) => void): Promise<() => void> {
    overlayListeners.add(cb);
    return () => overlayListeners.delete(cb);
  },

  async onBenchmarkUpdated(cb: (rep: BenchmarkReport) => void): Promise<() => void> {
    benchmarkListeners.add(cb);
    return () => benchmarkListeners.delete(cb);
  },

  async onFocusSection(cb: (section: string) => void): Promise<() => void> {
    sectionListeners.add(cb);
    return () => sectionListeners.delete(cb);
  },
};
