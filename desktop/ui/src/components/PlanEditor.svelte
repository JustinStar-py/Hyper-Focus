<script lang="ts">
  import { onMount } from 'svelte';
  import { backend } from '../api';
  import type { DesktopAppCandidate, Plan, PlanType } from '../contracts/types';
  import {
    computeWindowSpanMinutes,
    formatDurationPersian,
    PERSIAN_WEEKDAYS,
    toPersianDigits,
  } from '../lib/format';
  import Icon from './Icon.svelte';

  interface Props {
    initialPlan: Plan | null;
    busy?: boolean;
    onSave: (plan: Plan, original: Plan | null) => Promise<void>;
    onCancel: () => void;
  }

  let { initialPlan, busy = false, onSave, onCancel }: Props = $props();

  let appCatalog = $state<DesktopAppCandidate[]>([]);
  let appSearch = $state('');
  let loadingCatalog = $state(false);

  async function refreshAppCatalog() {
    loadingCatalog = true;
    try {
      appCatalog = await backend.listDesktopApps();
    } catch {
      appCatalog = [];
    } finally {
      loadingCatalog = false;
    }
  }

  onMount(() => {
    void refreshAppCatalog();
  });

  let filteredCatalog = $derived.by(() => {
    const q = appSearch.trim().toLowerCase();
    if (!q) return appCatalog;
    return appCatalog.filter(
      (a) =>
        a.executableName.toLowerCase().includes(q) || a.displayLabel.toLowerCase().includes(q),
    );
  });

  function sourceLabelFa(source: DesktopAppCandidate['source']): string {
    if (source === 'running') return 'در حال اجرا';
    if (source === 'installed') return 'نصب‌شده';
    return 'پیشنهادی';
  }

  function toggleCatalogApp(exe: string) {
    if (packages.includes(exe)) {
      packages = packages.filter((p) => p !== exe);
    } else {
      packages = [...packages, exe].sort();
    }
    validationError = null;
  }

  let name = $state('');
  let planType = $state<PlanType>('PHONE_LOCK');
  let enabled = $state(true);
  let startTime = $state('23:00');
  let endTime = $state('05:00');
  let days = $state<number[]>([6, 7, 1, 2, 3, 4, 5]);
  let strict = $state(true);
  let guardMinutes = $state(30);
  let packages = $state<string[]>([]);
  let blockedDomains = $state<string[]>([]);
  let domainInput = $state('');
  let muteMessages = $state(true);
  let appInput = $state('');
  let validationError = $state<string | null>(null);

  const PRESET_DOMAINS = [
    'youtube.com',
    'instagram.com',
    'x.com',
    'reddit.com',
    'aparat.com',
    'twitch.tv',
    'telegram.org',
  ];

  $effect(() => {
    if (initialPlan) {
      name = initialPlan.name;
      planType = initialPlan.type;
      enabled = initialPlan.enabled;
      startTime = initialPlan.startTime;
      endTime = initialPlan.endTime;
      days = [...initialPlan.days];
      strict = initialPlan.strict;
      guardMinutes = initialPlan.guardMinutes;
      packages = [...initialPlan.packages];
      blockedDomains = [...(initialPlan.blockedDomains ?? [])];
      muteMessages = initialPlan.muteMessages;
    } else {
      name = '';
      planType = 'PHONE_LOCK';
      enabled = true;
      startTime = '23:00';
      endTime = '05:00';
      days = [6, 7, 1, 2, 3, 4, 5];
      strict = true;
      guardMinutes = 30;
      packages = [];
      blockedDomains = [];
      muteMessages = true;
    }
    appInput = '';
    domainInput = '';
    validationError = null;
  });

  let spanInfo = $derived(computeWindowSpanMinutes(startTime, endTime));

  function toggleDay(iso: number) {
    if (days.includes(iso)) {
      days = days.filter((d) => d !== iso);
    } else {
      days = [...days, iso].sort((a, b) => a - b);
    }
  }

  function setDayPreset(preset: 'all' | 'workdays' | 'weekend') {
    if (preset === 'all') days = [1, 2, 3, 4, 5, 6, 7];
    else if (preset === 'workdays') days = [1, 2, 3, 6, 7];
    else days = [4, 5];
  }

  function handleStrictToggle(checked: boolean) {
    strict = checked;
    if (checked && guardMinutes < 30) {
      guardMinutes = 30;
    }
  }

  function addExecutable(raw: string) {
    const cleaned = raw.trim().toLowerCase();
    if (!cleaned) return;
    if (/\s/.test(cleaned)) {
      validationError = 'نام فایل اجرایی نباید شامل فاصله باشد (مثلاً discord.exe).';
      return;
    }
    if (!packages.includes(cleaned)) {
      packages = [...packages, cleaned].sort();
    }
    appInput = '';
    validationError = null;
  }

  function removeExecutable(exe: string) {
    packages = packages.filter((p) => p !== exe);
  }

  function normalizeDomainInput(raw: string): string | null {
    const clean = raw
      .trim()
      .toLowerCase()
      .replace(/^https?:\/\//, '')
      .split(/[/?#]/)[0]
      .split(':')[0]
      .replace(/\.+$/, '')
      .replace(/^www\./, '');
    if (!clean || !clean.includes('.') || clean === 'localhost' || clean.includes('..')) {
      return null;
    }
    if (!/^[a-z0-9.-]+$/.test(clean) || /^\d+(\.\d+)+$/.test(clean)) return null;
    return clean;
  }

  function addDomain(raw: string) {
    const normalized = normalizeDomainInput(raw);
    if (!normalized) {
      validationError = 'دامنه وب‌سایت نامعتبر است (مثلاً youtube.com یا instagram.com).';
      return;
    }
    if (!blockedDomains.includes(normalized)) {
      blockedDomains = [...blockedDomains, normalized].sort();
    }
    domainInput = '';
    validationError = null;
  }

  function togglePresetDomain(dom: string) {
    if (blockedDomains.includes(dom)) {
      blockedDomains = blockedDomains.filter((d) => d !== dom);
    } else {
      blockedDomains = [...blockedDomains, dom].sort();
    }
    validationError = null;
  }

  function removeDomain(dom: string) {
    blockedDomains = blockedDomains.filter((d) => d !== dom);
  }

  async function handleSubmit(e: SubmitEvent) {
    e.preventDefault();
    validationError = null;

    if (!name.trim()) {
      validationError = 'نام طرح را بنویس.';
      return;
    }
    if (days.length === 0) {
      validationError = 'حداقل یک روز هفته انتخاب کن.';
      return;
    }
    if (!spanInfo) {
      validationError = 'ساعت شروع و پایان باید معتبر و متفاوت باشند.';
      return;
    }
    const clampedGuard = Math.round(Number(guardMinutes));
    if (Number.isNaN(clampedGuard) || clampedGuard < 0 || clampedGuard > 120) {
      validationError = 'مدت گارد باید بین ۰ و ۱۲۰ دقیقه باشد.';
      return;
    }
    if (strict && clampedGuard < 30) {
      validationError = 'طرح سخت‌گیر باید گاردی دست‌کم ۳۰ دقیقه‌ای داشته باشد.';
      return;
    }
    if (planType === 'APP_LOCK' && packages.length === 0) {
      validationError = 'برای محدودیت برنامه‌های منتخب حداقل یک فایل اجرایی اضافه کن.';
      return;
    }

    const plan: Plan = {
      id: initialPlan?.id ?? '',
      name: name.trim(),
      type: planType,
      enabled,
      startTime,
      endTime,
      days: [...days].sort((a, b) => a - b),
      strict,
      guardMinutes: clampedGuard,
      packages: planType === 'APP_LOCK' ? [...packages].sort() : [],
      blockedDomains: [...blockedDomains].sort(),
      muteMessages,
    };

    try {
      await onSave(plan, initialPlan);
    } catch (err) {
      validationError = String(err instanceof Error ? err.message : err);
    }
  }
</script>

<form class="editor-panel" onsubmit={handleSubmit}>
  <div class="editor-head">
    <div>
      <h3>{initialPlan ? `ویرایش طرح «${initialPlan.name}»` : 'ساخت طرح تمرکز جدید'}</h3>
      <p class="muted">
        زمان‌بندی‌ها بر اساس ساعت ایران (<bdi dir="ltr">Asia/Tehran</bdi>) و منطق مشترک اندروید
        ارزیابی می‌شوند.
      </p>
    </div>
    <button type="button" class="btn btn-ghost" onclick={onCancel} disabled={busy}>انصراف</button>
  </div>

  {#if validationError}
    <div class="editor-error" role="alert">
      <Icon name="warn" size={16} />
      <span>{validationError}</span>
    </div>
  {/if}

  <div class="form-grid">
    <label class="field">
      <span>نام طرح</span>
      <input
        type="text"
        bind:value={name}
        placeholder="مثلاً: خواب شبانه یا تمرکز کاری"
        maxlength={60}
        required
      />
    </label>

    <div class="field">
      <span>نوع محدودیت</span>
      <div class="segmented" role="radiogroup" aria-label="نوع محدودیت طرح">
        <button
          type="button"
          class="seg-btn"
          class:active={planType === 'PHONE_LOCK'}
          onclick={() => (planType = 'PHONE_LOCK')}
        >
          تمرکز تمام‌صفحه
        </button>
        <button
          type="button"
          class="seg-btn"
          class:active={planType === 'APP_LOCK'}
          onclick={() => (planType = 'APP_LOCK')}
        >
          برنامه‌های منتخب
        </button>
      </div>
    </div>
  </div>

  <div class="form-grid">
    <label class="field">
      <span>ساعت شروع</span>
      <input type="time" bind:value={startTime} dir="ltr" required />
    </label>

    <label class="field">
      <span>ساعت پایان</span>
      <input type="time" bind:value={endTime} dir="ltr" required />
    </label>
  </div>

  {#if spanInfo}
    <div class="span-hint">
      <Icon name="clock" size={15} />
      <span>
        مدت بازه: <strong>{formatDurationPersian(spanInfo.minutes)}</strong>
        {#if spanInfo.overnight}
          · <span class="overnight-tag">عبور از نیمه‌شب (تا بامداد روز بعد)</span>
        {/if}
      </span>
    </div>
  {/if}

  <div class="field">
    <div class="field-head">
      <span>روزهای هفته</span>
      <div class="preset-links">
        <button type="button" class="link-btn" onclick={() => setDayPreset('all')}>همه روزها</button>
        <button type="button" class="link-btn" onclick={() => setDayPreset('workdays')}>
          روزهای کاری
        </button>
        <button type="button" class="link-btn" onclick={() => setDayPreset('weekend')}>
          آخر هفته
        </button>
      </div>
    </div>
    <div class="days-row">
      {#each PERSIAN_WEEKDAYS as day (day.iso)}
        <button
          type="button"
          class="day-chip"
          class:selected={days.includes(day.iso)}
          aria-pressed={days.includes(day.iso)}
          title={day.full}
          onclick={() => toggleDay(day.iso)}
        >
          {day.short}
        </button>
      {/each}
    </div>
  </div>

  <div class="form-grid">
    <label class="toggle-card">
      <input
        type="checkbox"
        checked={strict}
        onchange={(e) => handleStrictToggle((e.currentTarget as HTMLInputElement).checked)}
      />
      <div>
        <strong>حالت سخت‌گیر (Strict)</strong>
        <p class="muted">
          گارد دست‌کم ۳۰ دقیقه پیش از شروع؛ هر کاهش سخت‌گیری پس از ۶ ساعت تأخیر اعمال می‌شود.
        </p>
      </div>
    </label>

    <label class="field">
      <span>
        مدت گارد پیش از شروع ({toPersianDigits(guardMinutes)} دقیقه)
      </span>
      <input
        type="range"
        min={strict ? 30 : 0}
        max={120}
        step={5}
        bind:value={guardMinutes}
      />
      <div class="range-scale tabular">
        <span>{strict ? '۳۰ دقیقه (حداقل سخت‌گیر)' : '۰ دقیقه'}</span>
        <span>۱۲۰ دقیقه</span>
      </div>
    </label>
  </div>

  {#if planType === 'APP_LOCK'}
    <div class="field">
      <div class="field-head">
        <span>انتخاب برنامه‌های مسدودشونده (از برنامه‌های فعال، نصب‌شده یا دستی)</span>
        <button
          type="button"
          class="link-btn"
          disabled={loadingCatalog}
          onclick={refreshAppCatalog}
        >
          {loadingCatalog ? 'در حال اسکن...' : 'به‌روزرسانی فهرست برنامه‌ها'}
        </button>
      </div>

      <div class="app-add-row">
        <input
          type="text"
          bind:value={appSearch}
          placeholder="جستجو بین برنامه‌ها (مثلاً discord یا chrome)..."
        />
        <input
          type="text"
          dir="ltr"
          bind:value={appInput}
          placeholder="یا نام فایل دستی: app.exe"
          onkeydown={(e) => {
            if (e.key === 'Enter') {
              e.preventDefault();
              addExecutable(appInput);
            }
          }}
        />
        <button
          type="button"
          class="btn btn-secondary"
          onclick={() => addExecutable(appInput)}
        >
          افزودن دستی
        </button>
      </div>

      {#if filteredCatalog.length > 0}
        <div class="catalog-grid">
          {#each filteredCatalog.slice(0, 18) as item (item.executableName)}
            {@const checked = packages.includes(item.executableName)}
            <button
              type="button"
              class="catalog-item"
              class:checked
              onclick={() => toggleCatalogApp(item.executableName)}
            >
              <span class="cat-main">
                <strong>{item.displayLabel}</strong>
                <code dir="ltr">{item.executableName}</code>
              </span>
              <span class="cat-src" class:src-run={item.source === 'running'}>
                {sourceLabelFa(item.source)}
              </span>
            </button>
          {/each}
        </div>
      {/if}

      {#if packages.length > 0}
        <div class="selected-apps">
          {#each packages as pkg (pkg)}
            <span class="app-chip" dir="ltr">
              <span>{pkg}</span>
              <button
                type="button"
                aria-label={`حذف ${pkg}`}
                onclick={() => removeExecutable(pkg)}
              >
                ×
              </button>
            </span>
          {/each}
        </div>
      {/if}
    </div>
  {/if}

  <div class="field">
    <div class="field-head">
      <span>وب‌سایت‌های مسدودشونده (همگام‌سازی با افزونه مرورگر MV3)</span>
    </div>
    <div class="app-add-row">
      <input
        type="text"
        dir="ltr"
        bind:value={domainInput}
        placeholder="مثلاً: youtube.com یا instagram.com"
        onkeydown={(e) => {
          if (e.key === 'Enter') {
            e.preventDefault();
            addDomain(domainInput);
          }
        }}
      />
      <button type="button" class="btn btn-secondary" onclick={() => addDomain(domainInput)}>
        افزودن دامنه
      </button>
    </div>
    <div class="preset-domains">
      {#each PRESET_DOMAINS as dom (dom)}
        <button
          type="button"
          class="domain-preset"
          class:selected={blockedDomains.includes(dom)}
          dir="ltr"
          onclick={() => togglePresetDomain(dom)}
        >
          {dom}
        </button>
      {/each}
    </div>
    {#if blockedDomains.length > 0}
      <div class="selected-apps">
        {#each blockedDomains as dom (dom)}
          <span class="app-chip domain-chip" dir="ltr">
            <span>{dom}</span>
            <button type="button" aria-label={`حذف ${dom}`} onclick={() => removeDomain(dom)}>
              ×
            </button>
          </span>
        {/each}
      </div>
    {/if}
  </div>

  <div class="form-grid">
    <label class="toggle-inline">
      <input type="checkbox" bind:checked={enabled} />
      <span>طرح فعال باشد</span>
    </label>
    <label class="toggle-inline">
      <input type="checkbox" bind:checked={muteMessages} />
      <span>بی‌صدا کردن اعلان‌ها در این طرح (هم‌ارز اندروید)</span>
    </label>
  </div>

  <div class="editor-actions">
    <button type="submit" class="btn btn-primary" disabled={busy}>
      <Icon name="check" size={16} />
      <span>{busy ? 'در حال ذخیره...' : initialPlan ? 'ذخیره تغییرات' : 'ایجاد طرح'}</span>
    </button>
    <button type="button" class="btn btn-secondary" onclick={onCancel} disabled={busy}>
      بستن ویرایشگر
    </button>
  </div>
</form>

<style>
  .editor-panel {
    background: var(--surface-elevated);
    border: 1px solid var(--border-strong);
    border-radius: var(--radius-lg);
    padding: 20px;
    display: flex;
    flex-direction: column;
    gap: 16px;
  }

  .editor-head {
    display: flex;
    justify-content: space-between;
    align-items: flex-start;
    gap: 12px;
  }

  .editor-head h3 {
    margin: 0;
    font-size: 16px;
  }

  .editor-head p {
    margin: 4px 0 0;
    font-size: 12.5px;
  }

  .editor-error {
    display: flex;
    align-items: center;
    gap: 8px;
    padding: 10px 12px;
    border-radius: var(--radius-md);
    background: var(--danger-container);
    border: 1px solid var(--danger);
    color: var(--danger);
    font-size: 13px;
  }

  .form-grid {
    display: grid;
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 14px;
  }

  .field {
    display: flex;
    flex-direction: column;
    gap: 6px;
  }

  .field > span,
  .field-head > span {
    font-size: 12.5px;
    color: var(--subtle);
    font-weight: 600;
  }

  .field-head {
    display: flex;
    justify-content: space-between;
    align-items: center;
    gap: 8px;
    flex-wrap: wrap;
  }

  .preset-links {
    display: flex;
    gap: 8px;
  }

  .link-btn {
    background: transparent;
    border: 0;
    color: var(--accent);
    font-size: 12px;
    cursor: pointer;
    padding: 2px 4px;
  }

  .link-btn:hover {
    text-decoration: underline;
  }

  input[type='text'],
  input[type='time'] {
    background: var(--code-bg);
    color: var(--ink);
    border: 1px solid var(--border-strong);
    border-radius: var(--radius-sm);
    padding: 8px 10px;
    min-height: 38px;
  }

  .segmented {
    display: grid;
    grid-template-columns: 1fr 1fr;
    gap: 6px;
    background: var(--code-bg);
    padding: 4px;
    border-radius: var(--radius-sm);
    border: 1px solid var(--border);
  }

  .seg-btn {
    border: 0;
    background: transparent;
    color: var(--subtle);
    padding: 6px 10px;
    border-radius: 6px;
    cursor: pointer;
    font-weight: 600;
    font-size: 13px;
  }

  .seg-btn.active {
    background: var(--accent-container);
    color: var(--accent);
  }

  .span-hint {
    display: flex;
    align-items: center;
    gap: 8px;
    padding: 8px 12px;
    border-radius: var(--radius-sm);
    background: var(--inset);
    font-size: 13px;
    color: var(--subtle);
  }

  .overnight-tag {
    color: var(--accent);
    font-weight: 600;
  }

  .days-row {
    display: flex;
    flex-wrap: wrap;
    gap: 8px;
  }

  .day-chip {
    width: 40px;
    height: 40px;
    border-radius: var(--radius-sm);
    border: 1px solid var(--border-strong);
    background: var(--code-bg);
    color: var(--subtle);
    font-weight: 700;
    cursor: pointer;
    transition: background var(--transition-fast), color var(--transition-fast);
  }

  .day-chip.selected {
    background: var(--accent);
    color: var(--on-accent);
    border-color: var(--accent);
  }

  .toggle-card {
    display: flex;
    align-items: flex-start;
    gap: 10px;
    padding: 12px;
    background: var(--inset);
    border: 1px solid var(--border);
    border-radius: var(--radius-md);
    cursor: pointer;
  }

  .toggle-card p {
    margin: 4px 0 0;
    font-size: 12px;
  }

  .range-scale {
    display: flex;
    justify-content: space-between;
    font-size: 11.5px;
    color: var(--subtle);
  }

  .app-add-row {
    display: flex;
    gap: 8px;
  }

  .app-add-row input {
    flex: 1;
  }

  .selected-apps {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
    margin-top: 6px;
  }

  .catalog-grid {
    display: grid;
    grid-template-columns: repeat(3, minmax(0, 1fr));
    gap: 8px;
    max-height: 210px;
    overflow-y: auto;
    padding: 4px 2px;
  }

  .catalog-item {
    display: flex;
    justify-content: space-between;
    align-items: center;
    gap: 8px;
    padding: 8px 10px;
    border-radius: var(--radius-sm);
    border: 1px solid var(--border);
    background: var(--code-bg);
    color: var(--ink);
    text-align: start;
    cursor: pointer;
    transition: border-color var(--transition-fast), background var(--transition-fast);
  }

  .catalog-item:hover {
    border-color: var(--border-strong);
  }

  .catalog-item.checked {
    background: var(--accent-container);
    border-color: var(--accent);
  }

  .cat-main {
    display: flex;
    flex-direction: column;
    min-width: 0;
  }

  .cat-main strong {
    font-size: 12.5px;
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .cat-main code {
    font-family: var(--font-mono);
    font-size: 11px;
    color: var(--subtle);
    white-space: nowrap;
    overflow: hidden;
    text-overflow: ellipsis;
  }

  .cat-src {
    font-size: 10.5px;
    padding: 2px 6px;
    border-radius: var(--radius-pill);
    background: var(--inset);
    color: var(--subtle);
    flex-shrink: 0;
  }

  .cat-src.src-run {
    background: var(--success-container);
    color: var(--success);
  }

  .app-chip {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    background: var(--accent-container);
    color: var(--accent);
    border-radius: var(--radius-pill);
    padding: 3px 10px;
    font-size: 12px;
    font-family: var(--font-mono);
  }

  .app-chip button {
    border: 0;
    background: transparent;
    color: inherit;
    cursor: pointer;
    font-size: 14px;
    line-height: 1;
    padding: 0;
  }

  .preset-domains {
    display: flex;
    flex-wrap: wrap;
    gap: 6px;
  }

  .domain-preset {
    border: 1px solid var(--border);
    background: var(--code-bg);
    color: var(--subtle);
    border-radius: var(--radius-pill);
    padding: 3px 10px;
    font-family: var(--font-mono);
    font-size: 11.5px;
    cursor: pointer;
    transition: background var(--transition-fast), color var(--transition-fast);
  }

  .domain-preset.selected {
    background: var(--danger-container);
    color: var(--danger);
    border-color: var(--danger);
  }

  .domain-chip {
    background: var(--danger-container);
    color: var(--danger);
  }

  .toggle-inline {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    font-size: 13px;
    cursor: pointer;
  }

  .editor-actions {
    display: flex;
    gap: 10px;
    flex-wrap: wrap;
    padding-top: 4px;
  }

  .btn {
    display: inline-flex;
    align-items: center;
    gap: 8px;
    border-radius: var(--radius-sm);
    padding: 8px 14px;
    font-weight: 600;
    font-size: 13px;
    cursor: pointer;
    border: 1px solid transparent;
  }

  .btn:disabled {
    opacity: 0.55;
    cursor: not-allowed;
  }

  .btn-primary {
    background: var(--accent);
    color: var(--on-accent);
  }

  .btn-secondary {
    background: var(--inset);
    color: var(--ink);
    border-color: var(--border-strong);
  }

  .btn-ghost {
    background: transparent;
    color: var(--subtle);
    border-color: var(--border);
  }

  .muted {
    color: var(--subtle);
  }

  @media (max-width: 760px) {
    .form-grid {
      grid-template-columns: 1fr;
    }
  }
</style>
