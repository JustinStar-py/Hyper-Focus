#[cfg(windows)]
mod imp {
    use windows::core::w;
    use windows::Win32::Foundation::{CloseHandle, GetLastError, ERROR_ALREADY_EXISTS, HANDLE};
    use windows::Win32::System::Threading::CreateMutexW;

    pub struct SingleInstanceLock {
        handle: HANDLE,
    }

    // SAFETY: The named Win32 mutex handle is released only on final process shutdown (Drop).
    unsafe impl Send for SingleInstanceLock {}
    unsafe impl Sync for SingleInstanceLock {}

    impl SingleInstanceLock {
        pub fn acquire() -> Result<Option<Self>, String> {
            // SAFETY: Creating a per-session named mutex requires no admin privileges.
            let handle = unsafe {
                CreateMutexW(None, false, w!("Local\\HyperFocusDesktopPoc_0_0_1_Mutex"))
            }
            .map_err(|e| format!("ایجاد Mutex تک‌نمونه‌ای ناموفق بود: {e}"))?;

            // SAFETY: Checking immediately after CreateMutexW on the same thread.
            let already_exists = unsafe { GetLastError() } == ERROR_ALREADY_EXISTS;
            if already_exists {
                let _ = unsafe { CloseHandle(handle) };
                return Ok(None);
            }
            Ok(Some(Self { handle }))
        }
    }

    impl Drop for SingleInstanceLock {
        fn drop(&mut self) {
            if !self.handle.is_invalid() {
                // SAFETY: `self.handle` is exclusively owned by this guard.
                let _ = unsafe { CloseHandle(self.handle) };
            }
        }
    }
}

#[cfg(not(windows))]
mod imp {
    pub struct SingleInstanceLock;

    impl SingleInstanceLock {
        pub fn acquire() -> Result<Option<Self>, String> {
            Ok(Some(Self))
        }
    }
}

pub use imp::SingleInstanceLock;
