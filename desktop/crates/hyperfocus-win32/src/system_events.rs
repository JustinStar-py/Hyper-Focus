use std::sync::Arc;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SystemWakeEvent {
    TimeChanged,
    PowerResumed,
    PowerSuspended,
}

pub type SystemEventCallback = Arc<dyn Fn(SystemWakeEvent) + Send + Sync + 'static>;

#[cfg(windows)]
mod imp {
    use super::{SystemEventCallback, SystemWakeEvent};
    use std::mem::size_of;
    use std::sync::atomic::{AtomicU32, Ordering};
    use std::sync::{Arc, Mutex, Once, OnceLock};
    use std::thread::{self, JoinHandle};
    use windows::core::{w, PCWSTR};
    use windows::Win32::Foundation::{HINSTANCE, HWND, LPARAM, LRESULT, WPARAM};
    use windows::Win32::System::LibraryLoader::GetModuleHandleW;
    use windows::Win32::System::Threading::GetCurrentThreadId;
    use windows::Win32::UI::WindowsAndMessaging::{
        CreateWindowExW, DefWindowProcW, DestroyWindow, DispatchMessageW, GetMessageW,
        PostThreadMessageW, RegisterClassExW, TranslateMessage, MSG, PBT_APMRESUMEAUTOMATIC,
        PBT_APMRESUMESUSPEND, PBT_APMSUSPEND, WM_POWERBROADCAST, WM_QUIT, WM_TIMECHANGE,
        WNDCLASSEXW, WS_EX_TOOLWINDOW, WS_OVERLAPPED,
    };

    const SYS_LISTENER_CLASS: PCWSTR = w!("HyperFocusSystemEventListenerV1");
    static CLASS_REGISTERED: Once = Once::new();
    static SYS_CALLBACK: OnceLock<Mutex<Option<SystemEventCallback>>> = OnceLock::new();

