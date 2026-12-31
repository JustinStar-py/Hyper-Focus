use std::sync::Arc;

#[derive(Debug, Clone)]
pub struct ForegroundWindowEvent {
    pub hwnd_raw: isize,
    pub exe_lower: String,
    pub inaccessible: bool,
}

pub type EnforcementHookCallback = Arc<dyn Fn(ForegroundWindowEvent) + Send + Sync + 'static>;

#[cfg(windows)]
mod imp {
    use super::{EnforcementHookCallback, ForegroundWindowEvent};
    use hyperfocus_core::{is_protected_windows_executable, sanitize_executable_name};
    use std::sync::atomic::{AtomicU32, Ordering};
    use std::sync::{Arc, Mutex, OnceLock};
    use std::thread::{self, JoinHandle};
    use windows::core::{BOOL, PWSTR};
    use windows::Win32::Foundation::{CloseHandle, HANDLE, HWND, LPARAM, WPARAM};
    use windows::Win32::System::Threading::{
        GetCurrentThreadId, OpenProcess, QueryFullProcessImageNameW, PROCESS_NAME_WIN32,
        PROCESS_QUERY_LIMITED_INFORMATION,
    };
    use windows::Win32::UI::Accessibility::{SetWinEventHook, UnhookWinEvent, HWINEVENTHOOK};
    use windows::Win32::UI::WindowsAndMessaging::{
        DispatchMessageW, EnumChildWindows, EnumWindows, GetForegroundWindow, GetMessageW,
        GetWindowThreadProcessId, IsWindowVisible, PostThreadMessageW, ShowWindow,
        TranslateMessage, EVENT_SYSTEM_FOREGROUND, EVENT_SYSTEM_MINIMIZEEND, MSG, SW_MINIMIZE,
        WINEVENT_OUTOFCONTEXT, WINEVENT_SKIPOWNPROCESS, WM_QUIT,
    };

    static HOOK_CALLBACK: OnceLock<Mutex<Option<EnforcementHookCallback>>> = OnceLock::new();

