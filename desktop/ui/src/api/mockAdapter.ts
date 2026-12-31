import type {
  BackendAdapter,
  BenchmarkCycleSample,
  BenchmarkMilestones,
  BenchmarkReport,
  DesktopAppCandidate,
  DesktopPolicyOverview,
  DiagnosticEntry,
  ExportFormat,
  ExportReportResult,
  ForegroundAppInfo,
  OverlayExperimentResult,
  PendingChange,
  Plan,
  PlanState,
  PolicyMutationResult,
  PolicySyncResult,
  ProcessDiagnostics,
  ProtectionSettings,
  TargetEvaluation,
  ThemeMode,
  UiPreferences,
} from '../contracts/types';

/**
 * Sentinel checked by GitHub Actions CI after `npm run build:prod` to guarantee
 * this browser-preview mock adapter is NEVER bundled into the Tauri production binary.
 */
export const MOCK_ADAPTER_SENTINEL = '__HYPERFOCUS_PREVIEW_MOCK_ONLY__';
(globalThis as Record<string, unknown>).__hfPreviewSentinel = MOCK_ADAPTER_SENTINEL;

const MB = 1024 * 1024;
const SIX_HOURS_MS = 6 * 3_600_000;
const startedAt = Date.now();
const uptimeMs = () => Date.now() - startedAt;

let mockSeq = 1;
let foregroundEnabled = false;
let foregroundTimer: ReturnType<typeof setInterval> | null = null;
let benchmarkTimer: ReturnType<typeof setInterval> | null = null;
let benchmarkCancelled = false;

let currentForeground: ForegroundAppInfo | null = null;
let lastOverlay: OverlayExperimentResult | null = null;
let lastBenchmark: BenchmarkReport = makeIdleBenchmark();

// Interactive v0.1.0 browser-preview policy state (demonstration data only)
let demoPlans: Plan[] = [
  {
    id: 'demo-night-sleep',
    name: 'خواب شبانه',
    type: 'PHONE_LOCK',
    enabled: true,
    startTime: '23:00',
    endTime: '05:00',
    days: [1, 2, 3, 4, 5, 6, 7],
    strict: true,
    guardMinutes: 30,
    packages: [],
    blockedDomains: ['youtube.com', 'instagram.com'],
    muteMessages: true,
  },
  {
    id: 'demo-deep-work',
    name: 'تمرکز کاری صبح',
    type: 'APP_LOCK',
    enabled: true,
    startTime: '09:00',
    endTime: '12:30',
    days: [6, 7, 1, 2, 3],
    strict: false,
    guardMinutes: 15,
    packages: ['discord.exe', 'steam.exe', 'telegram.exe'],
    blockedDomains: ['x.com', 'reddit.com', 'aparat.com'],
    muteMessages: true,
  },
];

let demoSettings: ProtectionSettings = {
  masterEnabled: true,
  lockHoursStart: '23:00',
  lockHoursEnd: '05:00',
  rejectCalls: false,
  muteMessages: true,
  allowRepeatedCalls: false,
};

let demoPending: PendingChange[] = [];
let demoTimerEndEpochMs: number | null = null;
let demoTimerDurationMs = 0;
let demoUi: UiPreferences = {
  themeMode: 'dark',
  reducedMotion: false,
  browserBridgeEnabled: true,
};
let demoAutoStart = true;

const logs: DiagnosticEntry[] = [
  {
    uptimeMs: 0,
    level: 'INFO',
    category: 'preview',
    message: 'حالت پیش‌نمایش مرورگر فعال است. مقادیر نمایش‌داده‌شده صرفاً نمونه هستند.',
  },
  {
    uptimeMs: 120,
    level: 'INFO',
    category: 'policy',
    message: '۲ طرح نمونه در پیش‌نمایش مرورگر بارگذاری شد (خواب شبانه و تمرکز کاری صبح).',
  },
];

const policyListeners = new Set<(state: DesktopPolicyOverview) => void>();
const fgListeners = new Set<(info: ForegroundAppInfo) => void>();
const overlayListeners = new Set<(res: OverlayExperimentResult) => void>();
const benchListeners = new Set<(rep: BenchmarkReport) => void>();
const sectionListeners = new Set<(section: string) => void>();

function pushLog(level: string, category: string, message: string) {
  logs.push({ uptimeMs: uptimeMs(), level, category, message });
  if (logs.length > 50) logs.shift();
}

