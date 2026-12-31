export interface MemoryMeasurement {
  privateWorkingSetBytes: number | null;
  privateBytes: number | null;
  workingSetBytes: number | null;
}

export type ForegroundAppKind = 'win32' | 'packaged_msix' | 'inaccessible' | 'unknown';

export interface ForegroundAppInfo {
  executableName: string;
  appKind: ForegroundAppKind;
  observedAtUptimeMs: number;
  note: string | null;
}

export type OverlayDismissReason =
  | 'auto_timeout5s'
  | 'escape_key'
  | 'close_button'
  | 'system_close'
  | 'cancelled'
  | 'error';

export interface OverlayExperimentResult {
  monitorCount: number;
  creationMs: number;
  firstPaintMs: number | null;
  dismissReason: OverlayDismissReason;
  durationMs: number;
}

export type TargetStatus = 'pass' | 'fail' | 'unavailable' | 'untested';

export interface TargetEvaluation {
  id: string;
  labelFa: string;
  targetDescriptionFa: string;
  measuredValue: number | null;
  unit: string;
  status: TargetStatus;
  noteFa: string | null;
}

export interface ProcessDiagnostics {
  appVersion: string;
  platform: string;
  isPreviewMock: boolean;
  launchedInBackground: boolean;
  uptimeMs: number;
  pid: number;
  hostMemory: MemoryMeasurement;
  initialTrayMemory: MemoryMeasurement | null;
  lastClosedHostMemory: MemoryMeasurement | null;
  cpuUsagePercent: number | null;
  idleTrayCpuPercent: number | null;
  handleCount: number | null;
  gdiObjectCount: number | null;
  userObjectCount: number | null;
  threadCount: number | null;
  dashboardOpen: boolean;
  dashboardOpenCount: number;
  dashboardCloseCount: number;
  lastDashboardCreationMs: number | null;
  lastOverlayCreationMs: number | null;
  lastOverlayFirstPaintMs: number | null;
  lastOverlayMonitorCount: number | null;
  webview2ProcessCount: number | null;
  webview2Memory: MemoryMeasurement;
  webview2LastShutdownMs: number | null;
  foregroundMonitoringEnabled: boolean;
  currentForeground: ForegroundAppInfo | null;
  targetEvaluations: TargetEvaluation[];
}

export type BenchmarkState = 'idle' | 'running' | 'completed' | 'cancelled' | 'failed';
export type ExportFormat = 'csv' | 'json';

export interface BenchmarkCycleSample {
  cycle: number;
  dashboardCreationMs: number | null;
  openHostPrivateWsBytes: number | null;
  openWebview2ProcessCount: number | null;
  openWebview2PrivateWsBytes: number | null;
  closedHostPrivateWsBytes: number | null;
  closedHostPrivateBytes: number | null;
  closedHandleCount: number | null;
  closedGdiObjectCount: number | null;
  closedUserObjectCount: number | null;
  closedWebview2ProcessCount: number | null;
  webview2ShutdownMs: number | null;
  error: string | null;
}

export interface BenchmarkMilestones {
  initialHostPrivateWsBytes: number | null;
  initialHostPrivateBytes: number | null;
  initialHandleCount: number | null;
  initialGdiObjectCount: number | null;
  initialUserObjectCount: number | null;
  afterFirstClosePrivateWsBytes: number | null;
  afterFirstClosePrivateBytes: number | null;
  afterCycle10PrivateWsBytes: number | null;
  afterCycle10PrivateBytes: number | null;
  afterCycle25PrivateWsBytes: number | null;
  afterCycle25PrivateBytes: number | null;
  afterCycle50PrivateWsBytes: number | null;
  afterCycle50PrivateBytes: number | null;
  growth10To50Bytes: number | null;
  growth10To50PrivateBytes: number | null;
  handleDeltaInitialToEnd: number | null;
  handleDelta10To50: number | null;
  gdiDeltaInitialToEnd: number | null;
  userDeltaInitialToEnd: number | null;
  postSettleHandleCount: number | null;
  postSettleIdleCpuPercent: number | null;
  maxWebview2ShutdownMs: number | null;
  errorCount: number;
}

