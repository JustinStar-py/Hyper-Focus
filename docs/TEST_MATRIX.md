# Device validation for 0.3.7-beta

Run on POCO C75 with HyperOS 3 and stock Android, including Android 16. These checks require physical devices.

| Scenario | Expected behavior |
| --- | --- |
| Upgrade with active timer, selected system apps, disabled strict setting | Remaining time survives. Daily night plan retains setting. Selections migrate once into a disabled plan and seed the CRC32-verified `AtomicFile`. |
| Upgrade during a temporary pause or with master off | No immediate scheduled lock. Opening the app explains migration. |
| Saturday 23:00–05:00 strict plan with 30 minute guard | At 22:30 plan enters GUARD; loosening files a 6-hour delayed request instead of applying immediately. At 23:00 focus begins. Sunday 05:00 releases. |
| Delete a redundant strict plan fully covered by a wider strict plan | Union coverage recognizes no loss of protection and applies immediately without 6-hour delay. |
| Two overlapping plans share one app | Overlay shows the end of the combined interval. Other apps remain usable under strict app-only focus. |
| Floating window / PiP / split-screen with a blocked app or Settings (HyperOS) | Multi-window inspection detects the blocked/sensitive package even when Launcher or an exempt app is focused, showing overlay or executing `HOME -> LOCK`. |
| Emergency SMS from Focus Screen during active timer | Opens default SMS app via `ACTION_SENDTO` without triggering `permissioncontroller` or `GO_HOME -> LOCK`. |
| Tap Xiaomi Autostart or permission buttons during sensitive protection | UI explains sensitive lock instead of launching `com.miui.securitycenter` / Settings and locking the phone. |
| Start timer with master off, change wall clock, reboot | No replacement or in-app cancellation. Verify elapsed time, API 33+ network-time drift detection, and crash-free Home screen rendering even with OFF plans when `clockSuspect=true`. |
| Change timezone or send system time change via system settings | Timezone alone causes no alert. `TIME_SET` recalculates alarms without ending active intervals early. |
| Unlock, use Home, Recents, Back gesture, and open Settings/Play Store | Prompt relock on nonessential apps in strict phone focus. Opening Settings/Play Store executes cover-first `HOME -> launcher -> LOCK` (event-driven) without relock loop on next unlock. |
| Receive call and end it (plus optional repeated-call allowlist) | No screen lock while ringing or connected. On API 31+, protection resumes immediately via `OnModeChangedListener`. With repeated-call option enabled, a second call from the same number within 3 min rings through. |
| Delete or disable the message rule, then reconcile during mute window | Rule recreated. Messages arrive quietly during lock hours, timer, or active plans with per-plan mute enabled. Calls and alarms remain allowed. |
| Disconnect accessibility via Settings or volume-key shortcut during focus | Immediate alert via `ContentObserver` / `onDestroy()`, plus heartbeat fallback (15 min active / 30 min standby). |
| Deny exact alarms or notification permission | Readiness indicates missing access. Verify `setExactAndAllowWhileIdle` (no status-bar alarm icon pollution) and fallback alarm / visible boundary. |
| Light, dark, large fonts, TalkBack, reduced motion, Persian search, and 200+ plans | Check readability, touch targets, smooth AppPicker scrolling (async cached icons), Persian/Arabic normalization (`ي`/`ك`/ZWNJ), paginated Home screen, and diagnostic report copy. |
