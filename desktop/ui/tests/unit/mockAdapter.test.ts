import { describe, expect, it } from 'vitest';
import { backend, MOCK_ADAPTER_SENTINEL } from '../../src/api/mockAdapter';

describe('Browser preview mock adapter', () => {
  it('marks all diagnostics clearly as preview demonstration data and never marks targets passed', async () => {
    expect(backend.isPreviewMock).toBe(true);
    expect(MOCK_ADAPTER_SENTINEL).toBe('__HYPERFOCUS_PREVIEW_MOCK_ONLY__');

    const diag = await backend.getDiagnostics();
    expect(diag.isPreviewMock).toBe(true);
    expect(diag.targetEvaluations.length).toBe(8);
    for (const evaluation of diag.targetEvaluations) {
      expect(evaluation.status).toBe('untested');
    }
  });

  it('supports foreground monitoring toggle and overlay experiment', async () => {
    const enabled = await backend.setForegroundMonitoring(true);
    expect(enabled).toBe(true);

    const overlay = await backend.triggerFocusOverlay();
    expect(overlay.monitorCount).toBeGreaterThanOrEqual(1);

    const disabled = await backend.setForegroundMonitoring(false);
    expect(disabled).toBe(false);
  });
});
