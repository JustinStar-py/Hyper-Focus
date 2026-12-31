import { invoke } from '@tauri-apps/api/core';
import { listen } from '@tauri-apps/api/event';
import type {
  BackendAdapter,
  BenchmarkReport,
  DesktopAppCandidate,
  DesktopPolicyOverview,
  DiagnosticEntry,
  ExportFormat,
  ExportReportResult,
  ForegroundAppInfo,
  OverlayExperimentResult,
  Plan,
  PolicyMutationResult,
  PolicySyncResult,
  ProcessDiagnostics,
  ProtectionSettings,
  ThemeMode,
} from '../contracts/types';

export const backend: BackendAdapter = {
  isPreviewMock: false,

  async getPolicyState(): Promise<DesktopPolicyOverview> {
    return invoke<DesktopPolicyOverview>('get_policy_state');
  },

  async listDesktopApps(): Promise<DesktopAppCandidate[]> {
    return invoke<DesktopAppCandidate[]>('list_desktop_apps');
  },

  async reconcilePolicy(): Promise<DesktopPolicyOverview> {
    return invoke<DesktopPolicyOverview>('reconcile_policy');
  },

  async savePlan(plan: Plan, original: Plan | null): Promise<PolicyMutationResult> {
    return invoke<PolicyMutationResult>('save_plan', { plan, original });
  },

  async deletePlan(plan: Plan): Promise<PolicyMutationResult> {
    return invoke<PolicyMutationResult>('delete_plan', { plan });
  },

  async updateSettings(
    next: ProtectionSettings,
    previous: ProtectionSettings,
  ): Promise<PolicyMutationResult> {
    return invoke<PolicyMutationResult>('update_settings', { next, previous });
  },

  async cancelPendingChange(id: string): Promise<PolicyMutationResult> {
    return invoke<PolicyMutationResult>('cancel_pending_change', { id });
  },

  async startOneShotTimer(minutes: number): Promise<PolicyMutationResult> {
    return invoke<PolicyMutationResult>('start_one_shot_timer', { minutes });
  },

  async setUiPreferences(
    themeMode: ThemeMode,
    reducedMotion: boolean,
  ): Promise<DesktopPolicyOverview> {
    return invoke<DesktopPolicyOverview>('set_ui_preferences', { themeMode, reducedMotion });
  },

  async setAutostart(enabled: boolean): Promise<DesktopPolicyOverview> {
    return invoke<DesktopPolicyOverview>('set_autostart', { enabled });
  },

  async setBrowserBridge(enabled: boolean): Promise<DesktopPolicyOverview> {
    return invoke<DesktopPolicyOverview>('set_browser_bridge', { enabled });
  },

  async exportPolicyBundle(): Promise<PolicySyncResult> {
    return invoke<PolicySyncResult>('export_policy_bundle');
  },

  async importPolicyBundle(): Promise<PolicySyncResult> {
    return invoke<PolicySyncResult>('import_policy_bundle');
  },

  async getDiagnostics(): Promise<ProcessDiagnostics> {
    return invoke<ProcessDiagnostics>('get_diagnostics');
  },

  async runMemoryProbe(): Promise<ProcessDiagnostics> {
    return invoke<ProcessDiagnostics>('run_memory_probe');
  },

  async setForegroundMonitoring(enabled: boolean): Promise<boolean> {
    return invoke<boolean>('set_foreground_monitoring', { enabled });
  },

  async triggerFocusOverlay(): Promise<OverlayExperimentResult> {
    return invoke<OverlayExperimentResult>('trigger_focus_overlay');
  },

  async startBenchmark(cycles = 50): Promise<BenchmarkReport> {
    return invoke<BenchmarkReport>('start_benchmark', { cycles });
  },

  async cancelBenchmark(): Promise<BenchmarkReport> {
    return invoke<BenchmarkReport>('cancel_benchmark');
  },

  async getBenchmarkReport(): Promise<BenchmarkReport> {
    return invoke<BenchmarkReport>('get_benchmark_report');
  },

  async exportReport(format: ExportFormat): Promise<ExportReportResult> {
    return invoke<ExportReportResult>('export_report', { format });
  },

  async getDiagnosticLogs(): Promise<DiagnosticEntry[]> {
    return invoke<DiagnosticEntry[]>('get_diagnostic_logs');
  },

  async buildClipboardSummary(): Promise<string> {
    return invoke<string>('build_clipboard_summary');
  },

  async onPolicyUpdated(cb: (state: DesktopPolicyOverview) => void): Promise<() => void> {
    const unlisten = await listen<DesktopPolicyOverview>('hf:policy-updated', (event) => {
      cb(event.payload);
    });
    return unlisten;
  },

  async onForegroundChanged(cb: (info: ForegroundAppInfo) => void): Promise<() => void> {
    const unlisten = await listen<ForegroundAppInfo>('hf:foreground-changed', (event) => {
      cb(event.payload);
    });
    return unlisten;
  },

  async onOverlayFinished(cb: (res: OverlayExperimentResult) => void): Promise<() => void> {
    const unlisten = await listen<OverlayExperimentResult>('hf:overlay-finished', (event) => {
      cb(event.payload);
    });
    return unlisten;
  },

  async onBenchmarkUpdated(cb: (rep: BenchmarkReport) => void): Promise<() => void> {
    const unlisten = await listen<BenchmarkReport>('hf:benchmark-updated', (event) => {
      cb(event.payload);
    });
    return unlisten;
  },

  async onFocusSection(cb: (section: string) => void): Promise<() => void> {
    const unlisten = await listen<string>('hf:focus-section', (event) => {
      cb(event.payload);
    });
    return unlisten;
  },
};
