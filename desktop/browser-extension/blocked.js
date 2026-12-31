const PERSIAN_DIGITS = ['۰', '۱', '۲', '۳', '۴', '۵', '۶', '۷', '۸', '۹'];

function toPersianDigits(text) {
  return String(text).replace(/\d/g, (d) => PERSIAN_DIGITS[Number(d)] ?? d);
}

function formatTehranClock(epochMs) {
  const tehranMs = epochMs + 210 * 60_000;
  const d = new Date(tehranMs);
  const hh = String(d.getUTCHours()).padStart(2, '0');
  const mm = String(d.getUTCMinutes()).padStart(2, '0');
  return toPersianDigits(`${hh}:${mm}`);
}

function formatCountdown(remainingMs) {
  const totalSec = Math.max(0, Math.ceil(remainingMs / 1000));
  const h = Math.floor(totalSec / 3600);
  const m = Math.floor((totalSec % 3600) / 60);
  const s = totalSec % 60;
  if (h > 0) {
    return toPersianDigits(
      `${String(h).padStart(2, '0')}:${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`,
    );
  }
  return toPersianDigits(`${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`);
}

const params = new URLSearchParams(window.location.search);
const domain = params.get('domain') || 'وب‌سایت مسدودشده';
const untilRaw = params.get('until');
const untilMs = untilRaw ? Number(untilRaw) : null;
const isStrict = params.get('strict') === '1';

const domainEl = document.getElementById('domainName');
const countdownEl = document.getElementById('countdown');
const subtitleEl = document.getElementById('subtitle');
const releaseEl = document.getElementById('releaseLine');

if (domainEl) domainEl.textContent = domain;
if (subtitleEl && isStrict) {
  subtitleEl.textContent =
    'حالت تمرکز سخت‌گیر هایپرفوکوس فعال است. تا پایان کامل جلسه دسترسی به این دامنه قفل است.';
}

function updateClock() {
  if (!untilMs || !Number.isFinite(untilMs)) {
    if (countdownEl) countdownEl.textContent = 'قفل فعال';
    if (releaseEl) releaseEl.textContent = 'مدیریت از طریق Hyper Focus Desktop';
    return;
  }
  const rem = untilMs - Date.now();
  if (rem <= 0) {
    if (countdownEl) countdownEl.textContent = toPersianDigits('00:00');
    if (releaseEl) releaseEl.textContent = 'بازه به پایان رسید — می‌توانید صفحه را مجدد باز کنید.';
    return;
  }
  if (countdownEl) countdownEl.textContent = formatCountdown(rem);
  if (releaseEl) {
    releaseEl.textContent = `زمان آزادسازی: ساعت ${formatTehranClock(untilMs)} (به وقت ایران)`;
  }
}

updateClock();
setInterval(updateClock, 1000);
