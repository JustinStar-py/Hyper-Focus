# Hyper Focus Desktop v0.0.2 — Architecture (Hybrid B+ PoC)

این سند معماری پیاده‌سازی‌شده در نسخه آزمایشی `v0.0.2` را برای اعتبارسنجی عملی پیش از ادغام در `main` و ورود به `v0.1.0` مستند می‌کند.

## ۱. الگوی پردازشی Hybrid B+

| جزء | پیاده‌سازی در v0.0.1 | دلیل معماری |
| :--- | :--- | :--- |
| میزبان پس‌زمینه و Tray | تک‌پروسه Rust + Tauri v2 (`hyper-focus.exe`) | صفر IPC اختصاصی در MVP، یکپارچگی ساده و شروع بدون WebView با `--background` |
| داشبورد و گزارش‌ها | Tauri v2 WebView2 (`Svelte 5 + TS + Custom CSS`) ساخت در لحظه و **تخریب کامل هنگام بستن** | رهاسازی درخت پروسه‌های `msedgewebview2.exe` هنگام بسته بودن پنجره |
| صفحه تمرکز (Focus Overlay) | پنجرهٔ بومی **Native Win32** (`windows-rs` + GDI + HiDPI + کنترل استاندارد `BUTTON`) | تأخیر بسیار پایین (هدف `< 150 ms`)، مستقل از WebView2، مصرف RAM ناچیز حتی روی چند مانیتور |
| تشخیص برنامه فعال | `SetWinEventHook(EVENT_SYSTEM_FOREGROUND, WINEVENT_OUTOFCONTEXT)` روی نخ اختصاصی با پیام‌حلقهٔ Win32 | کاملاً رویدادمحور بدون Polling؛ شناسایی Win32 و MSIX/UWP (`ApplicationFrameHost.exe` + `GetApplicationUserModelId`) |

## ۲. چرخه حیات پنجره و خروج امن

- آرایهٔ `app.windows` در `desktop/src-tauri/tauri.conf.json` خالی (`[]`) است.
- در اجرای `--background`، هیچ `WebviewWindow` ساخته نمی‌شود و تنها Tray و وضعیت Rust بالا می‌آیند.
- بستن داشبورد پنجره را `hide()` نمی‌کند؛ بلکه پنجره و WebView2 تخریب می‌شوند و `RunEvent::ExitRequested` با بررسی پرچم `explicit_exit` از خروج پروسهٔ Rust جلوگیری می‌کند (`api.prevent_exit()`).
- پس از رویداد `WindowEvent::Destroyed`، یک ناظر محدود (حداکثر ۱۵ ثانیه، غیرپیوسته) خروج پروسه‌های `msedgewebview2.exe` متعلق به همین پروسه را ثبت می‌کند.
- کلیک روی **«خروج کامل»** در منوی سینی سیستم، `explicit_exit = true` تنظیم کرده، مانیتور پیش‌زمینه و هر آزمایش در حال اجرا را متوقف می‌کند و با `app.exit(0)` کل پروسه را تمیز می‌بندد.

## ۳. جداسازی حافظه و روش اندازه‌گیری

- حافظهٔ پروسهٔ میزبان با `K32GetProcessMemoryInfo` و ساختار `PROCESS_MEMORY_COUNTERS_EX2` (برای `PrivateWorkingSetSize` و `PrivateUsage`) خوانده می‌شود. در بیلدهای قدیمی‌تر ویندوز که `EX2` پشتیبانی نشود، به `PROCESS_MEMORY_COUNTERS_EX` سقوط کرده و `PrivateWorkingSetSize` را صادقانه `در دسترس نیست` گزارش می‌دهد.
- پردازش‌های `msedgewebview2.exe` با پیمایش BFS روی درخت پردازش (`CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS)`) از ریشهٔ PID همین برنامه **همراه با ردیابی PIDهای مشاهده‌شده در حالت باز** بررسی می‌شوند؛ خروج کامل تنها در صورت دریافت قطعی `Some(0)` (و هرگز در صورت خطای اسنپ‌شات `None`) ثبت می‌گردد.
- شمارنده‌های `GDI Objects` و `USER Objects` از طریق `GetGuiResources` و هر دو معیار `Private Working Set` و `Private Bytes` در تمام نقاط عطف ثبت می‌شوند.
- مصرف پردازنده بیکار (`idle_tray_cpu_percent`) صرفاً در حالت بسته بودن داشبورد (Tray-Only) اندازه‌گیری می‌شود و جدا از مصرف لحظه‌ای هنگام باز بودن UI نمایش داده می‌شود.
- دیالوگ ذخیرهٔ فایل (`GetSaveFileNameW`) در یک پروسهٔ کمکی کوتاه‌عمر (`--internal-save-dialog`) اجرا می‌شود تا پس از بسته‌شدن دیالوگ، تمام DLLها و Handleهای Explorer/OneDrive به‌طور ۱۰۰٪ توسط سیستم‌عامل آزاد شوند و حافظهٔ پروسهٔ میزبان افزایش نیابد.

## ۴. ایزولاسیون امنیتی و حریم خصوصی

- در `desktop/src-tauri/capabilities/main.json` فقط `core:event:default` برای پنجرهٔ `"main"` فعال است؛ هیچ پلاگین `fs`، `shell` یا `http` نصب یا فعال نیست.
- CSP سخت‌گیرانه (`connect-src 'none'`، بدون اسکریپت یا فونت خارجی) و `withGlobalTauri: false`.
- ذخیرهٔ گزارش CSV/JSON از طریق دیالوگ بومی Win32 (`GetSaveFileNameW`) در Rust انجام می‌شود؛ فرانت‌اند هیچ مسیر دلخواهی را به Rust دیکته نمی‌کند.
- تشخیص برنامهٔ فعال فقط نام فایل اجرایی یا شناسهٔ پکیج (بدون مسیر پوشهٔ کاربر، بدون `GetWindowTextW`، بدون محتوای پنجره، بدون صفحه‌کلید، بدون اسکرین‌شات و بدون ذخیرهٔ تاریخچه) را نمایش می‌دهد.
- آداپتور `mockAdapter.ts` در `vite.config.ts` هنگام بیلد تولیدی به‌طور کامل از گراف ماژول حذف می‌شود و در CI نبود رشتهٔ نگهبان آن در `dist/` بررسی می‌گردد.

## ۵. محدودیت‌های شناخته‌شده در v0.0.1

- این نسخه یک **PoC آزمایشی** است و فاقد موتور زمان‌بندی، مسدودسازی خودکار برنامه‌ها، حالت سخت‌گیرانه، تأخیر ۶ساعته، شروع خودکار با ویندوز، Windows Service یا امضای کد (Code Signing) است.
- برنامه‌های اجراشده با دسترسی Administrator به‌دلیل **UIPI** ممکن است با وضعیت «سطح دسترسی بالاتر» گزارش شوند.
- بازی‌های Fullscreen Exclusive (DirectX/Vulkan) ممکن است روی پنجره‌های `WS_EX_TOPMOST` استاندارد نمایش داده شوند.
- در اجرای بدون امضای کد، ویندوز SmartScreen ممکن است هنگام اجرای نخستین نصاب یا EXE هشدار «ناشر ناشناس» نمایش دهد؛ صحت فایل را با `SHA256SUMS.txt` بررسی کنید.
- اگر معیارهای Go/No-Go حافظه یا رهاسازی WebView2 روی ویندوز واقعی رد شوند، معماری Crateها (`hyperfocus-core` و `hyperfocus-win32`) برای جداسازی Agent بومی Rust از UI (معماری C) آماده است.
