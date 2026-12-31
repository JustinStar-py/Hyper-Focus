const connBadge = document.getElementById('connBadge');
const modeLabel = document.getElementById('modeLabel');
const effectiveList = document.getElementById('effectiveList');
const emptyEffective = document.getElementById('emptyEffective');
const manualList = document.getElementById('manualList');
const addForm = document.getElementById('addForm');
const domainInput = document.getElementById('domainInput');
const errorText = document.getElementById('errorText');
const syncBtn = document.getElementById('syncBtn');

function modeToPersian(mode, strictActive) {
  if (strictActive || mode === 'strict_focus') return 'قفل سخت‌گیر فعال';
  if (mode === 'normal_focus') return 'تمرکز عادی فعال';
  if (mode === 'app_block') return 'مسدودسازی برنامه و وب‌سایت';
  return 'آماده (آزاد)';
}

function showError(msg) {
  if (!errorText) return;
  if (!msg) {
    errorText.hidden = true;
    errorText.textContent = '';
  } else {
    errorText.hidden = false;
    errorText.textContent = msg;
  }
}

function render(data) {
  if (connBadge) {
    connBadge.textContent = data.connected ? 'متصل به دسکتاپ' : 'آفلاین (بدون دسکتاپ)';
    connBadge.className = data.connected ? 'badge ok' : 'badge warn';
  }
  if (modeLabel) {
    modeLabel.textContent = modeToPersian(
      data.desktopStatus?.activeMode ?? 'none',
      Boolean(data.desktopStatus?.strictFocusActive),
    );
  }

  if (effectiveList && emptyEffective) {
    effectiveList.innerHTML = '';
    const list = data.effectiveDomains ?? [];
    emptyEffective.hidden = list.length > 0;
    for (const dom of list) {
      const li = document.createElement('li');
      li.className = 'chip';
      li.dir = 'ltr';
      li.textContent = dom;
      effectiveList.appendChild(li);
    }
  }

  if (manualList) {
    manualList.innerHTML = '';
    const locked = Boolean(data.desktopStatus?.strictFocusActive);
    for (const dom of data.manualDomains ?? []) {
      const li = document.createElement('li');
      li.className = 'manual-item';
      const span = document.createElement('span');
      span.dir = 'ltr';
      span.textContent = dom;
      li.appendChild(span);

      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'remove-btn';
      btn.textContent = locked ? 'قفل' : 'حذف';
      btn.disabled = locked;
      btn.addEventListener('click', async () => {
        showError(null);
        const resp = await chrome.runtime.sendMessage({
          type: 'REMOVE_MANUAL_DOMAIN',
          domain: dom,
        });
        if (!resp?.ok) {
          showError(resp?.error ?? 'خطا در حذف دامنه');
          return;
        }
        render(resp.data);
      });
      li.appendChild(btn);
      manualList.appendChild(li);
    }
  }
}

async function triggerSync() {
  showError(null);
  const resp = await chrome.runtime.sendMessage({ type: 'SYNC_NOW' });
  if (resp?.ok) {
    render(resp.data);
  } else {
    showError(resp?.error ?? 'همگام‌سازی ناموفق بود.');
  }
}

syncBtn?.addEventListener('click', async () => {
  await triggerSync();
});

addForm?.addEventListener('submit', async (e) => {
  e.preventDefault();
  showError(null);
  const val = domainInput?.value?.trim() ?? '';
  if (!val) return;
  const resp = await chrome.runtime.sendMessage({
    type: 'ADD_MANUAL_DOMAIN',
    domain: val,
  });
  if (!resp?.ok) {
    showError(resp?.error ?? 'افزودن دامنه ناموفق بود.');
    return;
  }
  if (domainInput) domainInput.value = '';
  render(resp.data);
});

void triggerSync();
