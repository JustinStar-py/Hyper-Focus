import type {
  BenchmarkState,
  ForegroundAppKind,
  OverlayDismissReason,
  PlanState,
  PlanType,
  TargetStatus,
} from '../contracts/types';

const PERSIAN_DIGITS = ['۰', '۱', '۲', '۳', '۴', '۵', '۶', '۷', '۸', '۹'];

/** Iranian week order (Saturday first) mapped to ISO day-of-week values (Mon=1..Sun=7). */
export const PERSIAN_WEEKDAYS: ReadonlyArray<{ iso: number; short: string; full: string }> = [
  { iso: 6, short: 'ش', full: 'شنبه' },
  { iso: 7, short: 'ی', full: 'یکشنبه' },
  { iso: 1, short: 'د', full: 'دوشنبه' },
  { iso: 2, short: 'س', full: 'سه‌شنبه' },
  { iso: 3, short: 'چ', full: 'چهارشنبه' },
  { iso: 4, short: 'پ', full: 'پنجشنبه' },
  { iso: 5, short: 'ج', full: 'جمعه' },
];

const TEHRAN_OFFSET_MS = 210 * 60_000;

export function toPersianDigits(input: string | number): string {
  return String(input).replace(/\d/g, (d) => PERSIAN_DIGITS[Number(d)]);
}

export function formatMb(bytes: number | null | undefined): string {
  if (bytes === null || bytes === undefined || Number.isNaN(bytes)) {
    return 'در دسترس نیست';
  }
  const mb = bytes / (1024 * 1024);
  return `${toPersianDigits(mb.toFixed(2))} مگابایت`;
}

export function formatSignedMb(bytes: number | null | undefined): string {
  if (bytes === null || bytes === undefined || Number.isNaN(bytes)) {
    return 'در دسترس نیست';
  }
  const sign = bytes > 0 ? '+' : bytes < 0 ? '−' : '';
  const mb = Math.abs(bytes) / (1024 * 1024);
  return `${sign}${toPersianDigits(mb.toFixed(2))} مگابایت`;
}

export function formatMs(ms: number | null | undefined): string {
  if (ms === null || ms === undefined || Number.isNaN(ms)) {
    return 'ثبت نشده';
  }
  return `${toPersianDigits(ms.toFixed(1))} میلی‌ثانیه`;
}

export function formatPercent(value: number | null | undefined): string {
  if (value === null || value === undefined || Number.isNaN(value)) {
    return 'در دسترس نیست';
  }
  return `${toPersianDigits(value.toFixed(2))}٪`;
}

export function formatCount(value: number | null | undefined): string {
  if (value === null || value === undefined || Number.isNaN(value)) {
    return 'در دسترس نیست';
  }
  return toPersianDigits(Math.round(value));
}

export function formatSignedCount(value: number | null | undefined): string {
  if (value === null || value === undefined || Number.isNaN(value)) {
    return 'در دسترس نیست';
  }
  const rounded = Math.round(value);
  const sign = rounded > 0 ? '+' : rounded < 0 ? '−' : '';
  return `${sign}${toPersianDigits(Math.abs(rounded))}`;
}

export function formatUptime(ms: number): string {
  const totalSec = Math.max(0, Math.floor(ms / 1000));
  const hours = Math.floor(totalSec / 3600);
  const mins = Math.floor((totalSec % 3600) / 60);
  const secs = totalSec % 60;
  const pad = (n: number) => String(n).padStart(2, '0');
  return toPersianDigits(`${pad(hours)}:${pad(mins)}:${pad(secs)}`);
}

export function formatCountdown(ms: number): string {
  const totalSec = Math.max(0, Math.ceil(ms / 1000));
  const hours = Math.floor(totalSec / 3600);
  const mins = Math.floor((totalSec % 3600) / 60);
  const secs = totalSec % 60;
  const pad = (n: number) => String(n).padStart(2, '0');
  if (hours > 0) {
    return toPersianDigits(`${pad(hours)}:${pad(mins)}:${pad(secs)}`);
  }
  return toPersianDigits(`${pad(mins)}:${pad(secs)}`);
}

export function formatTehranClock(epochMs: number | null | undefined): string {
  if (epochMs === null || epochMs === undefined || Number.isNaN(epochMs)) {
    return 'نامشخص';
  }
  const d = new Date(epochMs + TEHRAN_OFFSET_MS);
  const hh = String(d.getUTCHours()).padStart(2, '0');
  const mm = String(d.getUTCMinutes()).padStart(2, '0');
  return toPersianDigits(`${hh}:${mm}`);
}