function notifyPolicy() {
  const state = buildPolicyOverview();
  for (const cb of policyListeners) cb(state);
}

function buildPolicyOverview(): DesktopPolicyOverview {
  const now = Date.now();
  const timerRemainingMs =
    demoTimerEndEpochMs !== null ? Math.max(0, demoTimerEndEpochMs - now) : 0;
  if (timerRemainingMs === 0 && demoTimerEndEpochMs !== null) {
    demoTimerEndEpochMs = null;
    demoTimerDurationMs = 0;
  }
  const timerActive = timerRemainingMs > 0;
  const planStates: Record<string, PlanState> = {};
  for (const p of demoPlans) {
    planStates[p.id] = demoSettings.masterEnabled && p.enabled ? 'SCHEDULED' : 'OFF';
  }
  const strictEnabled =
    demoSettings.masterEnabled && demoPlans.some((p) => p.enabled && p.strict);
  const planEditLockReasons: Record<string, string> = {};
  for (const p of demoPlans) {
    if (demoPending.some((req) => req.kind === 'plan' && req.base.id === p.id)) {
      planEditLockReasons[p.id] = 'برای این طرح یک درخواست در انتظار هست. اول آن را لغو کن.';
    } else if (timerActive) {
      planEditLockReasons[p.id] = 'تایمر یک‌باره فعال است و ویرایش طرح تا پایان آن قفل است.';
    }
  }

  return {
    appVersion: '1.0.0',
    isPreviewMock: true,
    plans: demoPlans.map((p) => ({
      ...p,
      days: [...p.days],
      packages: [...p.packages],
      blockedDomains: [...(p.blockedDomains ?? [])],
    })),
    settings: { ...demoSettings },
    snapshot: {
      nowEpochMs: now,
      settings: { ...demoSettings },
      planStates,
      occurrences: [],
      activePlans: [],
      timerRemainingMs,
      lockHoursActive: false,
      nextBoundaryEpochMs: timerActive ? demoTimerEndEpochMs : now + 2 * 3_600_000,
      clockSuspect: false,
      strictEnabled,
      lockHoursGuardActive: false,
      pending: demoPending.map((c) => ({ ...c })),
      failOpenProblem: null,
      timerActive,
      running: timerActive,
      guardActive: false,
      tamperLocked: false,
      lockWindowActive: timerActive,
      canLoosenSettings: !timerActive,
      canDisableMaster: !timerActive,
      canFileLoosening: true,
      looseningWindowOpen: !timerActive,
      phoneLockActive: timerActive,
      strictPhoneLockActive: timerActive,
      strictFocusActive: timerActive,
      muteMessagesActive: demoSettings.masterEnabled && demoSettings.muteMessages && timerActive,
      sensitiveProtectionActive: strictEnabled || timerActive,
      blockedPackages: [],
      blockedDomains: timerActive ? ['youtube.com', 'instagram.com'] : [],
      nextPlanStartEpochMs: demoSettings.masterEnabled && demoPlans.some((p) => p.enabled)
        ? now + 2 * 3_600_000
        : null,
      nextPlanName: demoPlans.find((p) => p.enabled)?.name ?? null,
      immediateLockReasonFa: timerActive ? 'تایمر یک‌باره تمرکز هم‌اکنون فعال است.' : null,
      settingsLockReasonFa: null,
    },
    planEditLockReasons,
    timerDurationMs: demoTimerDurationMs,
    clockOffsetMs: 0,
    loadProblem: null,
    failOpenProblem: null,
    storageDirLabel: '%LOCALAPPDATA%\\HyperFocus',
    ui: { ...demoUi },
    enforcement: {
      activeMode: timerActive ? 'strict_focus' : 'none',
      strictLockActive: timerActive,
      overlayVisible: timerActive,
      enforcementHookActive: true,
      systemEventsListening: true,
      enforcedApps: [],
      activeBlockedDomains: timerActive ? ['youtube.com', 'instagram.com'] : [],
      blockedAttemptsCount: 4,
      lastBlockedApp: 'chrome.exe',
      trayExitLocked: timerActive,
      autoStartEnabled: demoAutoStart,
      autoStartLocked: timerActive,
      browserBridgeEnabled: demoUi.browserBridgeEnabled,
      browserBridgePort: 47921,
      browserBridgeConnected: demoUi.browserBridgeEnabled,
    },
    analytics: {
      todayDate: '2026-12-31',
      todayFocusMinutes: 65,
      todayCompletedSessions: 2,
      todayBlockedAttempts: 4,
      totalFocusMinutes: 420,
      totalCompletedSessions: 12,
      totalBlockedAttempts: 29,
      currentStreakDays: 4,
      bestStreakDays: 6,
      last7Days: [
        { date: '2026-12-25', focusMinutes: 45, completedSessions: 1, blockedAttempts: 3 },
        { date: '2026-12-26', focusMinutes: 0, completedSessions: 0, blockedAttempts: 0 },
        { date: '2026-12-27', focusMinutes: 30, completedSessions: 1, blockedAttempts: 2 },
        { date: '2026-12-28', focusMinutes: 90, completedSessions: 3, blockedAttempts: 7 },
        { date: '2026-12-29', focusMinutes: 60, completedSessions: 2, blockedAttempts: 5 },
        { date: '2026-12-30', focusMinutes: 75, completedSessions: 2, blockedAttempts: 8 },
        { date: '2026-12-31', focusMinutes: 65, completedSessions: 2, blockedAttempts: 4 },
      ],
    },
  };
}

