import type {
  BenchmarkState,
  ForegroundAppKind,
  OverlayDismissReason,
  TargetStatus,
} from '../contracts/types';

const PERSIAN_DIGITS = ['۰', '۱', '۲', '۳', '۴', '۵', '۶', '۷', '۸', '۹'];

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
