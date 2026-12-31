import { describe, expect, it } from 'vitest';
import { backend, MOCK_ADAPTER_SENTINEL } from '../../src/api/mockAdapter';

describe('Browser preview mock adapter', () => {
  it('explicitly marks diagnostics as preview mock and keeps targets untested', async () => {
    expect(backend.isPreviewMock).toBe(true);
    expect(MOCK_ADAPTER_SENTINEL).toBe('__HYPERFOCUS_PREVIEW_MOCK_ONLY__');

    const diag = await backend.getDiagnostics();
    expect(diag.isPreviewMock).toBe(true);
    expect(diag.appVersion).toBe('1.0.0');
    expect(diag.targetEvaluations.length).toBeGreaterThanOrEqual(7);
    expect(diag.targetEvaluations.every((t) => t.status === 'untested')).toBe(true);
  });

  it('supports v1.0.0 policy overview, app catalog, domains, autostart, browser bridge, analytics, and sync', async () => {
    const overview = await backend.getPolicyState();
    expect(overview.appVersion).toBe('1.0.0');
    expect(overview.plans.length).toBeGreaterThanOrEqual(2);
    expect(overview.plans[0].blockedDomains.length).toBeGreaterThan(0);
    expect(overview.enforcement.enforcementHookActive).toBe(true);
    expect(overview.enforcement.systemEventsListening).toBe(true);
    expect(overview.enforcement.browserBridgePort).toBe(47921);
    expect(overview.analytics.last7Days.length).toBe(7);

    const catalog = await backend.listDesktopApps();
    expect(catalog.some((a) => a.executableName === 'discord.exe')).toBe(true);

    const strictPlan = overview.plans.find((p) => p.strict)!;
    const req = await backend.deletePlan(strictPlan);
    expect(req.outcome).toBe('REQUESTED');
    expect(req.state.snapshot.pending.length).toBe(1);

    const pendingId = req.state.snapshot.pending[0].id;
    const cancelled = await backend.cancelPendingChange(pendingId);
    expect(cancelled.state.snapshot.pending.length).toBe(0);

    const autoOff = await backend.setAutostart(false);
    expect(autoOff.enforcement.autoStartEnabled).toBe(false);

    const bridgeOff = await backend.setBrowserBridge(false);
    expect(bridgeOff.ui.browserBridgeEnabled).toBe(false);

    const exported = await backend.exportPolicyBundle();
    expect(exported.completed).toBe(true);

    const imported = await backend.importPolicyBundle();
    expect(imported.completed).toBe(true);

    const light = await backend.setUiPreferences('light', true);
    expect(light.ui.themeMode).toBe('light');
    expect(light.ui.reducedMotion).toBe(true);

    const timerRes = await backend.startOneShotTimer(15);
    expect(timerRes.state.snapshot.timerActive).toBe(true);
    expect(timerRes.state.timerDurationMs).toBe(15 * 60_000);
  });
});