function makePreviewTargets(): TargetEvaluation[] {
  return [
    {
      id: 'tray_initial_ram',
      labelFa: 'حافظه اولیه در حالت Tray',
      targetDescriptionFa: 'کمتر از ۱۸ مگابایت (شروع با حالت پس‌زمینه)',
      measuredValue: null,
      unit: 'MB',
      status: 'untested',
      noteFa: 'در پیش‌نمایش مرورگر سنجیده نمی‌شود — نیازمند اجرای واقعی در ویندوز.',
    },
    {
      id: 'after_close_ram',
      labelFa: 'حافظه پس از بستن داشبورد',
      targetDescriptionFa: 'کمتر از ۲۵ مگابایت (Private WS)',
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
      labelFa: 'مصرف پردازنده در حالت بیکار (Tray)',
      targetDescriptionFa: 'کمتر از ۰.۱ درصد',
      measuredValue: null,
      unit: '%',
      status: 'untested',
      noteFa: 'تنها در اجرای بومی ویندوز در حالت بسته بودن داشبورد قابل سنجش است.',
    },
    {
      id: 'growth_10_to_50',
      labelFa: 'رشد حافظه بین چرخه ۱۰ تا ۵۰',
      targetDescriptionFa: 'کمتر از ۵ مگابایت (Private WS)',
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
      noteFa: 'در خروجی GitHub Actions و فایل SHA256SUMS بررسی می‌شود.',
    },
  ];
}

function emptyMilestones(): BenchmarkMilestones {
  return {
    initialHostPrivateWsBytes: null,
    initialHostPrivateBytes: null,
    initialHandleCount: null,
    initialGdiObjectCount: null,
    initialUserObjectCount: null,
    afterFirstClosePrivateWsBytes: null,
    afterFirstClosePrivateBytes: null,
    afterCycle10PrivateWsBytes: null,
    afterCycle10PrivateBytes: null,
    afterCycle25PrivateWsBytes: null,
    afterCycle25PrivateBytes: null,
    afterCycle50PrivateWsBytes: null,
    afterCycle50PrivateBytes: null,
    growth10To50Bytes: null,
    growth10To50PrivateBytes: null,
    handleDeltaInitialToEnd: null,
    handleDelta10To50: null,
    gdiDeltaInitialToEnd: null,
    userDeltaInitialToEnd: null,
    postSettleHandleCount: null,
    postSettleIdleCpuPercent: null,
    maxWebview2ShutdownMs: null,
    errorCount: 0,
  };
}

function makeIdleBenchmark(): BenchmarkReport {
  return {
    schemaVersion: 2,
    appVersion: '1.0.0',
    isPreviewMock: true,
    state: 'idle',
    plannedCycles: 50,
    completedCycles: 0,
    startedAtUptimeMs: 0,
    finishedAtUptimeMs: null,
    milestones: emptyMilestones(),
    samples: [],
    targetEvaluations: makePreviewTargets(),
    notes: [
      'این گزارش در حالت پیش‌نمایش مرورگر شبیه‌سازی شده و فاقد اعتبار سنجش واقعی ویندوز است.',
    ],
  };
}