export interface BenchmarkReport {
  schemaVersion: number;
  appVersion: string;
  isPreviewMock: boolean;
  state: BenchmarkState;
  plannedCycles: number;
  completedCycles: number;
  startedAtUptimeMs: number;
  finishedAtUptimeMs: number | null;
  milestones: BenchmarkMilestones;
  samples: BenchmarkCycleSample[];
  targetEvaluations: TargetEvaluation[];
  notes: string[];
}

export interface DiagnosticEntry {
  uptimeMs: number;
  level: string;
  category: string;
  message: string;
}

export interface ExportReportResult {
  saved: boolean;
  format: ExportFormat;
  fileName: string | null;
  bytesWritten: number | null;
}

// ---------------- Domain & Policy Types (v0.1.0 — Shared with Android) ----------------

export type PlanType = 'PHONE_LOCK' | 'APP_LOCK';
export type PlanState = 'OFF' | 'SCHEDULED' | 'GUARD' | 'ACTIVE';
export type ChangeOutcome = 'APPLIED' | 'REQUESTED' | 'PARTIAL';
export type ThemeMode = 'dark' | 'light';
export type AppCandidateSource = 'running' | 'installed' | 'suggested';
export type EnforcementMode = 'none' | 'app_block' | 'normal_focus' | 'strict_focus';

export interface DesktopAppCandidate {
  executableName: string;
  displayLabel: string;
  source: AppCandidateSource;
}

export interface EnforcementStatus {
  activeMode: EnforcementMode;
  strictLockActive: boolean;
  overlayVisible: boolean;
  enforcementHookActive: boolean;
  systemEventsListening: boolean;
  enforcedApps: string[];
  activeBlockedDomains: string[];
  blockedAttemptsCount: number;
  lastBlockedApp: string | null;
  trayExitLocked: boolean;
  autoStartEnabled: boolean;
  autoStartLocked: boolean;
  browserBridgeEnabled: boolean;
  browserBridgePort: number;
  browserBridgeConnected: boolean;
}

export interface DailyFocusBucket {
  date: string;
  focusMinutes: number;
  completedSessions: number;
  blockedAttempts: number;
}

export interface FocusAnalyticsSummary {
  todayDate: string;
  todayFocusMinutes: number;
  todayCompletedSessions: number;
  todayBlockedAttempts: number;
  totalFocusMinutes: number;
  totalCompletedSessions: number;
  totalBlockedAttempts: number;
  currentStreakDays: number;
  bestStreakDays: number;
  last7Days: DailyFocusBucket[];
}

export interface PolicySyncResult {
  completed: boolean;
  fileName: string | null;
  importedCount: number;
  messageFa: string;
  state: DesktopPolicyOverview;
}

export interface Plan {
  id: string;
  name: string;
  type: PlanType;
  enabled: boolean;
  startTime: string; // "HH:MM"
  endTime: string; // "HH:MM"
  days: number[]; // ISO 1=Mon..7=Sun
  strict: boolean;
  guardMinutes: number;
  packages: string[];
  blockedDomains: string[];
  muteMessages: boolean;
}

export interface ProtectionSettings {
  masterEnabled: boolean;
  lockHoursStart: string;
  lockHoursEnd: string;
  rejectCalls: boolean;
  muteMessages: boolean;
  allowRepeatedCalls: boolean;
}

export interface DelayDeadline {
  dueWall: number;
  dueElapsed: number;
  createdElapsed: number;
  boot: number;
  delayMs: number;
}

export type PendingChange =
  | {
      kind: 'plan';
      id: string;
      deadline: DelayDeadline;
      base: Plan;
      target: Plan | null;
    }
  | {
      kind: 'settings';
      id: string;
      deadline: DelayDeadline;
      base: ProtectionSettings;
      target: ProtectionSettings;
    };

export interface PlanOccurrence {
  plan: Plan;
  guardStartEpochMs: number;
  startEpochMs: number;
  endEpochMs: number;
}

