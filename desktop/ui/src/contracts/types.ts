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

export interface BackendSubscriptions {
  onForegroundChanged: (cb: (info: ForegroundAppInfo) => void) => Promise<() => void>;
  onOverlayFinished: (cb: (res: OverlayExperimentResult) => void) => Promise<() => void>;
  onBenchmarkUpdated: (cb: (rep: BenchmarkReport) => void) => Promise<() => void>;
  onFocusSection: (cb: (section: string) => void) => Promise<() => void>;
}

export interface BackendAdapter extends BackendSubscriptions {
  readonly isPreviewMock: boolean;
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