function buildDiagnostics(): ProcessDiagnostics {
  return {
    appVersion: '1.0.0',
    platform: 'browser-preview',
    isPreviewMock: true,
    launchedInBackground: false,
    uptimeMs: uptimeMs(),
    pid: 0,
    hostMemory: {
      privateWorkingSetBytes: Math.round(4.6 * MB),
      privateBytes: Math.round(6.8 * MB),
      workingSetBytes: Math.round(14.2 * MB),
    },
    initialTrayMemory: null,
    lastClosedHostMemory: null,
    cpuUsagePercent: 0.42,
    idleTrayCpuPercent: null,
    handleCount: 284,
    gdiObjectCount: 18,
    userObjectCount: 19,
    threadCount: 11,
    dashboardOpen: true,
    dashboardOpenCount: 1,
    dashboardCloseCount: 0,
    lastDashboardCreationMs: 312.4,
    lastOverlayCreationMs: lastOverlay?.creationMs ?? null,
    lastOverlayFirstPaintMs: lastOverlay?.firstPaintMs ?? null,
    lastOverlayMonitorCount: lastOverlay?.monitorCount ?? null,
    webview2ProcessCount: 6,
    webview2Memory: {
      privateWorkingSetBytes: Math.round(92.4 * MB),
      privateBytes: Math.round(118.2 * MB),
      workingSetBytes: Math.round(134.0 * MB),
    },
    webview2LastShutdownMs: null,
    foregroundMonitoringEnabled: foregroundEnabled,
    currentForeground,
    targetEvaluations: makePreviewTargets(),
  };
}

function triggerBrowserDownload(filename: string, content: string, mime: string) {
  if (typeof document === 'undefined' || typeof URL === 'undefined') return;
  if (typeof navigator !== 'undefined' && /jsdom/i.test(navigator.userAgent)) return;
  try {
    const blob = new Blob([content], { type: mime });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = filename;
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  } catch {
    // Non-browser unit-test environments without full Blob URL support.
  }
}

