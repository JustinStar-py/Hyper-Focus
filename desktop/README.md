# Hyper Focus Desktop — v0.0.1 (Proof of Concept)

نسخه آزمایشی دسکتاپ **Hyper Focus** برای ویندوز x64 بر پایهٔ معماری ترکیبی **Hybrid B+**:
- میزبان تک‌پروسهٔ بومی **Rust + Tauri v2** با رهاسازی کامل WebView2 هنگام بستن داشبورد
- رابط کاربری فارسی RTL با **Svelte 5 + TypeScript + Vite + Custom CSS** (هم‌راستا با `PixelTheme.kt` اندروید)
- **صفحه تمرکز بومی Win32** مستقل از WebView2 از طریق `windows-rs`
- بیلد، تست و بسته‌بندی ۱۰۰٪ از طریق **GitHub Actions** بدون نصب هیچ SDK یا پکیج محلی

## ساختار پروژه

- `desktop/crates/hyperfocus-core/`: منطق خالص Rust برای مدل‌های تشخیصی، ارزیابی اهداف مهندسی، محاسبهٔ نقاط عطف ۵۰ چرخه، خروجی CSV/JSON و بافر حلقوی ۵۰تایی (`#![forbid(unsafe_code)]`).
- `desktop/crates/hyperfocus-win32/`: ایزولاسیون کامل APIهای ویندوز (`K32GetProcessMemoryInfo`، `SetWinEventHook`، `GetApplicationUserModelId`، پنجرهٔ بومی چندمانیتورهٔ Focus Overlay، دیالوگ ذخیرهٔ بومی، Mutex تک‌نمونه‌ای).
- `desktop/src-tauri/`: میزبان Tauri v2، منوی سینی سیستم فارسی، مدیریت ساخت/تخریب داشبورد، اجرای آزمایش ۵۰ مرحله‌ای و دستورات IPC با کمترین Capability.
- `desktop/ui/`: رابط کاربری Svelte 5 با آداپتور تایپ‌شده (`tauriAdapter.ts` برای تولید و `mockAdapter.ts` صرفاً برای پیش‌نمایش مرورگر).
- `desktop/scripts/preview-server.mjs`: سرور ایستای سبک Node.js بدون هیچ وابستگی خارجی برای بازکردن پیش‌نمایش UI در Chrome.

## راه‌اندازی CI و دریافت نخستین فایل EXE (بدون نصب SDK محلی)

### گام ۱: تولید و ثبت Lockfileها
1. پوش روی شاخهٔ دسکتاپ (مثلاً `desktop/v0.0.1-poc`) به‌صورت خودکار ورک‌فلو **`Desktop Lockfiles Bootstrap`** (`.github/workflows/desktop-lockfiles.yml`) را اجرا می‌کند (با مجوز فقط-خواندنی `contents: read`).
2. پس از اتمام ورک‌فلو، آرتیفکت `HyperFocus-Desktop-Lockfiles` را دانلود کنید:
   ```powershell
   gh run download --name HyperFocus-Desktop-Lockfiles --dir .\tmp-lockfiles
   Copy-Item .\tmp-lockfiles\Cargo.lock .\desktop\Cargo.lock
   Copy-Item .\tmp-lockfiles\package-lock.json .\desktop\ui\package-lock.json
   Remove-Item -Recurse -Force .\tmp-lockfiles
   ```
3. فایل‌های `desktop/Cargo.lock` و `desktop/ui/package-lock.json` را روی شاخهٔ دسکتاپ کامیت و پوش کنید.

### گام ۲: بیلد کامل و دانلود خروجی‌ها
با وجود هر دو lockfile، ورک‌فلو **`Build Hyper Focus Desktop (PoC)`** (`.github/workflows/desktop-build.yml`) به‌طور خودکار با `npm ci` و `cargo --locked` اجرا شده و پنج آرتیفکت زیر را تولید می‌کند:
1. **`HyperFocus-Desktop-Setup-x64`**: نصاب NSIS کاربرمحور (بدون نیاز به Administrator، همراه با WebView2 `embedBootstrapper`).
2. **`HyperFocus-Desktop-Portable-x64`**: بستهٔ ZIP پرتابل حاوی `hyper-focus.exe` (نیازمند WebView2 Evergreen Runtime که روی Windows 11 و بیشتر Windows 10ها از پیش نصب است).
3. **`HyperFocus-Desktop-UI-Preview`**: نسخهٔ کامپایل‌شدهٔ پیش‌نمایش مرورگر همراه با `preview-server.mjs`.
4. **`HyperFocus-Desktop-Screenshots`**: اسکرین‌شات‌های Playwright از تمام بخش‌های رابط فارسی RTL.
5. **`HyperFocus-Desktop-Checksums`**: فایل `SHA256SUMS.txt` شامل هش SHA-256 و حجم دقیق نصاب و بستهٔ پرتابل.

## اجرای پیش‌نمایش UI در مرورگر (بدون نصب هیچ پکیجی)

پس از دانلود و استخراج `HyperFocus-Desktop-UI-Preview`:
```powershell
node .\preview-server.mjs
```
سپس نشانی `http://127.0.0.1:4173` را در Chrome باز کنید.

## اجرای حالت پس‌زمینه و آزمایش‌ها در ویندوز

- اجرای عادی (بازکردن داشبورد + آیکون Tray):
  ```powershell
  .\hyper-focus.exe
  ```
- اجرای مستقیم بدون ساخت WebView2 (برای سنجش هدف `< 18 MB`):
  ```powershell
  .\hyper-focus.exe --background
  ```
- برای بررسی جزئیات معماری و روش دقیق بنچمارک به [DESKTOP_ARCHITECTURE.md](../docs/DESKTOP_ARCHITECTURE.md) و [DESKTOP_TEST_MATRIX.md](../docs/DESKTOP_TEST_MATRIX.md) مراجعه کنید.
