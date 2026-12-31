use hyperfocus_core::ForegroundAppInfo;
use std::sync::Arc;

pub type ForegroundCallback = Arc<dyn Fn(ForegroundAppInfo) + Send + Sync + 'static>;

#[cfg(windows)]
mod imp {
    use super::ForegroundCallback;
    use hyperfocus_core::{sanitize_executable_name, ForegroundAppInfo, ForegroundAppKind};
    use std::sync::atomic::{AtomicU32, Ordering};
    use std::sync::{Arc, Mutex, OnceLock};
    use std::thread::{self, JoinHandle};
    use std::time::Instant;
    use windows::core::{BOOL, PWSTR};
    use windows::Win32::Foundation::{CloseHandle, ERROR_SUCCESS, HANDLE, HWND, LPARAM, WPARAM};
    use windows::Win32::Storage::Packaging::Appx::GetApplicationUserModelId;
    use windows::Win32::System::Threading::{
        GetCurrentThreadId, OpenProcess, QueryFullProcessImageNameW, PROCESS_NAME_WIN32,
        PROCESS_QUERY_LIMITED_INFORMATION,
    };
    use windows::Win32::UI::Accessibility::{SetWinEventHook, UnhookWinEvent, HWINEVENTHOOK};
    use windows::Win32::UI::WindowsAndMessaging::{
        DispatchMessageW, EnumChildWindows, GetForegroundWindow, GetMessageW,
        GetWindowThreadProcessId, PostThreadMessageW, TranslateMessage, EVENT_SYSTEM_FOREGROUND,
        MSG, WINEVENT_OUTOFCONTEXT, WINEVENT_SKIPOWNPROCESS, WM_QUIT,
    };

    struct CallbackSlot {
        callback: ForegroundCallback,
        started_at: Instant,
    }

    static ACTIVE_CALLBACK: OnceLock<Mutex<Option<CallbackSlot>>> = OnceLock::new();

