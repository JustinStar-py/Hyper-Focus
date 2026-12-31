# Hyper Focus Desktop Architecture (`v0.2.0`)

## 1. Verified Hybrid B+ Architecture + Strict Win32 Enforcement

Validated on real Windows 11 Pro (`Build 26300`, WebView2 `159.x`) across `v0.0.1`–`v0.1.0` (`1.04 MB` tray-only Private WS, `3.50–3.86 MB` post-close WS, `0.00%` idle CPU, `7.50 MB` post-save Private Bytes, `0` GDI/USER leaks) and extended in `v0.2.0` with real strict desktop enforcement:

- **Single long-lived Rust host (`hyper-focus.exe`)** owning the system tray, pure-Rust policy coordinator, atomic CRC32 storage, `EnforcementEngine`, and an event-driven `Condvar` next-boundary scheduler (`0.00%` idle CPU).
- **On-demand WebView2 dashboard** created only when the user opens the UI and completely destroyed on close (and automatically destroyed when strict full-device focus engages so zero WebView2 memory sits behind the strict lock).
- **Persistent Strict Win32 Focus Overlay (`enforcement_overlay.rs`)** completely independent of WebView2:
  - In **strict full-device focus** (`PHONE_LOCK` with `strict = true` or `OneShotTimer`): renders full-screen across all monitors with DPI-aware Persian RTL live countdown and release time, **no close button**, ignores `Esc` and `Alt+F4` (`WM_CLOSE`), snaps back to `HWND_TOPMOST` on `WM_ACTIVATEAPP` deactivation and 1-second timer tick, and closes automatically when `release_epoch_ms` is reached.
  - In **app-specific restriction (`APP_LOCK`)**: minimizes the offending app window (`ShowWindow(SW_MINIMIZE)`) and displays an amber block cover («بازگشت به دسکتاپ»); any attempt to restore or refocus the restricted app immediately minimizes it again.
  - **OS Safety Boundary:** Always returns `LRESULT(1)` for `WM_QUERYENDSESSION` and cleanly releases on `WM_ENDSESSION` so Windows shutdown, restart, and sign-out are never hung. Never modifies Windows Registry, never disables Task Manager, and never terminates third-party processes.
- **Always-On Event-Driven Enforcement Hook (`enforcement_hook.rs`):** Out-of-context `SetWinEventHook` on `EVENT_SYSTEM_FOREGROUND` + `EVENT_SYSTEM_MINIMIZEEND` (0% idle CPU, zero DLL injection, zero window title reads, skips protected Windows shell executables like `explorer.exe`, `taskmgr.exe`, `dwm.exe`, `lockapp.exe`).
- **Native System Event Listener (`system_events.rs`):** Invisible top-level `WS_OVERLAPPED` window receiving `WM_TIMECHANGE` and `WM_POWERBROADCAST` (`PBT_APMRESUMEAUTOMATIC`, `PBT_APMRESUMESUSPEND`, `PBT_APMSUSPEND`) to trigger immediate `BoundaryScheduler` reconciliation on manual clock edits or sleep/hibernate wakeups.
- **Strict Tray Exit Lock:** During active strict sessions (`strict_focus_active || timer_active`), Tray «خروج کامل» is locked and refuses soft exit; dashboard opening is blocked during active strict full-device lock.
- **Out-of-process Save File dialog** (`--internal-save-dialog`) keeping Explorer/OneDrive shell DLLs out of the tray host.

## 2. Crate Boundaries

| Crate | Unsafe Allowed | External Crates | Responsibility |
|---|---|---|---|
| `hyperfocus-core` | `#![forbid(unsafe_code)]` | `serde`, `serde_json` | Pure weekly interval math, `Asia/Tehran` (`+03:30`) schedule engine, loosening/coverage oracle, 6-hour `DelayDeadline`, `OneShotTimer`, clock consistency, IEEE CRC32 envelope, enforcement models & protected-shell allowlist, diagnostics |
| `hyperfocus-storage` | `#![forbid(unsafe_code)]` | `hyperfocus-core`, `serde`, `serde_json` | Atomic `.tmp` + `sync_all` + rename writer, `policy_state.json` + verified `policy_state.backup.json`, `runtime_state.json`, bounded 50-entry `diag_ring.json` |
| `hyperfocus-win32` | Isolated & documented | `hyperfocus-core`, `windows 0.62.2` | `GetTickCount64`, `K32GetProcessMemoryInfo`, `GetGuiResources`, `SetWinEventHook` (diagnostic + always-on enforcement), `WM_TIMECHANGE`/`WM_POWERBROADCAST`, zero-registry App Catalog, persistent strict Win32 overlay, test overlay, isolated file dialog |
| `hyperfocus-desktop` (`src-tauri`) | None | `tauri 2.13.1` + workspace crates | Lifecycle, strict-locked tray menu/tooltip, `EnforcementEngine`, `BoundaryScheduler` (`Condvar`), Tauri IPC commands |

## 3. Time, Reboot & Platform Boundaries (Windows vs. Android)

- **Monotonic clock:** `GetTickCount64()` counts milliseconds since Windows boot *including* sleep/hibernation, matching Android's `SystemClock.elapsedRealtime()`.
- **Instant clock-change & resume detection:** `WM_TIMECHANGE` and `WM_POWERBROADCAST` immediately wake `BoundaryScheduler` so clock manipulation (> 5 min jump triggers `clockSuspect` and active-plan hold offset) and post-sleep timer reconciliation happen without waiting for the next scheduled boundary.
- **Schedule timezone:** `Asia/Tehran` (`UTC+03:30`, permanent no-DST since Sep 2022) matches Android's `PolicyClock.zone`.
- **UIPI / Elevated Window Boundary:** Because `hyper-focus.exe` runs cleanly as a standard unprivileged user process without admin elevation, Windows UIPI prevents `ShowWindow(SW_MINIMIZE)` on elevated (`Run as Administrator`) windows; those windows are reported as `inaccessible` safely without crashing or failing open.

## 4. Known Upstream Behavior

- **WebView2 `+1` Process handle per controller close:** Verified via `GDI Δ = 0`, `USER Δ = 0`, and [MicrosoftEdge/WebView2Feedback#5838](https://github.com/MicrosoftEdge/WebView2Feedback/issues/5838) (reproduced on Windows 11 Build `26300` in minimal Win32 C++). Negligible in normal daily usage (limit ~16.7M handles); tracked upstream.