export interface ProtectionSnapshot {
  nowEpochMs: number;
  settings: ProtectionSettings;
  planStates: Record<string, PlanState>;
  occurrences: PlanOccurrence[];
  activePlans: Plan[];
  timerRemainingMs: number;
  lockHoursActive: boolean;
  nextBoundaryEpochMs: number | null;
  clockSuspect: boolean;
  strictEnabled: boolean;
  lockHoursGuardActive: boolean;
  pending: PendingChange[];
  failOpenProblem: string | null;
  timerActive: boolean;
  running: boolean;
  guardActive: boolean;
  tamperLocked: boolean;
  lockWindowActive: boolean;
  canLoosenSettings: boolean;
  canDisableMaster: boolean;
  canFileLoosening: boolean;
  looseningWindowOpen: boolean;
  phoneLockActive: boolean;
  strictPhoneLockActive: boolean;
  strictFocusActive: boolean;
  muteMessagesActive: boolean;
  sensitiveProtectionActive: boolean;
  blockedPackages: string[];
  blockedDomains: string[];
  nextPlanStartEpochMs: number | null;
  nextPlanName: string | null;
  immediateLockReasonFa: string | null;
  settingsLockReasonFa: string | null;
}

export interface UiPreferences {
  themeMode: ThemeMode;
  reducedMotion: boolean;
  browserBridgeEnabled: boolean;
}

export interface DesktopPolicyOverview {
  appVersion: string;
  isPreviewMock: boolean;
  plans: Plan[];
  settings: ProtectionSettings;
  snapshot: ProtectionSnapshot;
  planEditLockReasons: Record<string, string>;
  timerDurationMs: number;
  clockOffsetMs: number;
  loadProblem: string | null;
  failOpenProblem: string | null;
  storageDirLabel: string;
  ui: UiPreferences;
  enforcement: EnforcementStatus;
  analytics: FocusAnalyticsSummary;
}

export interface PolicyMutationResult {
  outcome: ChangeOutcome;
  messageFa: string;
  state: DesktopPolicyOverview;
}

export interface BackendSubscriptions {
  onPolicyUpdated: (cb: (state: DesktopPolicyOverview) => void) => Promise<() => void>;
  onForegroundChanged: (cb: (info: ForegroundAppInfo) => void) => Promise<() => void>;
  onOverlayFinished: (cb: (res: OverlayExperimentResult) => void) => Promise<() => void>;
  onBenchmarkUpdated: (cb: (rep: BenchmarkReport) => void) => Promise<() => void>;
  onFocusSection: (cb: (section: string) => void) => Promise<() => void>;
}

export interface BackendAdapter extends BackendSubscriptions {
  readonly isPreviewMock: boolean;
  // v0.1.0 Policy, Plans, Timer & Settings
  getPolicyState(): Promise<DesktopPolicyOverview>;
  listDesktopApps(): Promise<DesktopAppCandidate[]>;
  reconcilePolicy(): Promise<DesktopPolicyOverview>;
  savePlan(plan: Plan, original: Plan | null): Promise<PolicyMutationResult>;
  deletePlan(plan: Plan): Promise<PolicyMutationResult>;
  updateSettings(next: ProtectionSettings, previous: ProtectionSettings): Promise<PolicyMutationResult>;
  cancelPendingChange(id: string): Promise<PolicyMutationResult>;
  startOneShotTimer(minutes: number): Promise<PolicyMutationResult>;
  setUiPreferences(themeMode: ThemeMode, reducedMotion: boolean): Promise<DesktopPolicyOverview>;
  setAutostart(enabled: boolean): Promise<DesktopPolicyOverview>;
  setBrowserBridge(enabled: boolean): Promise<DesktopPolicyOverview>;
  exportPolicyBundle(): Promise<PolicySyncResult>;
  importPolicyBundle(): Promise<PolicySyncResult>;
  // v0.0.2 Diagnostics, Overlay & Benchmark
  getDiagnostics(): Promise<ProcessDiagnostics>;
  runMemoryProbe(): Promise<ProcessDiagnostics>;
  setForegroundMonitoring(enabled: boolean): Promise<boolean>;
  triggerFocusOverlay(): Promise<OverlayExperimentResult>;
  startBenchmark(cycles?: number): Promise<BenchmarkReport>;
  cancelBenchmark(): Promise<BenchmarkReport>;
  getBenchmarkReport(): Promise<BenchmarkReport>;
  exportReport(format: ExportFormat): Promise<ExportReportResult>;
  getDiagnosticLogs(): Promise<DiagnosticEntry[]>;
  buildClipboardSummary(): Promise<string>;
}
