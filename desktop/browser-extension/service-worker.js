const BRIDGE_URL = 'http://127.0.0.1:47921/v1/status';
const SYNC_ALARM_NAME = 'hyperfocus-bridge-sync';
const STORAGE_KEYS = {
  LAST_STATUS: 'hfLastStatus',
  CONNECTED: 'hfBridgeConnected',
  LAST_SYNC_MS: 'hfLastSyncMs',
  MANUAL_DOMAINS: 'hfManualDomains',
};

function normalizeDomain(raw) {
  if (typeof raw !== 'string') return null;
  const trimmed = raw.trim().toLowerCase();
  if (!trimmed || trimmed.length > 253) return null;
  const withoutScheme = trimmed.replace(/^https?:\/\//, '');
  const host = withoutScheme
    .split(/[/?#]/)[0]
    .split(':')[0]
    .replace(/\.+$/, '')
    .replace(/^www\./, '');
  if (!host || !host.includes('.') || host === 'localhost' || host.includes('..')) {
    return null;
  }
  if (!/^[a-z0-9.-]+$/.test(host)) return null;
  if (/^\d+(\.\d+)+$/.test(host)) return null;
  return host;
}

async function applyBlockingRules(domains, releaseEpochMs, strictFocusActive) {
  const unique = Array.from(new Set(domains.map(normalizeDomain).filter(Boolean))).sort();
  const existing = await chrome.declarativeNetRequest.getDynamicRules();
  const removeRuleIds = existing.map((r) => r.id);

  const addRules = [];
  let nextId = 1;
  const untilParam = releaseEpochMs ? `&until=${encodeURIComponent(String(releaseEpochMs))}` : '';
  const strictParam = strictFocusActive ? '&strict=1' : '';

  for (const domain of unique) {
    // 1) Redirect top-level page loads to the offline Persian RTL Hyper Focus block page.
    addRules.push({
      id: nextId++,
      priority: 2,
      action: {
        type: 'redirect',
        redirect: {
          extensionPath: `/blocked.html?domain=${encodeURIComponent(domain)}${untilParam}${strictParam}`,
        },
      },
      condition: {
        urlFilter: `||${domain}^`,
        resourceTypes: ['main_frame'],
      },
    });

    // 2) Block embedded frames/media/API calls to the blocked domain so embeds cannot leak through.
    addRules.push({
      id: nextId++,
      priority: 1,
      action: { type: 'block' },
      condition: {
        urlFilter: `||${domain}^`,
        resourceTypes: ['sub_frame', 'xmlhttprequest', 'media', 'websocket'],
      },
    });
  }

  await chrome.declarativeNetRequest.updateDynamicRules({
    removeRuleIds,
    addRules,
  });

  if (strictFocusActive) {
    await chrome.action.setBadgeText({ text: 'LOCK' });
    await chrome.action.setBadgeBackgroundColor({ color: '#FF7B89' });
  } else if (unique.length > 0) {
    await chrome.action.setBadgeText({ text: String(unique.length) });
    await chrome.action.setBadgeBackgroundColor({ color: '#FFC85C' });
  } else {
    await chrome.action.setBadgeText({ text: '' });
  }
}

async function syncFromDesktop() {
  const stored = await chrome.storage.local.get([
    STORAGE_KEYS.MANUAL_DOMAINS,
    STORAGE_KEYS.LAST_STATUS,
  ]);
  const manualDomains = Array.isArray(stored[STORAGE_KEYS.MANUAL_DOMAINS])
    ? stored[STORAGE_KEYS.MANUAL_DOMAINS]
    : [];

  let connected = false;
  let desktopStatus = null;

  try {
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 1500);
    try {
      const resp = await fetch(BRIDGE_URL, {
        method: 'GET',
        cache: 'no-store',
        signal: controller.signal,
      });
      if (resp.ok) {
        desktopStatus = await resp.json();
        connected = true;
      }
    } finally {
      clearTimeout(timer);
    }
  } catch {
    connected = false;
  }

  const desktopDomains = Array.isArray(desktopStatus?.blockedDomains)
    ? desktopStatus.blockedDomains
    : [];
  const strictActive = Boolean(desktopStatus?.strictFocusActive);
  const releaseEpochMs =
    typeof desktopStatus?.releaseEpochMs === 'number' ? desktopStatus.releaseEpochMs : null;

  const effectiveDomains = [...desktopDomains, ...manualDomains];
  await applyBlockingRules(effectiveDomains, releaseEpochMs, strictActive);

  await chrome.storage.local.set({
    [STORAGE_KEYS.CONNECTED]: connected,
    [STORAGE_KEYS.LAST_STATUS]: desktopStatus,
    [STORAGE_KEYS.LAST_SYNC_MS]: Date.now(),
  });

  return {
    connected,
    desktopStatus,
    manualDomains,
    effectiveDomains: Array.from(new Set(effectiveDomains.map(normalizeDomain).filter(Boolean))).sort(),
  };
}

async function ensureSyncAlarm() {
  const existing = await chrome.alarms.get(SYNC_ALARM_NAME);
  if (!existing) {
    // 0.5 minutes (30s) is the minimum supported MV3 alarm cadence.
    await chrome.alarms.create(SYNC_ALARM_NAME, { periodInMinutes: 0.5 });
  }
}

chrome.runtime.onInstalled.addListener(async () => {
  await ensureSyncAlarm();
  await syncFromDesktop();
});

chrome.runtime.onStartup.addListener(async () => {
  await ensureSyncAlarm();
  await syncFromDesktop();
});

chrome.alarms.onAlarm.addListener(async (alarm) => {
  if (alarm.name === SYNC_ALARM_NAME) {
    await syncFromDesktop();
  }
});

chrome.runtime.onMessage.addListener((message, _sender, sendResponse) => {
  (async () => {
    try {
      if (message?.type === 'SYNC_NOW') {
        const res = await syncFromDesktop();
        sendResponse({ ok: true, data: res });
        return;
      }

      if (message?.type === 'ADD_MANUAL_DOMAIN') {
        const normalized = normalizeDomain(message.domain);
        if (!normalized) {
          sendResponse({ ok: false, error: 'دامنه نامعتبر است (مثلاً youtube.com).' });
          return;
        }
        const stored = await chrome.storage.local.get(STORAGE_KEYS.MANUAL_DOMAINS);
        const list = Array.isArray(stored[STORAGE_KEYS.MANUAL_DOMAINS])
          ? stored[STORAGE_KEYS.MANUAL_DOMAINS]
          : [];
        if (!list.includes(normalized)) {
          list.push(normalized);
          list.sort();
          await chrome.storage.local.set({ [STORAGE_KEYS.MANUAL_DOMAINS]: list });
        }
        const res = await syncFromDesktop();
        sendResponse({ ok: true, data: res });
        return;
      }

      if (message?.type === 'REMOVE_MANUAL_DOMAIN') {
        const stored = await chrome.storage.local.get([
          STORAGE_KEYS.MANUAL_DOMAINS,
          STORAGE_KEYS.LAST_STATUS,
        ]);
        if (stored[STORAGE_KEYS.LAST_STATUS]?.strictFocusActive) {
          sendResponse({
            ok: false,
            error: 'در زمان تمرکز سخت‌گیر دسکتاپ، حذف دامنه قفل است.',
          });
          return;
        }
        const list = (Array.isArray(stored[STORAGE_KEYS.MANUAL_DOMAINS])
          ? stored[STORAGE_KEYS.MANUAL_DOMAINS]
          : []
        ).filter((d) => d !== message.domain);
        await chrome.storage.local.set({ [STORAGE_KEYS.MANUAL_DOMAINS]: list });
        const res = await syncFromDesktop();
        sendResponse({ ok: true, data: res });
        return;
      }

      sendResponse({ ok: false, error: 'Unknown message' });
    } catch (err) {
      sendResponse({ ok: false, error: String(err) });
    }
  })();
  return true;
});