    fn cb_store() -> &'static Mutex<Option<SystemEventCallback>> {
        SYS_CALLBACK.get_or_init(|| Mutex::new(None))
    }

    unsafe extern "system" fn sys_wnd_proc(
        hwnd: HWND,
        msg: u32,
        wparam: WPARAM,
        lparam: LPARAM,
    ) -> LRESULT {
        match msg {
            WM_TIMECHANGE => {
                if let Some(cb) = cb_store().lock().ok().and_then(|g| g.clone()) {
                    cb(SystemWakeEvent::TimeChanged);
                }
                LRESULT(0)
            }
            WM_POWERBROADCAST => {
                let code = wparam.0 as u32;
                let ev = if code == PBT_APMRESUMEAUTOMATIC || code == PBT_APMRESUMESUSPEND {
                    Some(SystemWakeEvent::PowerResumed)
                } else if code == PBT_APMSUSPEND {
                    Some(SystemWakeEvent::PowerSuspended)
                } else {
                    None
                };
                if let Some(event) = ev {
                    if let Some(cb) = cb_store().lock().ok().and_then(|g| g.clone()) {
                        cb(event);
                    }
                }
                LRESULT(1)
            }
            _ => DefWindowProcW(hwnd, msg, wparam, lparam),
        }
    }

    /// Invisible top-level window (never shown, 0x0, zero taskbar presence) that natively receives
    /// `WM_TIMECHANGE` and `WM_POWERBROADCAST` broadcasts with 0% CPU when idle.
    pub struct SystemEventListener {
        thread_id: Arc<AtomicU32>,
        handle: Mutex<Option<JoinHandle<()>>>,
    }

    impl SystemEventListener {
        pub fn new() -> Self {
            Self {
                thread_id: Arc::new(AtomicU32::new(0)),
                handle: Mutex::new(None),
            }
        }

        pub fn is_running(&self) -> bool {
            self.handle.lock().map(|g| g.is_some()).unwrap_or(false)
        }

        pub fn start(&self, callback: SystemEventCallback) -> Result<(), String> {
            let mut slot = self
                .handle
                .lock()
                .map_err(|_| "قفل شنودگر رویداد سیستم در دسترس نیست.".to_string())?;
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
                .name("hf-sys-events".to_string())
                .spawn(move || {
                    // SAFETY: Current Win32 thread ID and process module handle.
                    let tid = unsafe { GetCurrentThreadId() };
                    tid_ref.store(tid, Ordering::SeqCst);
                    let hmod = match unsafe { GetModuleHandleW(PCWSTR::null()) } {
                        Ok(h) => h,
                        Err(_) => {
                            let _ = tx.send(Err("GetModuleHandleW ناموفق بود.".to_string()));
                            return;
                        }
                    };
                    let hinstance: HINSTANCE = hmod.into();

                    CLASS_REGISTERED.call_once(|| {
                        // SAFETY: Registers hidden listener window class once per process.
                        unsafe {
                            let wc = WNDCLASSEXW {
                                cbSize: size_of::<WNDCLASSEXW>() as u32,
                                lpfnWndProc: Some(sys_wnd_proc),
                                hInstance: hinstance,
                                lpszClassName: SYS_LISTENER_CLASS,
                                ..Default::default()
                            };
                            let _ = RegisterClassExW(&wc);
                        }
                    });

                    // Must be a top-level hidden window (NOT HWND_MESSAGE) to receive WM_TIMECHANGE
                    // and WM_POWERBROADCAST broadcasts from Windows.
                    // SAFETY: Hidden 0x0 top-level window without WS_VISIBLE.
                    let hwnd = match unsafe {
                        CreateWindowExW(
                            WS_EX_TOOLWINDOW,
                            SYS_LISTENER_CLASS,
                            w!("HyperFocusSystemEvents"),
                            WS_OVERLAPPED,
                            0,
                            0,
                            0,
                            0,
                            None,
                            None,
                            Some(hinstance),
                            None,
                        )
                    } {
                        Ok(h) => h,
                        Err(_) => {
                            let _ = tx.send(Err(
                                "ساخت پنجره شنودگر رویداد سیستم ناموفق بود.".to_string()
                            ));
                            return;
                        }
                    };

                    let _ = tx.send(Ok(()));

                    let mut msg = MSG::default();
                    // SAFETY: Parked message loop (0% CPU until OS broadcasts time/power change).
                    while unsafe { GetMessageW(&mut msg, None, 0, 0) }.as_bool() {
                        unsafe {
                            let _ = TranslateMessage(&msg);
                            DispatchMessageW(&msg);
                        }
                    }

                    // SAFETY: Destroy our hidden window before exiting thread.
                    unsafe {
                        let _ = DestroyWindow(hwnd);
                    }
                    tid_ref.store(0, Ordering::SeqCst);
                })
                .map_err(|e| format!("ایجاد نخ شنودگر رویداد سیستم ناموفق بود: {e}"))?;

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
                    Err("نخ شنودگر رویداد سیستم پیش از آماده‌سازی متوقف شد.".to_string())
                }
            }
        }

        pub fn stop(&self) {
            let tid = self.thread_id.load(Ordering::SeqCst);
            if tid != 0 {
                // SAFETY: Cleanly exits GetMessageW.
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

    impl Default for SystemEventListener {
        fn default() -> Self {
            Self::new()
        }
    }

    impl Drop for SystemEventListener {
        fn drop(&mut self) {
            self.stop();
        }
    }
}

#[cfg(not(windows))]
mod imp {
    use super::SystemEventCallback;
    use std::sync::atomic::{AtomicBool, Ordering};

    pub struct SystemEventListener {
        running: AtomicBool,
    }

    impl SystemEventListener {
        pub fn new() -> Self {
            Self {
                running: AtomicBool::new(false),
            }
        }

        pub fn is_running(&self) -> bool {
            self.running.load(Ordering::SeqCst)
        }

        pub fn start(&self, _callback: SystemEventCallback) -> Result<(), String> {
            self.running.store(true, Ordering::SeqCst);
            Ok(())
        }

        pub fn stop(&self) {
            self.running.store(false, Ordering::SeqCst);
        }
    }

    impl Default for SystemEventListener {
        fn default() -> Self {
            Self::new()
        }
    }
}

pub use imp::SystemEventListener;
