# Hyper Focus Desktop Architecture (`v0.1.0`)

## 1. Verified Hybrid B+ Architecture

Validated on real Windows 11 Pro (`Build 26300`, WebView2 `159.x`) in `v0.0.1`/`v0.0.2`:

- **Single long-lived Rust host (`hyper-focus.exe`)** owning the system tray, pure-Rust policy coordinator, atomic CRC32 storage, and an event-driven `Condvar` next-boundary scheduler (`0.00%` idle CPU, ~`1–4 MB` Private Working Set).
- **On-demand WebView2 dashboard** created only when the user opens the UI and completely destroyed on close (releasing 100% of `msedgewebview2.exe` subprocesses in ~`326 ms` median).
- **Native Win32 Focus Overlay** (`CreateWindowExW` + `WS_EX_LAYOUTRTL` + `GetDpiForWindow` + `WM_CLOSE`/`Alt+F4` + `Esc`) completely independent of WebView2 (~`60 ms` first paint).
- **Out-of-process Save File dialog** (`--internal-save-dialog`) preventing Windows Explorer/OneDrive shell DLLs from loading into the tray host (measured `7.86 MB` vs `31.68 MB` in-process).

## 2. Crate Boundaries

| Crate | Unsafe Allowed | External Crates | Responsibility |
|---|---|---|---|
| `hyperfocus-core` | `#![forbid(unsafe_code)]` | `serde`, `serde_json` | Pure weekly interval math, `Asia/Tehran` (`+03:30`) schedule engine, loosening/coverage oracle, 6-hour `DelayDeadline`, `OneShotTimer`, clock consistency, IEEE CRC32 envelope, diagnostics |
| `hyperfocus-storage` | `#![forbid(unsafe_code)]` | `hyperfocus-core`, `serde`, `serde_json` | Atomic `.tmp` + `sync_all` + rename writer, `policy_state.json` + verified `policy_state.backup.json`, `runtime_state.json`, bounded 50-entry `diag_ring.json` |
| `hyperfocus-win32` | Isolated & documented | `hyperfocus-core`, `windows 0.62.2` | `GetTickCount64`, `K32GetProcessMemoryInfo`, `GetGuiResources`, `SetWinEventHook`, Native Win32 overlay, isolated file dialog |
| `hyperfocus-desktop` (`src-tauri`) | None | `tauri 2.13.1` + workspace crates | Lifecycle, tray menu/tooltip, `BoundaryScheduler` (`Condvar`), Tauri IPC commands |

## 3. Time & Reboot Semantics (Windows vs. Android)

- **Monotonic clock:** `GetTickCount64()` counts milliseconds since Windows boot *including* sleep/hibernation, matching Android's `SystemClock.elapsedRealtime()`.
- **Schedule timezone:** `Asia/Tehran` (`UTC+03:30`, permanent no-DST since Sep 2022) matches Android's `PolicyClock.zone`.
- **Reboot detection caveat:** Unlike Android's `Settings.Global.BOOT_COUNT`, unprivileged Win32 does not expose a wall-independent integer boot counter. `hyperfocus-win32` passes `boot_id = -1`, relying on `GetTickCount64()` monotonicity (`elapsed < last_elapsed` guarantees reboot; same-boot forward/backward wall jumps > 5 min trigger `clockSuspect` and active-plan hold offset, recovering after 60 minutes of steady operation).

## 4. Known Upstream Behavior

- **WebView2 `+1` Process handle per controller close:** Verified via `GDI Δ = 0`, `USER Δ = 0`, and [MicrosoftEdge/WebView2Feedback#5838](https://github.com/MicrosoftEdge/WebView2Feedback/issues/5838) (reproduced on Windows 11 Build `26300` in minimal Win32 C++). Negligible in normal daily usage (limit ~16.7M handles); tracked upstream.