export const backend: BackendAdapter = {
  isPreviewMock: true,

  async getPolicyState(): Promise<DesktopPolicyOverview> {
    return buildPolicyOverview();
  },

  async listDesktopApps(): Promise<DesktopAppCandidate[]> {
    return [
      { executableName: 'chrome.exe', displayLabel: 'Google Chrome', source: 'running' },
      { executableName: 'discord.exe', displayLabel: 'Discord', source: 'running' },
      { executableName: 'telegram.exe', displayLabel: 'Telegram', source: 'installed' },
      { executableName: 'steam.exe', displayLabel: 'Steam', source: 'installed' },
      { executableName: 'spotify.exe', displayLabel: 'Spotify', source: 'suggested' },
      { executableName: 'whatsapp.exe', displayLabel: 'WhatsApp', source: 'suggested' },
      { executableName: 'firefox.exe', displayLabel: 'Firefox', source: 'suggested' },
    ];
  },

  async reconcilePolicy(): Promise<DesktopPolicyOverview> {
    const state = buildPolicyOverview();
    notifyPolicy();
    return state;
  },

  async savePlan(plan: Plan, original: Plan | null): Promise<PolicyMutationResult> {
    if (!plan.name.trim()) throw new Error('نام طرح را بنویس.');
    if (plan.days.length === 0) throw new Error('حداقل یک روز انتخاب کن.');
    if (plan.startTime === plan.endTime) throw new Error('شروع و پایان باید متفاوت باشند.');
    if (plan.strict && plan.guardMinutes < 30) {
      throw new Error('طرح سخت‌گیر باید گاردی دست‌کم ۳۰ دقیقه‌ای داشته باشد.');
    }
    if (plan.type === 'APP_LOCK' && plan.packages.length === 0) {
      throw new Error('برای طرح محدودیت برنامه، حداقل یک برنامه اضافه کن.');
    }

    const existing = demoPlans.find((p) => p.id === plan.id) ?? null;
    if (existing && original && demoSettings.masterEnabled && existing.strict && existing.enabled) {
      const loosening = !plan.enabled || !plan.strict || plan.guardMinutes < existing.guardMinutes;
      if (loosening) {
        const now = Date.now();
        demoPending = [
          ...demoPending,
          {
            kind: 'plan',
            id: `demo-req-${mockSeq++}`,
            deadline: {
              dueWall: now + SIX_HOURS_MS,
              dueElapsed: uptimeMs() + SIX_HOURS_MS,
              createdElapsed: uptimeMs(),
              boot: 1,
              delayMs: SIX_HOURS_MS,
            },
            base: { ...existing },
            target: { ...plan },
          },
        ];
        const msg = `درخواست کاهش سخت‌گیری برای «${plan.name}» در صف ۶ ساعته قرار گرفت (پیش‌نمایش).`;
        pushLog('INFO', 'policy', msg);
        const state = buildPolicyOverview();
        notifyPolicy();
        return { outcome: 'REQUESTED', messageFa: msg, state };
      }
    }

    const saved: Plan = {
      ...plan,
      id: plan.id.trim() || `demo-plan-${mockSeq++}`,
      packages: plan.type === 'APP_LOCK' ? [...plan.packages] : [],
      blockedDomains: [...(plan.blockedDomains ?? [])],
    };
    if (existing) {
      demoPlans = demoPlans.map((p) => (p.id === saved.id ? saved : p));
    } else {
      demoPlans = [...demoPlans, saved];
    }
    const msg = `طرح «${saved.name}» در پیش‌نمایش ذخیره شد.`;
    pushLog('INFO', 'policy', msg);
    const state = buildPolicyOverview();
    notifyPolicy();
    return { outcome: 'APPLIED', messageFa: msg, state };
  },

  async deletePlan(plan: Plan): Promise<PolicyMutationResult> {
    if (demoSettings.masterEnabled && plan.strict && plan.enabled) {
      const now = Date.now();
      demoPending = [
        ...demoPending,
        {
          kind: 'plan',
          id: `demo-req-${mockSeq++}`,
          deadline: {
            dueWall: now + SIX_HOURS_MS,
            dueElapsed: uptimeMs() + SIX_HOURS_MS,
            createdElapsed: uptimeMs(),
            boot: 1,
            delayMs: SIX_HOURS_MS,
          },
          base: { ...plan },
          target: null,
        },
      ];
      const msg = `درخواست حذف طرح سخت‌گیر «${plan.name}» در صف ۶ ساعته قرار گرفت (پیش‌نمایش).`;
      pushLog('INFO', 'policy', msg);
      const state = buildPolicyOverview();
      notifyPolicy();
      return { outcome: 'REQUESTED', messageFa: msg, state };
    }
    demoPlans = demoPlans.filter((p) => p.id !== plan.id);
    const msg = `طرح «${plan.name}» حذف شد (پیش‌نمایش).`;
    pushLog('INFO', 'policy', msg);
    const state = buildPolicyOverview();
    notifyPolicy();
    return { outcome: 'APPLIED', messageFa: msg, state };
  },

  async updateSettings(
    next: ProtectionSettings,
    previous: ProtectionSettings,
  ): Promise<PolicyMutationResult> {
    if (next.lockHoursStart === next.lockHoursEnd) {
      throw new Error('شروع و پایان باید متفاوت باشند.');
    }
    const strictOn = previous.masterEnabled && demoPlans.some((p) => p.enabled && p.strict);
    if (strictOn && previous.masterEnabled && !next.masterEnabled) {
      const now = Date.now();
      demoPending = [
        ...demoPending,
        {
          kind: 'settings',
          id: `demo-req-${mockSeq++}`,
          deadline: {
            dueWall: now + SIX_HOURS_MS,
            dueElapsed: uptimeMs() + SIX_HOURS_MS,
            createdElapsed: uptimeMs(),
            boot: 1,
            delayMs: SIX_HOURS_MS,
          },
          base: { ...previous },
          target: { ...next },
        },
      ];
      const msg = 'درخواست غیرفعال‌سازی محافظت اصلی در صف ۶ ساعته قرار گرفت (پیش‌نمایش).';
      pushLog('INFO', 'settings', msg);
      const state = buildPolicyOverview();
      notifyPolicy();
      return { outcome: 'REQUESTED', messageFa: msg, state };
    }

    demoSettings = { ...next };
    const msg = 'تنظیمات در پیش‌نمایش ذخیره شد.';
    pushLog('INFO', 'settings', msg);
    const state = buildPolicyOverview();
    notifyPolicy();
    return { outcome: 'APPLIED', messageFa: msg, state };
  },

  async cancelPendingChange(id: string): Promise<PolicyMutationResult> {
    demoPending = demoPending.filter((p) => p.id !== id);
    const msg = 'درخواست کاهش سخت‌گیری لغو شد.';
    pushLog('INFO', 'pending', msg);
    const state = buildPolicyOverview();
    notifyPolicy();
    return { outcome: 'APPLIED', messageFa: msg, state };
  },

  async startOneShotTimer(minutes: number): Promise<PolicyMutationResult> {
    if (!Number.isFinite(minutes) || minutes < 1 || minutes > 120) {
      throw new Error('مدت تایمر باید بین ۱ و ۱۲۰ دقیقه باشد.');
    }
    if (demoTimerEndEpochMs !== null && demoTimerEndEpochMs > Date.now()) {
      throw new Error('تایمر یک‌باره فعال است.');
    }
    demoTimerDurationMs = Math.round(minutes) * 60_000;
    demoTimerEndEpochMs = Date.now() + demoTimerDurationMs;
    const msg = `تایمر تمرکز یک‌باره به مدت ${Math.round(minutes)} دقیقه آغاز شد (پیش‌نمایش).`;
    pushLog('INFO', 'timer', msg);
    const state = buildPolicyOverview();
    notifyPolicy();
    return { outcome: 'APPLIED', messageFa: msg, state };
  },

  async setUiPreferences(
    themeMode: ThemeMode,
    reducedMotion: boolean,
  ): Promise<DesktopPolicyOverview> {
    demoUi = { ...demoUi, themeMode, reducedMotion };
    const state = buildPolicyOverview();
    notifyPolicy();
    return state;
  },

  async setAutostart(enabled: boolean): Promise<DesktopPolicyOverview> {
    demoAutoStart = enabled;
    pushLog('INFO', 'autostart', enabled ? 'اجرای خودکار در پیش‌نمایش روشن شد.' : 'اجرای خودکار خاموش شد.');
    const state = buildPolicyOverview();
    notifyPolicy();
    return state;
  },

  async setBrowserBridge(enabled: boolean): Promise<DesktopPolicyOverview> {
    demoUi = { ...demoUi, browserBridgeEnabled: enabled };
    pushLog('INFO', 'bridge', enabled ? 'پل مرورگر در پیش‌نمایش روشن شد.' : 'پل مرورگر خاموش شد.');
    const state = buildPolicyOverview();
    notifyPolicy();
    return state;
  },

  async exportPolicyBundle(): Promise<PolicySyncResult> {
    const content = JSON.stringify({ plans: demoPlans, settings: demoSettings }, null, 2);
    triggerBrowserDownload('hyperfocus-policy-preview.json', content, 'application/json;charset=utf-8');
    pushLog('INFO', 'sync', 'بسته نمایشی طرح‌ها آماده دانلود شد.');
    return {
      completed: true,
      fileName: 'hyperfocus-policy-preview.json',
      importedCount: 0,
      messageFa: 'فایل نمایشی بسته طرح‌ها آماده دانلود شد (در ویندوز با امضای CRC32 ذخیره می‌شود).',
      state: buildPolicyOverview(),
    };
  },

  async importPolicyBundle(): Promise<PolicySyncResult> {
    pushLog('INFO', 'sync', 'شبیه‌سازی وارد کردن بسته طرح‌ها در پیش‌نمایش انجام شد.');
    return {
      completed: true,
      fileName: 'android-policy-demo.json',
      importedCount: demoPlans.length,
      messageFa: 'در پیش‌نمایش مرورگر شبیه‌سازی شد؛ در ویندوز فایل CRC32 اندروید یا دسکتاپ انتخاب می‌شود.',
      state: buildPolicyOverview(),
    };
  },

  async getDiagnostics(): Promise<ProcessDiagnostics> {
    return buildDiagnostics();
  },

  async runMemoryProbe(): Promise<ProcessDiagnostics> {
    pushLog('INFO', 'memory', 'نمونه‌برداری نمایشی حافظه در پیش‌نمایش مرورگر ثبت شد.');
    return buildDiagnostics();
  },

  async setForegroundMonitoring(enabled: boolean): Promise<boolean> {
    foregroundEnabled = enabled;
    if (foregroundTimer) {
      clearInterval(foregroundTimer);
      foregroundTimer = null;
    }
    if (enabled) {
      const demoApps: Array<{ name: string; kind: ForegroundAppInfo['appKind'] }> = [
        { name: 'Code.exe', kind: 'win32' },
        { name: 'chrome.exe', kind: 'win32' },
        { name: 'WindowsTerminal.exe', kind: 'packaged_msix' },
        { name: 'explorer.exe', kind: 'win32' },
      ];
      let idx = 0;
      const emitNext = () => {
        const item = demoApps[idx % demoApps.length];
        idx += 1;
        currentForeground = {
          executableName: item.name,
          appKind: item.kind,
          observedAtUptimeMs: uptimeMs(),
          note: 'داده نمایشی مرورگر (رویداد واقعی Win32 در نسخه ویندوز اجرا می‌شود).',
        };
        for (const cb of fgListeners) cb(currentForeground);
      };
      emitNext();
      foregroundTimer = setInterval(emitNext, 3500);
      pushLog('INFO', 'foreground', 'شبیه‌سازی شناسایی برنامه فعال در پیش‌نمایش روشن شد.');
    } else {
      currentForeground = null;
      pushLog('INFO', 'foreground', 'شبیه‌سازی شناسایی برنامه فعال خاموش شد.');
    }
    return foregroundEnabled;
  },

  async triggerFocusOverlay(): Promise<OverlayExperimentResult> {
    const res: OverlayExperimentResult = {
      monitorCount: 1,
      creationMs: 8.6,
      firstPaintMs: 14.2,
      dismissReason: 'auto_timeout5s',
      durationMs: 5000,
    };
    lastOverlay = res;
    pushLog('INFO', 'overlay', 'آزمایش نمایشی صفحه تمرکز در پیش‌نمایش مرورگر اجرا شد.');
    for (const cb of overlayListeners) cb(res);
    return res;
  },

  async startBenchmark(cycles = 50): Promise<BenchmarkReport> {
    const bounded = Math.max(1, Math.min(50, Math.round(cycles)));
    if (benchmarkTimer) clearInterval(benchmarkTimer);
    benchmarkCancelled = false;

    const samples: BenchmarkCycleSample[] = [];
    lastBenchmark = {
      schemaVersion: 2,
      appVersion: '1.0.0',
      isPreviewMock: true,
      state: 'running',
      plannedCycles: bounded,
      completedCycles: 0,
      startedAtUptimeMs: uptimeMs(),
      finishedAtUptimeMs: null,
      milestones: emptyMilestones(),
      samples: [],
      targetEvaluations: makePreviewTargets(),
      notes: [
        'آزمایش ۵۰ مرحله‌ای شبیه‌سازی‌شده در مرورگر — برای ارزیابی واقعی باید نسخه ویندوز اجرا شود.',
      ],
    };
    pushLog('INFO', 'benchmark', `شبیه‌سازی آزمایش ${bounded} مرحله‌ای در پیش‌نمایش آغاز شد.`);

    let cur = 0;
    benchmarkTimer = setInterval(() => {
      if (benchmarkCancelled || cur >= bounded) {
        if (benchmarkTimer) {
          clearInterval(benchmarkTimer);
          benchmarkTimer = null;
        }
        lastBenchmark = {
          ...lastBenchmark,
          state: benchmarkCancelled ? 'cancelled' : 'completed',
          finishedAtUptimeMs: uptimeMs(),
        };
        pushLog(
          'INFO',
          'benchmark',
          benchmarkCancelled
            ? 'شبیه‌سازی آزمایش پیش‌نمایش لغو شد.'
            : 'شبیه‌سازی آزمایش پیش‌نمایش تکمیل شد (داده‌های نمایشی).',
        );
        for (const cb of benchListeners) cb(lastBenchmark);
        return;
      }

      cur += 1;
      const closedWs = Math.round((4.1 + (cur % 5) * 0.08) * MB);
      const closedPriv = Math.round((7.2 + (cur % 5) * 0.1) * MB);
      samples.push({
        cycle: cur,
        dashboardCreationMs: Number((310 + (cur % 7) * 12.2).toFixed(1)),
        openHostPrivateWsBytes: Math.round(4.6 * MB),
        openWebview2ProcessCount: 6,
        openWebview2PrivateWsBytes: Math.round(92.4 * MB),
        closedHostPrivateWsBytes: closedWs,
        closedHostPrivateBytes: closedPriv,
        closedHandleCount: 300 + (cur % 3),
        closedGdiObjectCount: 18,
        closedUserObjectCount: 19,
        closedWebview2ProcessCount: 0,
        webview2ShutdownMs: 325 + (cur % 4) * 18,
        error: null,
      });

      const first = samples[0];
      const c10 = samples.find((s) => s.cycle === 10);
      const c25 = samples.find((s) => s.cycle === 25);
      const c50 = samples.find((s) => s.cycle === 50);

      lastBenchmark = {
        ...lastBenchmark,
        completedCycles: cur,
        samples: [...samples],
        milestones: {
          initialHostPrivateWsBytes: Math.round(2.1 * MB),
          initialHostPrivateBytes: Math.round(5.4 * MB),
          initialHandleCount: 298,
          initialGdiObjectCount: 18,
          initialUserObjectCount: 18,
          afterFirstClosePrivateWsBytes: first?.closedHostPrivateWsBytes ?? null,
          afterFirstClosePrivateBytes: first?.closedHostPrivateBytes ?? null,
          afterCycle10PrivateWsBytes: c10?.closedHostPrivateWsBytes ?? null,
          afterCycle10PrivateBytes: c10?.closedHostPrivateBytes ?? null,
          afterCycle25PrivateWsBytes: c25?.closedHostPrivateWsBytes ?? null,
          afterCycle25PrivateBytes: c25?.closedHostPrivateBytes ?? null,
          afterCycle50PrivateWsBytes: c50?.closedHostPrivateWsBytes ?? null,
          afterCycle50PrivateBytes: c50?.closedHostPrivateBytes ?? null,
          growth10To50Bytes:
            c10?.closedHostPrivateWsBytes && c50?.closedHostPrivateWsBytes
              ? c50.closedHostPrivateWsBytes - c10.closedHostPrivateWsBytes
              : null,
          growth10To50PrivateBytes:
            c10?.closedHostPrivateBytes && c50?.closedHostPrivateBytes
              ? c50.closedHostPrivateBytes - c10.closedHostPrivateBytes
              : null,
          handleDeltaInitialToEnd: 2,
          handleDelta10To50: 0,
          gdiDeltaInitialToEnd: 0,
          userDeltaInitialToEnd: 1,
          postSettleHandleCount: 300,
          postSettleIdleCpuPercent: null,
          maxWebview2ShutdownMs: 379,
          errorCount: 0,
        },
      };
      for (const cb of benchListeners) cb(lastBenchmark);
    }, 65);

    return lastBenchmark;
  },

  async cancelBenchmark(): Promise<BenchmarkReport> {
    benchmarkCancelled = true;
    return lastBenchmark;
  },

  async getBenchmarkReport(): Promise<BenchmarkReport> {
    return lastBenchmark;
  },

  async exportReport(format: ExportFormat): Promise<ExportReportResult> {
    const fileName =
      format === 'csv' ? 'hyperfocus-preview-demo.csv' : 'hyperfocus-preview-demo.json';
    const content =
      format === 'json'
        ? JSON.stringify(lastBenchmark, null, 2)
        : 'cycle,dashboard_creation_ms,closed_host_private_ws_bytes,closed_webview2_process_count\n' +
          lastBenchmark.samples
            .map(
              (s) =>
                `${s.cycle},${s.dashboardCreationMs ?? ''},${s.closedHostPrivateWsBytes ?? ''},${s.closedWebview2ProcessCount ?? ''}`,
            )
            .join('\n');
    triggerBrowserDownload(
      fileName,
      content,
      format === 'json' ? 'application/json;charset=utf-8' : 'text/csv;charset=utf-8',
    );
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
      'Hyper Focus Desktop v1.0.0 — Browser UI Preview (DEMONSTRATION DATA ONLY)',
      'Platform: browser-preview',
      `Demo plans: ${demoPlans.length}`,
      'Note: Real memory/WebView2/Win32 measurements require running the Windows binary.',
    ].join('\n');
  },

  async onPolicyUpdated(cb: (state: DesktopPolicyOverview) => void): Promise<() => void> {
    policyListeners.add(cb);
    return () => policyListeners.delete(cb);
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
    benchListeners.add(cb);
    return () => benchListeners.delete(cb);
  },

  async onFocusSection(cb: (section: string) => void): Promise<() => void> {
    sectionListeners.add(cb);
    return () => sectionListeners.delete(cb);
  },
};