    fn callback_store() -> &'static Mutex<Option<CallbackSlot>> {
        ACTIVE_CALLBACK.get_or_init(|| Mutex::new(None))
    }

    struct OwnedHandle(HANDLE);

    impl Drop for OwnedHandle {
        fn drop(&mut self) {
            if !self.0.is_invalid() {
                // SAFETY: `self.0` is exclusively owned by this guard.
                let _ = unsafe { CloseHandle(self.0) };
            }
        }
    }

    fn query_exe_name(pid: u32) -> Result<String, ()> {
        // SAFETY: Minimal query-only access right; does not modify target process.
        let handle = unsafe { OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid) }
            .map_err(|_| ())?;
        let _guard = OwnedHandle(handle);

        let mut buf = vec![0u16; 512];
        let mut len = buf.len() as u32;
        // SAFETY: `buf` is a writable UTF-16 buffer of length `len`.
        unsafe {
            QueryFullProcessImageNameW(
                handle,
                PROCESS_NAME_WIN32,
                PWSTR(buf.as_mut_ptr()),
                &mut len,
            )
        }
        .map_err(|_| ())?;

        let raw = String::from_utf16_lossy(&buf[..len as usize]);
        Ok(sanitize_executable_name(&raw))
    }

    fn query_aumid(pid: u32) -> Option<String> {
        // SAFETY: Minimal query-only access right for packaged MSIX/UWP identification.
        let handle = unsafe { OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid) }.ok()?;
        let _guard = OwnedHandle(handle);

        let mut len: u32 = 256;
        let mut buf = vec![0u16; len as usize];
        // SAFETY: Buffer length matches `len` as required by GetApplicationUserModelId.
        let err =
            unsafe { GetApplicationUserModelId(handle, &mut len, Some(PWSTR(buf.as_mut_ptr()))) };
        if err == ERROR_SUCCESS && len > 1 {
            let text = String::from_utf16_lossy(&buf[..(len - 1) as usize]);
            let clean = text.trim();
            if !clean.is_empty() {
                return Some(clean.chars().take(128).collect());
            }
        }
        None
    }

    struct ChildPidSearch {
        host_pid: u32,
        child_pid: u32,
    }

    unsafe extern "system" fn enum_child_proc(hwnd: HWND, lparam: LPARAM) -> BOOL {
        let state = &mut *(lparam.0 as *mut ChildPidSearch);
        let mut pid = 0u32;
        GetWindowThreadProcessId(hwnd, Some(&mut pid));
        if pid != 0 && pid != state.host_pid {
            state.child_pid = pid;
            return BOOL(0); // stop enumeration
        }
        BOOL(1)
    }

    /// Resolves minimal application identity from a foreground HWND without reading
    /// window titles, screen text, keyboard input, or storing usage history.
    pub fn inspect_foreground_window(hwnd: HWND, uptime_ms: u64) -> ForegroundAppInfo {
        if hwnd.0.is_null() {
            return ForegroundAppInfo {
                executable_name: "دسکتاپ یا بدون پنجره فعال".to_string(),
                app_kind: ForegroundAppKind::Unknown,
                observed_at_uptime_ms: uptime_ms,
                note: None,
            };
        }

        let mut pid = 0u32;
        // SAFETY: `hwnd` is a window handle received from Win32 foreground notifications.
        unsafe {
            GetWindowThreadProcessId(hwnd, Some(&mut pid));
        }
        if pid == 0 {
            return ForegroundAppInfo {
                executable_name: "نامشخص".to_string(),
                app_kind: ForegroundAppKind::Unknown,
                observed_at_uptime_ms: uptime_ms,
                note: None,
            };
        }

        match query_exe_name(pid) {
            Ok(exe) if exe.eq_ignore_ascii_case("ApplicationFrameHost.exe") => {
                // Packaged UWP/MSIX window hosted by ApplicationFrameHost.exe.
                let mut search = ChildPidSearch {
                    host_pid: pid,
                    child_pid: 0,
                };
                // SAFETY: `search` lives for the entire synchronous EnumChildWindows call.
                let _ = unsafe {
                    EnumChildWindows(
                        Some(hwnd),
                        Some(enum_child_proc),
                        LPARAM(&mut search as *mut ChildPidSearch as isize),
                    )
                };
                if search.child_pid != 0 {
                    if let Some(aumid) = query_aumid(search.child_pid) {
                        return ForegroundAppInfo {
                            executable_name: aumid,
                            app_kind: ForegroundAppKind::PackagedMsix,
                            observed_at_uptime_ms: uptime_ms,
                            note: Some("msix_aumid".to_string()),
                        };
                    }
                    if let Ok(child_exe) = query_exe_name(search.child_pid) {
                        return ForegroundAppInfo {
                            executable_name: child_exe,
                            app_kind: ForegroundAppKind::PackagedMsix,
                            observed_at_uptime_ms: uptime_ms,
                            note: None,
                        };
                    }
                }
                ForegroundAppInfo {
                    executable_name: exe,
                    app_kind: ForegroundAppKind::PackagedMsix,
                    observed_at_uptime_ms: uptime_ms,
                    note: Some("packaged_host_only".to_string()),
                }
            }
            Ok(exe) => {
                let kind = if query_aumid(pid).is_some() {
                    ForegroundAppKind::PackagedMsix
                } else {
                    ForegroundAppKind::Win32
                };
                ForegroundAppInfo {
                    executable_name: exe,
                    app_kind: kind,
                    observed_at_uptime_ms: uptime_ms,
                    note: None,
                }
            }
            Err(()) => ForegroundAppInfo {
                executable_name: "غیرقابل دسترسی (سطح دسترسی بالاتر)".to_string(),
                app_kind: ForegroundAppKind::Inaccessible,
                observed_at_uptime_ms: uptime_ms,
                note: Some("uipi_or_access_denied".to_string()),
            },
        }
    }

    unsafe extern "system" fn win_event_proc(
        _hook: HWINEVENTHOOK,
        event: u32,
        hwnd: HWND,
        _id_object: i32,
        _id_child: i32,
        _event_thread: u32,
        _event_time: u32,
    ) {
        if event != EVENT_SYSTEM_FOREGROUND {
            return;
        }
        let guard = match callback_store().lock() {
            Ok(g) => g,
            Err(_) => return,
        };
        if let Some(slot) = guard.as_ref() {
            let uptime_ms = slot.started_at.elapsed().as_millis() as u64;
            let info = inspect_foreground_window(hwnd, uptime_ms);
            (slot.callback)(info);
        }
    }

    pub struct ForegroundMonitor {
        thread_id: Arc<AtomicU32>,
        handle: Mutex<Option<JoinHandle<()>>>,
    }

    impl ForegroundMonitor {
        pub fn new() -> Self {
            Self {
                thread_id: Arc::new(AtomicU32::new(0)),
                handle: Mutex::new(None),
            }
        }

        pub fn is_running(&self) -> bool {
            self.handle.lock().map(|g| g.is_some()).unwrap_or(false)
        }

        pub fn start(
            &self,
            started_at: Instant,
            callback: ForegroundCallback,
        ) -> Result<(), String> {
            let mut slot = self
                .handle
                .lock()
                .map_err(|_| "قفل مانیتور پیش‌زمینه در دسترس نیست.".to_string())?;
            if slot.is_some() {
                return Ok(());
            }

            if let Ok(mut cb) = callback_store().lock() {
                *cb = Some(CallbackSlot {
                    callback: callback.clone(),
                    started_at,
                });
            }

            let tid_ref = Arc::clone(&self.thread_id);
            tid_ref.store(0, Ordering::SeqCst);

            let (ready_tx, ready_rx) = std::sync::mpsc::channel::<Result<(), String>>();

            let join = thread::Builder::new()
                .name("hf-win32-fg".to_string())
                .spawn(move || {
                    // SAFETY: GetCurrentThreadId returns the Win32 thread ID for this OS thread.
                    let tid = unsafe { GetCurrentThreadId() };
                    tid_ref.store(tid, Ordering::SeqCst);

                    // SAFETY: Registering an out-of-context WinEvent hook requires a message loop
                    // on this thread and does not inject any DLL into external processes.
                    let hook = unsafe {
                        SetWinEventHook(
                            EVENT_SYSTEM_FOREGROUND,
                            EVENT_SYSTEM_FOREGROUND,
                            None,
                            Some(win_event_proc),
                            0,
                            0,
                            WINEVENT_OUTOFCONTEXT | WINEVENT_SKIPOWNPROCESS,
                        )
                    };

                    if hook.is_invalid() {
                        let _ = ready_tx.send(Err("ثبت SetWinEventHook ناموفق بود.".to_string()));
                        return;
                    }

                    // Emit initial foreground app once immediately upon enabling monitoring.
                    // SAFETY: GetForegroundWindow is safe to call from a thread with a message queue.
                    let current = unsafe { GetForegroundWindow() };
                    let info =
                        inspect_foreground_window(current, started_at.elapsed().as_millis() as u64);
                    callback(info);

                    let _ = ready_tx.send(Ok(()));

                    // Event-driven Win32 message loop (zero continuous polling).
                    let mut msg = MSG::default();
                    // SAFETY: Standard Win32 message loop until WM_QUIT is posted by `stop()`.
                    while unsafe { GetMessageW(&mut msg, None, 0, 0) }.as_bool() {
                        unsafe {
                            let _ = TranslateMessage(&msg);
                            DispatchMessageW(&msg);
                        }
                    }

                    // SAFETY: `hook` is valid and owned by this thread; unhook before thread exit.
                    let _ = unsafe { UnhookWinEvent(hook) };
                    tid_ref.store(0, Ordering::SeqCst);
                })
                .map_err(|e| format!("ایجاد نخ مانیتورینگ ناموفق بود: {e}"))?;

            match ready_rx.recv() {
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
                    Err("نخ مانیتورینگ پیش از آماده‌سازی متوقف شد.".to_string())
                }
            }
        }

        pub fn stop(&self) {
            let tid = self.thread_id.load(Ordering::SeqCst);
            if tid != 0 {
                // SAFETY: Posting WM_QUIT cleanly exits GetMessageW on the monitor thread.
                let _ = unsafe { PostThreadMessageW(tid, WM_QUIT, WPARAM(0), LPARAM(0)) };
            }
            if let Ok(mut slot) = self.handle.lock() {
                if let Some(join) = slot.take() {
                    let _ = join.join();
                }
            }
            if let Ok(mut cb) = callback_store().lock() {
                *cb = None;
            }
        }
    }

    impl Drop for ForegroundMonitor {
        fn drop(&mut self) {
            self.stop();
        }
    }
}

#[cfg(not(windows))]
mod imp {
    use super::ForegroundCallback;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::time::Instant;

    pub struct ForegroundMonitor {
        running: AtomicBool,
    }

    impl ForegroundMonitor {
        pub fn new() -> Self {
            Self {
                running: AtomicBool::new(false),
            }
        }

        pub fn is_running(&self) -> bool {
            self.running.load(Ordering::SeqCst)
        }

        pub fn start(
            &self,
            _started_at: Instant,
            _callback: ForegroundCallback,
        ) -> Result<(), String> {
            self.running.store(true, Ordering::SeqCst);
            Ok(())
        }

        pub fn stop(&self) {
            self.running.store(false, Ordering::SeqCst);
        }
    }
}

impl Default for ForegroundMonitor {
    fn default() -> Self {
        Self::new()
    }
}

pub use imp::ForegroundMonitor;