export function formatTehranDayAndClock(epochMs: number | null | undefined): string {
  if (epochMs === null || epochMs === undefined || Number.isNaN(epochMs)) {
    return 'نامشخص';
  }
  const d = new Date(epochMs + TEHRAN_OFFSET_MS);
  const isoDow = ((d.getUTCDay() + 6) % 7) + 1;
  const dayName = PERSIAN_WEEKDAYS.find((w) => w.iso === isoDow)?.full ?? '';
  return `${dayName}، ساعت ${formatTehranClock(epochMs)}`;
}

export function computeWindowSpanMinutes(start: string, end: string): {
  minutes: number;
  overnight: boolean;
} | null {
  const parse = (s: string) => {
    const m = /^(\d{1,2}):(\d{2})$/.exec(s.trim());
    if (!m) return null;
    const hh = Number(m[1]);
    const mm = Number(m[2]);
    if (hh > 23 || mm > 59) return null;
    return hh * 60 + mm;
  };
  const s = parse(start);
  const e = parse(end);
  if (s === null || e === null || s === e) return null;
  const overnight = e < s;
  const minutes = ((e - s + 1440) % 1440) || 1440;
  return { minutes, overnight };
}

export function formatDurationPersian(minutes: number): string {
  const hrs = Math.floor(minutes / 60);
  const mins = minutes % 60;
  if (hrs > 0 && mins > 0) {
    return `${toPersianDigits(hrs)} ساعت و ${toPersianDigits(mins)} دقیقه`;
  }
  if (hrs > 0) {
    return `${toPersianDigits(hrs)} ساعت`;
  }
  return `${toPersianDigits(mins)} دقیقه`;
}

export function formatDaysSummary(days: number[]): string {
  const set = new Set(days);
  if (set.size === 7) return 'همه روزها';
  if (set.size === 0) return 'بدون روز';
  if (set.size === 2 && set.has(4) && set.has(5)) return 'پنجشنبه و جمعه';
  if (set.size === 5 && [6, 7, 1, 2, 3].every((d) => set.has(d))) return 'شنبه تا چهارشنبه';
  return PERSIAN_WEEKDAYS.filter((w) => set.has(w.iso))
    .map((w) => w.full)
    .join('، ');
}

export function planStateLabel(state: PlanState | undefined): string {
  switch (state) {
    case 'ACTIVE':
      return 'در حال اجرا';
    case 'GUARD':
      return 'در دوره گارد';
    case 'SCHEDULED':
      return 'زمان‌بندی‌شده';
    case 'OFF':
    default:
      return 'خاموش';
  }
}

export function planTypeLabel(type: PlanType): string {
  return type === 'PHONE_LOCK' ? 'تمرکز تمام‌صفحه' : 'محدودیت برنامه‌های منتخب';
}

export function targetStatusLabel(status: TargetStatus): string {
  switch (status) {
    case 'pass':
      return 'در محدوده هدف';
    case 'fail':
      return 'خارج از محدوده هدف';
    case 'unavailable':
      return 'در دسترس نیست';
    case 'untested':
      return 'آزمایش‌نشده';
  }
}

export function foregroundKindLabel(kind: ForegroundAppKind): string {
  switch (kind) {
    case 'win32':
      return 'برنامه Win32';
    case 'packaged_msix':
      return 'برنامه فروشگاه / MSIX';
    case 'inaccessible':
      return 'سطح دسترسی بالاتر (UIPI)';
    case 'unknown':
      return 'نامشخص';
  }
}

export function dismissReasonLabel(reason: OverlayDismissReason): string {
  switch (reason) {
    case 'auto_timeout5s':
      return 'بستن خودکار ۵ ثانیه‌ای';
    case 'escape_key':
      return 'کلید Esc';
    case 'close_button':
      return 'دکمه بستن';
    case 'system_close':
      return 'بستن سیستمی (Alt+F4)';
    case 'cancelled':
      return 'لغوشده';
    case 'error':
      return 'خطا';
  }
}

export function benchmarkStateLabel(state: BenchmarkState): string {
  switch (state) {
    case 'idle':
      return 'آماده اجرا';
    case 'running':
      return 'در حال اجرا';
    case 'completed':
      return 'تکمیل شد';
    case 'cancelled':
      return 'لغو شد';
    case 'failed':
      return 'ناموفق';
  }
}
