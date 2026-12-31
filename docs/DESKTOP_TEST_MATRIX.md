# Hyper Focus Desktop Test Matrix (`v0.2.0`)

## 1. Automated CI Checks (`desktop-build.yml`)

| Suite | Runner | What Is Verified |
|---|---|---|
| `cargo fmt --all -- --check` | Linux & Windows | Consistent Rust formatting across all 4 crates |
| `cargo clippy --locked -- -D warnings` | Linux & Windows | Zero compiler or Clippy warnings across all crates (including `hyperfocus-win32` Windows modules) |
| `hyperfocus-core` unit + `conformance_vectors` | Linux & Windows | All 5 shared JSON specs (`weekly_coverage`, `plan_engine`, `loosening`, `timer_and_delay`, `clock_consistency`), 10,080-minute brute-force oracle, IEEE CRC32 tamper detection, 6-hour delayed loosening lifecycle, protected Windows shell allowlist |
| `hyperfocus-storage` unit tests | Linux & Windows | Atomic write + CRC32 bit-flip corruption detection + automatic backup restore + runtime/timer reload + 50-entry bounded diagnostic ring |
| `tsc` + `svelte-check` + `vitest` | Linux | TypeScript types, Svelte 5 templates, Persian formatters, `Asia/Tehran` clock/span helpers, preview mock adapter (including `listDesktopApps` & `enforcement` status) |
| Production mock exclusion | Linux & Windows | Verifies `__HYPERFOCUS_PREVIEW_MOCK_ONLY__` is absent from `desktop/ui/dist/` |
| Playwright RTL screenshots | Linux (Chromium) | Captures 6 Persian RTL screenshots across Overview (with Win32 Enforcement Status card), Plans + Plan Editor (with live searchable App Picker), Timer (strict lock notice), Settings (Light Theme), Performance (Dark Theme), and Reports |

## 2. Real Windows Device Verification Checklist (`v0.2.0`)

1. **Startup & Idle Footprint:** Launch `hyper-focus.exe --background`; verify Tray starts with `0` `msedgewebview2.exe` processes, `EnforcementHook` + `SystemEventListener` active, and `0.00%` idle CPU.
2. **Real App Picker & `APP_LOCK` Enforcement:**
   - Open «طرح‌های تمرکز» → «طرح جدید» → select «مسدودسازی برنامه‌های انتخابی».
   - Verify currently running desktop apps (e.g. `discord.exe`, `chrome.exe`, `notepad.exe`) appear under «در حال اجرا» in the App Picker (without reading window titles).
   - Create an active strict app-block plan targeting a test app (e.g. `notepad.exe` or `discord.exe`).
   - Switch to the blocked app (or unminimize it from Taskbar): verify `EnforcementHook` immediately minimizes the app (`ShowWindow(SW_MINIMIZE)`), displays the Persian amber block cover, increments `blockedAttemptsCount`, and repeats immediately if the user tries to reopen it.
3. **Strict Full-Device Focus Overlay (`OneShotTimer` / Strict `PHONE_LOCK`):**
   - Start a 1-minute One-Shot Timer.
   - Verify the dashboard WebView2 closes automatically and the full-screen Win32 strict overlay covers all monitors with live Persian countdown + Tehran release clock.
   - Verify there is **no close button**, pressing `Esc` does nothing, pressing `Alt+F4` does nothing, and switching windows (`Alt+Tab`) snaps the overlay back to `HWND_TOPMOST`.
   - Verify right-click Tray «خروج کامل» refuses to exit while the strict timer is active.
   - Wait for the 1-minute countdown to finish: verify the overlay closes automatically at `00:00` and Tray «خروج کامل» unlocks immediately.
4. **Persistence Across Restart:**
   - Start a 2-minute strict timer, restart `hyper-focus.exe`: verify startup reconciliation re-engages the strict overlay immediately before opening WebView2.
5. **Native `WM_TIMECHANGE` & `WM_POWERBROADCAST`:**
   - Put Windows to sleep/hibernate and resume (or change Windows system clock > 5 minutes forward/backward): verify diagnostic log records `WM_POWERBROADCAST` / `WM_TIMECHANGE` immediately without waiting for the next scheduled boundary.
6. **CRC32 Corruption Recovery & Isolated Save Dialog:**
   - Run existing `v0.1.0` persistence, backup recovery, and 50-cycle benchmark checks to ensure `v0.2.0` introduces zero memory/GDI/USER regressions.
