# Hyper Focus Desktop Architecture (`v1.0.0`)

## 1. Verified Hybrid B+ Production Architecture

Validated on real Windows 11 Pro (`Build 26300`, WebView2 `159.x`) across `v0.0.1`–`v0.2.0` (`1.05 MB` tray-only Private WS, `3.16–3.68 MB` post-close WS, `0.00%` idle CPU, `6.68 MB` post-save Private Bytes, `0` GDI leaks, `0` USER leaks across cycles) and completed in `v1.0.0`:

- **Single long-lived Rust host (`hyper-focus.exe`)** owning the system tray (with 1-click 15/45/60m quick strict timers), pure-Rust policy coordinator, atomic CRC32 storage, `EnforcementEngine`, read-only localhost `BrowserBridgeServer` (`127.0.0.1:47921`), and event-driven `Condvar` next-boundary scheduler (`0.00%` idle CPU).
- **On-demand WebView2 dashboard** created only when opened and completely destroyed on close (and automatically destroyed when strict full-device focus engages).
- **Persistent Strict Win32 Focus Overlay (`enforcement_overlay.rs`)** completely independent of WebView2:
  - Strict full-device focus (`PHONE_LOCK` strict / `OneShotTimer`): multi-monitor DPI-aware Persian RTL full-screen cover with live countdown + Tehran release clock, **no close button**, ignores `Esc` and `Alt+F4` (`WM_CLOSE`), enforces `HWND_TOPMOST` + exact monitor bounds on `WM_ACTIVATEAPP` deactivation and 500ms ticks, and auto-releases at `release_epoch_ms`.
  - App-specific restriction (`APP_LOCK`): sweeps & minimizes all open windows of restricted executables on activation and immediately minimizes every refocus/unminimize attempt via `SetWinEventHook`.
  - OS Safety Boundary: always returns `LRESULT(1)` on `WM_QUERYENDSESSION`, cleanly releases on `WM_ENDSESSION`, never modifies Windows Registry, never disables Task Manager, and never forcibly terminates third-party processes.
- **Per-User Login Auto-Start (`autostart.rs`):** Creates/removes `%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup\HyperFocus.lnk` via `IShellLinkW` + `IPersistFile` launching `--background` (zero Registry writes, zero Admin privileges, disabling locked during strict sessions/guards/timers).
- **Read-Only Local Browser Extension Bridge (`bridge.rs` + `desktop/browser-extension/`):**
  - Pure-stdlib `TcpListener` strictly bound to `127.0.0.1:47921`, exposing read-only `GET /v1/status` (`blockedDomains`, `strictFocusActive`, `releaseEpochMs`). Zero external network calls, zero mutation endpoints, `0%` CPU when idle.
  - Companion Chrome/Edge/Brave Manifest V3 extension syncs via `chrome.alarms` and applies `declarativeNetRequest.updateDynamicRules` redirecting blocked domains to an offline Persian RTL countdown page.
- **Offline Android ↔ Windows Policy Bundle Sync:** Exports & imports CRC32-verified `PolicyEnvelope` JSON via isolated out-of-process `--internal-save-dialog` and `--internal-open-dialog` helpers; import is blocked during active locks/guards/timers/clock-suspect and routes every plan through `PolicyCoordinator::save_plan` so strict 6-hour rules can never be bypassed.
- **Local Focus Analytics (`analytics.rs` + `focus_stats.json`):** Stores strictly aggregate counters (daily focus minutes, completed sessions, consecutive-day streak, blocked attempt count) capped to 90 Tehran calendar days — zero app usage history, zero window titles, zero URLs.

## 2. Crate Boundaries

| Crate | Unsafe Allowed | External Crates | Responsibility |
|---|---|---|---|
| `hyperfocus-core` | `#![forbid(unsafe_code)]` | `serde`, `serde_json` | Pure weekly interval math, `Asia/Tehran` (`+03:30`) schedule engine, loosening/coverage oracle (including per-domain strict coverage), 6-hour `DelayDeadline`, `OneShotTimer`, clock consistency, IEEE CRC32 envelope, 90-day `FocusAnalytics`, enforcement contracts, diagnostics |
| `hyperfocus-storage` | `#![forbid(unsafe_code)]` | `hyperfocus-core`, `serde`, `serde_json` | Atomic `.tmp` + `sync_all` + rename writer, `policy_state.json` + verified `policy_state.backup.json`, `runtime_state.json`, `focus_stats.json`, bounded 50-entry `diag_ring.json` |
| `hyperfocus-win32` | Isolated & documented | `hyperfocus-core`, `windows 0.62.2` | `GetTickCount64`, process/GDI/USER metrics, `SetWinEventHook` + window sweep, `WM_TIMECHANGE`/`WM_POWERBROADCAST`, zero-registry App Catalog, Startup `.lnk` Auto-Start, persistent strict Win32 overlay, isolated Save/Open file dialogs |
| `hyperfocus-desktop` (`src-tauri`) | None | `tauri 2.13.1` + workspace crates | Lifecycle, strict-locked Tray + quick timers, `EnforcementEngine`, `BrowserBridgeServer` (`std::net`), `BoundaryScheduler` (`Condvar`), Tauri IPC commands |

## 3. Known Platform & Upstream Notes

- **UIPI / Elevated Windows:** Running unprivileged (zero Admin elevation) means Windows UIPI prevents `ShowWindow(SW_MINIMIZE)` on Administrator-elevated windows; those are safely skipped as `inaccessible`.
- **WebView2 `+1` Process Handle on Close:** Confirmed upstream Microsoft WebView2 Runtime behavior ([MicrosoftEdge/WebView2Feedback#5838](https://github.com/MicrosoftEdge/WebView2Feedback/issues/5838)); `GDI Δ = 0` and `USER Δ = 0` verified on Windows 11 Build `26300`.