    fn cb_store() -> &'static Mutex<Option<EnforcementHookCallback>> {
        HOOK_CALLBACK.get_or_init(|| Mutex::new(None))
    }

    struct OwnedHandle(HANDLE);
    impl Drop for OwnedHandle {
        fn drop(&mut self) {
            if !self.0.is_invalid() {
                // SAFETY: Owned exclusively by this guard.
                let _ = unsafe { CloseHandle(self.0) };
            }
        }
    }

    fn query_exe_lower(pid: u32) -> Result<String, ()> {
        // SAFETY: Read-only limited query access.
        let h = unsafe { OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid) }
            .map_err(|_| ())?;
        let _guard = OwnedHandle(h);
        let mut buf = vec![0u16; 512];
        let mut len = buf.len() as u32;
        // SAFETY: `buf` is valid writable UTF-16 buffer of length `len`.
        unsafe {
            QueryFullProcessImageNameW(h, PROCESS_NAME_WIN32, PWSTR(buf.as_mut_ptr()), &mut len)
        }
        .map_err(|_| ())?;
        let raw = String::from_utf16_lossy(&buf[..len as usize]);
        Ok(sanitize_executable_name(&raw).to_ascii_lowercase())
    }

    struct ChildSearch {
        host_pid: u32,
        child_pid: u32,
    }

    unsafe extern "system" fn enum_child_proc(hwnd: HWND, lparam: LPARAM) -> BOOL {
        let st = &mut *(lparam.0 as *mut ChildSearch);
        let mut pid = 0u32;
        GetWindowThreadProcessId(hwnd, Some(&mut pid));
        if pid != 0 && pid != st.host_pid {
            st.child_pid = pid;
            return BOOL(0);
        }
        BOOL(1)
    }

    fn inspect_hwnd(hwnd: HWND) -> Option<ForegroundWindowEvent> {
        if hwnd.0.is_null() {
            return None;
        }
        let mut pid = 0u32;
        // SAFETY: Reads owning PID of foreground window.
        unsafe {
            GetWindowThreadProcessId(hwnd, Some(&mut pid));
        }
        if pid == 0 {
            return None;
        }
        let hwnd_raw = hwnd.0 as isize;
        match query_exe_lower(pid) {
            Ok(exe) if exe == "applicationframehost.exe" => {
                let mut search = ChildSearch {
                    host_pid: pid,
                    child_pid: 0,
                };
                // SAFETY: Synchronous EnumChildWindows over `hwnd`.
                let _ = unsafe {
                    EnumChildWindows(
                        Some(hwnd),
                        Some(enum_child_proc),
                        LPARAM(&mut search as *mut ChildSearch as isize),
                    )
                };
                if search.child_pid != 0 {
                    if let Ok(child_exe) = query_exe_lower(search.child_pid) {
                        return Some(ForegroundWindowEvent {
                            hwnd_raw,
                            exe_lower: child_exe,
                            inaccessible: false,
                        });
                    }
                }
                Some(ForegroundWindowEvent {
                    hwnd_raw,
                    exe_lower: exe,
                    inaccessible: false,
                })
            }
            Ok(exe) => Some(ForegroundWindowEvent {
                hwnd_raw,
                exe_lower: exe,
                inaccessible: false,
            }),
            Err(()) => Some(ForegroundWindowEvent {
                hwnd_raw,
                exe_lower: String::new(),
                inaccessible: true,
            }),
        }
    }

    pub fn current_foreground_window() -> Option<ForegroundWindowEvent> {
        // SAFETY: Safe Win32 foreground query.
        let hwnd = unsafe { GetForegroundWindow() };
        inspect_hwnd(hwnd)
    }

    pub fn minimize_window_by_raw(hwnd_raw: isize) {
        if hwnd_raw == 0 {
            return;
        }
        let hwnd = HWND(hwnd_raw as *mut _);
        // SAFETY: `ShowWindow(SW_MINIMIZE)` cleanly minimizes non-elevated windows and is a safe
        // no-op if the HWND is invalid or higher-privilege (UIPI).
        unsafe {
            let _ = ShowWindow(hwnd, SW_MINIMIZE);
        }
    }

    struct SweepCtx<'a> {
        targets: &'a [String],
        minimized: u32,
    }

    fn matches_target(exe_lower: &str, targets: &[String]) -> bool {
        targets.iter().any(|pkg| {
            let p = pkg.to_ascii_lowercase();
            p == exe_lower
                || format!("{p}.exe") == exe_lower
                || exe_lower.strip_suffix(".exe") == Some(p.as_str())
        })
    }

    unsafe extern "system" fn sweep_visible_proc(hwnd: HWND, lparam: LPARAM) -> BOOL {
        if !IsWindowVisible(hwnd).as_bool() {
            return BOOL(1);
        }
        let ctx = &mut *(lparam.0 as *mut SweepCtx<'_>);
        if let Some(ev) = inspect_hwnd(hwnd) {
            if !ev.inaccessible
                && !ev.exe_lower.is_empty()
                && !is_protected_windows_executable(&ev.exe_lower)
                && matches_target(&ev.exe_lower, ctx.targets)
            {
                let _ = ShowWindow(hwnd, SW_MINIMIZE);
                ctx.minimized = ctx.minimized.saturating_add(1);
            }
        }
        BOOL(1)
    }

    /// Immediately minimizes every visible top-level window matching any restricted executable.
    pub fn minimize_all_visible_windows_for_exes(targets_lower: &[String]) -> u32 {
        if targets_lower.is_empty() {
            return 0;
        }
        let mut ctx = SweepCtx {
            targets: targets_lower,
            minimized: 0,
        };
        // SAFETY: Synchronous EnumWindows sweep over top-level visible windows.
        let _ = unsafe {
            EnumWindows(
                Some(sweep_visible_proc),
                LPARAM(&mut ctx as *mut SweepCtx<'_> as isize),
            )
        };
        ctx.minimized
    }

    unsafe extern "system" fn enforce_win_event_proc(
        _hook: HWINEVENTHOOK,
        event: u32,
        hwnd: HWND,
        _id_object: i32,
        _id_child: i32,
        _event_thread: u32,
        _event_time: u32,
    ) {
        if event != EVENT_SYSTEM_FOREGROUND && event != EVENT_SYSTEM_MINIMIZEEND {
            return;
        }
        let cb = cb_store().lock().ok().and_then(|g| g.clone());
        if let Some(callback) = cb {
            if let Some(ev) = inspect_hwnd(hwnd) {
                callback(ev);
            }
        }
    }

    /// Dedicated always-on event-driven foreground/unminimize hook for live policy enforcement.
    /// Completely independent of the user-toggled diagnostic foreground monitor.
    pub struct EnforcementHook {
        thread_id: Arc<AtomicU32>,
        handle: Mutex<Option<JoinHandle<()>>>,
    }

    impl EnforcementHook {
        pub fn new() -> Self {
            Self {
                thread_id: Arc::new(AtomicU32::new(0)),
                handle: Mutex::new(None),
            }
        }

        pub fn is_running(&self) -> bool {
            self.handle.lock().map(|g| g.is_some()).unwrap_or(false)
        }

        pub fn start(&self, callback: EnforcementHookCallback) -> Result<(), String> {
            let mut slot = self
                .handle
                .lock()
                .map_err(|_| "قفل هوک اجرا در دسترس نیست.".to_string())?;
            if slot.is_some() {
                return Ok(());
            }

            if let Ok(mut cb) = cb_store().lock() {
                *cb = Some(callback);
            }

            let tid_ref = Arc::clone(&self.thread_id);
            tid_ref.store(0, Ordering::SeqCst);
            let (tx, rx) = std::sync::mpsc::channel::<Result<(), String>>();

            let join = thread::Builder::new()
                .name("hf-enforce-hook".to_string())
                .spawn(move || {
                    // SAFETY: Current Win32 thread ID.
                    let tid = unsafe { GetCurrentThreadId() };
                    tid_ref.store(tid, Ordering::SeqCst);

                    // SAFETY: Out-of-context WinEvent hooks on this thread's message loop.
                    let hook_fg = unsafe {
                        SetWinEventHook(
                            EVENT_SYSTEM_FOREGROUND,
                            EVENT_SYSTEM_FOREGROUND,
                            None,
                            Some(enforce_win_event_proc),
                            0,
                            0,
                            WINEVENT_OUTOFCONTEXT | WINEVENT_SKIPOWNPROCESS,
                        )
                    };
                    let hook_restore = unsafe {
                        SetWinEventHook(
                            EVENT_SYSTEM_MINIMIZEEND,
                            EVENT_SYSTEM_MINIMIZEEND,
                            None,
                            Some(enforce_win_event_proc),
                            0,
                            0,
                            WINEVENT_OUTOFCONTEXT | WINEVENT_SKIPOWNPROCESS,
                        )
                    };

                    if hook_fg.is_invalid() {
                        if !hook_restore.is_invalid() {
                            let _ = unsafe { UnhookWinEvent(hook_restore) };
                        }
                        let _ = tx.send(Err("ثبت هوک پیش‌زمینه ناموفق بود.".to_string()));
                        return;
                    }

                    let _ = tx.send(Ok(()));

                    let mut msg = MSG::default();
                    // SAFETY: Parked message loop (0% CPU until OS delivers a window event).
                    while unsafe { GetMessageW(&mut msg, None, 0, 0) }.as_bool() {
                        unsafe {
                            let _ = TranslateMessage(&msg);
                            DispatchMessageW(&msg);
                        }
                    }

                    // SAFETY: Unhook both hooks owned by this thread.
                    unsafe {
                        let _ = UnhookWinEvent(hook_fg);
                        if !hook_restore.is_invalid() {
                            let _ = UnhookWinEvent(hook_restore);
                        }
                    }
                    tid_ref.store(0, Ordering::SeqCst);
                })
                .map_err(|e| format!("ایجاد نخ هوک اجرا ناموفق بود: {e}"))?;

            match rx.recv() {
                Ok(Ok(())) => {
                    *slot = Some(join);
                    Ok(())
                }
                Ok(Err(e)) => {
                    let _ = join.join();
                    Err(e)
                }
                Err(_) => {
                    let _ = join.join();
                    Err("نخ هوک اجرا پیش از آماده‌سازی متوقف شد.".to_string())
                }
            }
        }

        pub fn stop(&self) {
            let tid = self.thread_id.load(Ordering::SeqCst);
            if tid != 0 {
                // SAFETY: Exits GetMessageW cleanly.
                let _ = unsafe { PostThreadMessageW(tid, WM_QUIT, WPARAM(0), LPARAM(0)) };
            }
            if let Ok(mut slot) = self.handle.lock() {
                if let Some(j) = slot.take() {
                    let _ = j.join();
                }
            }
            if let Ok(mut cb) = cb_store().lock() {
                *cb = None;
            }
        }
    }

    impl Default for EnforcementHook {
        fn default() -> Self {
            Self::new()
        }
    }

    impl Drop for EnforcementHook {
        fn drop(&mut self) {
            self.stop();
        }
    }
}

#[cfg(not(windows))]
mod imp {
    use super::{EnforcementHookCallback, ForegroundWindowEvent};
    use std::sync::atomic::{AtomicBool, Ordering};

    pub fn current_foreground_window() -> Option<ForegroundWindowEvent> {
        None
    }

    pub fn minimize_window_by_raw(_hwnd_raw: isize) {}

    pub fn minimize_all_visible_windows_for_exes(_targets_lower: &[String]) -> u32 {
        0
    }

    pub struct EnforcementHook {
        running: AtomicBool,
    }

    impl EnforcementHook {
        pub fn new() -> Self {
            Self {
                running: AtomicBool::new(false),
            }
        }

        pub fn is_running(&self) -> bool {
            self.running.load(Ordering::SeqCst)
        }

        pub fn start(&self, _callback: EnforcementHookCallback) -> Result<(), String> {
            self.running.store(true, Ordering::SeqCst);
            Ok(())
        }

        pub fn stop(&self) {
            self.running.store(false, Ordering::SeqCst);
        }
    }

    impl Default for EnforcementHook {
        fn default() -> Self {
            Self::new()
        }
    }
}

pub use imp::{
    current_foreground_window, minimize_all_visible_windows_for_exes, minimize_window_by_raw,
    EnforcementHook,
};
