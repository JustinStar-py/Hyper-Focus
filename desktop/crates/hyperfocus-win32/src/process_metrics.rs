use hyperfocus_core::MemoryMeasurement;

#[derive(Debug, Clone, Default)]
pub struct HostMetricsSample {
    pub pid: u32,
    pub memory: MemoryMeasurement,
    pub handle_count: Option<u32>,
    pub gdi_object_count: Option<u32>,
    pub user_object_count: Option<u32>,
    pub thread_count: Option<u32>,
}

#[derive(Debug, Clone, Default)]
pub struct WebView2MetricsSample {
    pub process_count: Option<u32>,
    pub pids: Vec<u32>,
    pub memory: MemoryMeasurement,
}

#[derive(Debug, Default)]
#[cfg_attr(not(windows), allow(dead_code))]
pub struct CpuUsageSampler {
    last_sys_total: Option<u64>,
    last_proc_total: Option<u64>,
}

#[cfg(windows)]
mod imp {
    use super::{CpuUsageSampler, HostMetricsSample, WebView2MetricsSample};
    use hyperfocus_core::MemoryMeasurement;
    use std::collections::{HashMap, HashSet, VecDeque};
    use std::mem::size_of;
    use windows::Win32::Foundation::{CloseHandle, FILETIME, HANDLE};
    use windows::Win32::System::Diagnostics::ToolHelp::{
        CreateToolhelp32Snapshot, Process32FirstW, Process32NextW, PROCESSENTRY32W,
        TH32CS_SNAPPROCESS,
    };
    use windows::Win32::System::ProcessStatus::{
        K32GetProcessMemoryInfo, PROCESS_MEMORY_COUNTERS, PROCESS_MEMORY_COUNTERS_EX,
        PROCESS_MEMORY_COUNTERS_EX2,
    };
    use windows::Win32::System::Threading::{
        GetCurrentProcess, GetCurrentProcessId, GetGuiResources, GetProcessHandleCount,
        GetProcessTimes, GetSystemTimes, OpenProcess, GR_GDIOBJECTS, GR_USEROBJECTS,
        PROCESS_QUERY_LIMITED_INFORMATION,
    };

    struct OwnedHandle(HANDLE);

    impl Drop for OwnedHandle {
        fn drop(&mut self) {
            if !self.0.is_invalid() {
                // SAFETY: `self.0` was returned by a successful Win32 handle creation API
                // and is owned exclusively by this guard.
                let _ = unsafe { CloseHandle(self.0) };
            }
        }
    }

    fn filetime_to_u64(ft: FILETIME) -> u64 {
        ((ft.dwHighDateTime as u64) << 32) | (ft.dwLowDateTime as u64)
    }

    fn query_memory_for_handle(handle: HANDLE) -> MemoryMeasurement {
        // Prefer PROCESS_MEMORY_COUNTERS_EX2 (Windows 10/11 22H2+) for true PrivateWorkingSetSize.
        let mut ex2 = PROCESS_MEMORY_COUNTERS_EX2 {
            cb: size_of::<PROCESS_MEMORY_COUNTERS_EX2>() as u32,
            ..Default::default()
        };
        // SAFETY: `ex2` is properly initialized with `cb = size_of::<PROCESS_MEMORY_COUNTERS_EX2>()`
        // and its layout begins with `PROCESS_MEMORY_COUNTERS` as required by K32GetProcessMemoryInfo.
        let ok_ex2 = unsafe {
            K32GetProcessMemoryInfo(
                handle,
                (&mut ex2 as *mut PROCESS_MEMORY_COUNTERS_EX2).cast::<PROCESS_MEMORY_COUNTERS>(),
                ex2.cb,
            )
            .as_bool()
        };
        if ok_ex2 {
            return MemoryMeasurement {
                private_working_set_bytes: Some(ex2.PrivateWorkingSetSize as u64),
                private_bytes: Some(ex2.PrivateUsage as u64),
                working_set_bytes: Some(ex2.WorkingSetSize as u64),
            };
        }

        // Graceful fallback on older Windows builds: report PrivateBytes and WorkingSetSize,
        // leaving PrivateWorkingSetSize as None rather than fabricating a number.
        let mut ex = PROCESS_MEMORY_COUNTERS_EX {
            cb: size_of::<PROCESS_MEMORY_COUNTERS_EX>() as u32,
            ..Default::default()
        };
        // SAFETY: `ex` is properly sized and aligned for K32GetProcessMemoryInfo.
        let ok_ex = unsafe {
            K32GetProcessMemoryInfo(
                handle,
                (&mut ex as *mut PROCESS_MEMORY_COUNTERS_EX).cast::<PROCESS_MEMORY_COUNTERS>(),
                ex.cb,
            )
            .as_bool()
        };
        if ok_ex {
            MemoryMeasurement {
                private_working_set_bytes: None,
                private_bytes: Some(ex.PrivateUsage as u64),
                working_set_bytes: Some(ex.WorkingSetSize as u64),
            }
        } else {
            MemoryMeasurement::default()
        }
    }

    fn utf16_z_to_string(buf: &[u16]) -> String {
        let len = buf.iter().position(|&c| c == 0).unwrap_or(buf.len());
        String::from_utf16_lossy(&buf[..len])
    }

    struct ProcessRow {
        pid: u32,
        parent_pid: u32,
        thread_count: u32,
        exe_name: String,
    }

    fn snapshot_processes() -> Option<Vec<ProcessRow>> {
        // SAFETY: Creating a process snapshot requires no special privileges and returns
        // a valid snapshot handle on success.
        let snap = unsafe { CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0) }.ok()?;
        let _guard = OwnedHandle(snap);

        let mut entry = PROCESSENTRY32W {
            dwSize: size_of::<PROCESSENTRY32W>() as u32,
            ..Default::default()
        };
        let mut rows = Vec::with_capacity(256);

        // SAFETY: `entry.dwSize` is initialized before calling Process32FirstW / Process32NextW.
        if unsafe { Process32FirstW(snap, &mut entry) }.is_ok() {
            loop {
                rows.push(ProcessRow {
                    pid: entry.th32ProcessID,
                    parent_pid: entry.th32ParentProcessID,
                    thread_count: entry.cntThreads,
                    exe_name: utf16_z_to_string(&entry.szExeFile),
                });
                if unsafe { Process32NextW(snap, &mut entry) }.is_err() {
                    break;
                }
            }
        }
        Some(rows)
    }

    pub fn sample_host_and_owned_webview2(
        tracked_wv2_pids: &[u32],
    ) -> (HostMetricsSample, WebView2MetricsSample) {
        // SAFETY: GetCurrentProcessId and GetCurrentProcess return pseudo-handle / PID without ownership.
        let current_pid = unsafe { GetCurrentProcessId() };
        let current_handle = unsafe { GetCurrentProcess() };

        let host_memory = query_memory_for_handle(current_handle);

        let mut handles: u32 = 0;
        // SAFETY: `current_handle` is valid and `&mut handles` is writable.
        let handle_count = unsafe { GetProcessHandleCount(current_handle, &mut handles) }
            .ok()
            .map(|_| handles);

        // SAFETY: `GetGuiResources` on the current process pseudo-handle requires no special rights.
        let gdi_object_count = Some(unsafe { GetGuiResources(current_handle, GR_GDIOBJECTS) });
        let user_object_count = Some(unsafe { GetGuiResources(current_handle, GR_USEROBJECTS) });

        let snapshot = snapshot_processes();
        let thread_count = snapshot.as_ref().and_then(|rows| {
            rows.iter()
                .find(|r| r.pid == current_pid)
                .map(|r| r.thread_count)
        });

        let webview2 = match snapshot {
            Some(rows) => {
                let mut children_by_parent: HashMap<u32, Vec<&ProcessRow>> = HashMap::new();
                let mut by_pid: HashMap<u32, &ProcessRow> = HashMap::new();
                for row in &rows {
                    children_by_parent
                        .entry(row.parent_pid)
                        .or_default()
                        .push(row);
                    by_pid.insert(row.pid, row);
                }

                // BFS rooted at this Hyper Focus host PID PLUS any previously observed owned
                // `msedgewebview2.exe` PIDs that are still alive in the OS process table.
                // Tracking previously observed PIDs prevents a false-positive `0` if the browser
                // process exits slightly before one of its child GPU/renderer processes.
                let mut queue = VecDeque::new();
                let mut visited = HashSet::new();
                queue.push_back(current_pid);
                visited.insert(current_pid);
                for &known_pid in tracked_wv2_pids {
                    if known_pid != 0 && known_pid != current_pid {
                        if let Some(row) = by_pid.get(&known_pid) {
                            if row.exe_name.eq_ignore_ascii_case("msedgewebview2.exe")
                                && visited.insert(known_pid)
                            {
                                queue.push_back(known_pid);
                            }
                        }
                    }
                }

                let mut owned_wv2_pids = Vec::new();
                while let Some(pid) = queue.pop_front() {
                    if pid != current_pid {
                        if let Some(row) = by_pid.get(&pid) {
                            if row.exe_name.eq_ignore_ascii_case("msedgewebview2.exe") {
                                owned_wv2_pids.push(pid);
                            }
                        }
                    }
                    if let Some(children) = children_by_parent.get(&pid) {
                        for child in children {
                            if visited.insert(child.pid)
                                && (pid == current_pid
                                    || child.exe_name.eq_ignore_ascii_case("msedgewebview2.exe"))
                            {
                                queue.push_back(child.pid);
                            }
                        }
                    }
                }

                let mut total_mem = MemoryMeasurement::default();
                for pid in &owned_wv2_pids {
                    // SAFETY: Opening a process with minimal query-only access right; handle closed on drop.
                    if let Ok(h) =
                        unsafe { OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, *pid) }
                    {
                        let _guard = OwnedHandle(h);
                        let m = query_memory_for_handle(h);
                        total_mem.add_assign(&m);
                    }
                }

                WebView2MetricsSample {
                    process_count: Some(owned_wv2_pids.len() as u32),
                    pids: owned_wv2_pids,
                    memory: total_mem,
                }
            }
            None => WebView2MetricsSample::default(),
        };

        (
            HostMetricsSample {
                pid: current_pid,
                memory: host_memory,
                handle_count,
                gdi_object_count,
                user_object_count,
                thread_count,
            },
            webview2,
        )
    }

    impl CpuUsageSampler {
        pub fn sample(&mut self) -> Option<f64> {
            let mut sys_idle = FILETIME::default();
            let mut sys_kernel = FILETIME::default();
            let mut sys_user = FILETIME::default();
            let mut proc_create = FILETIME::default();
            let mut proc_exit = FILETIME::default();
            let mut proc_kernel = FILETIME::default();
            let mut proc_user = FILETIME::default();

            // SAFETY: Valid output pointers and pseudo-handle from GetCurrentProcess.
            let sys_ok = unsafe {
                GetSystemTimes(
                    Some(&mut sys_idle),
                    Some(&mut sys_kernel),
                    Some(&mut sys_user),
                )
            }
            .is_ok();
            let proc_ok = unsafe {
                GetProcessTimes(
                    GetCurrentProcess(),
                    &mut proc_create,
                    &mut proc_exit,
                    &mut proc_kernel,
                    &mut proc_user,
                )
            }
            .is_ok();

            if !sys_ok || !proc_ok {
                return None;
            }

            let sys_total = filetime_to_u64(sys_kernel).saturating_add(filetime_to_u64(sys_user));
            let proc_total =
                filetime_to_u64(proc_kernel).saturating_add(filetime_to_u64(proc_user));

            let result = match (self.last_sys_total, self.last_proc_total) {
                (Some(prev_sys), Some(prev_proc)) if sys_total > prev_sys => {
                    let delta_sys = (sys_total - prev_sys) as f64;
                    let delta_proc = proc_total.saturating_sub(prev_proc) as f64;
                    Some(((delta_proc / delta_sys) * 100.0).clamp(0.0, 100.0))
                }
                _ => None,
            };

            self.last_sys_total = Some(sys_total);
            self.last_proc_total = Some(proc_total);
            result
        }
    }
}

#[cfg(not(windows))]
mod imp {
    use super::{CpuUsageSampler, HostMetricsSample, WebView2MetricsSample};
    use hyperfocus_core::MemoryMeasurement;

    pub fn sample_host_and_owned_webview2(
        _tracked_wv2_pids: &[u32],
    ) -> (HostMetricsSample, WebView2MetricsSample) {
        (
            HostMetricsSample {
                pid: std::process::id(),
                memory: MemoryMeasurement::default(),
                handle_count: None,
                gdi_object_count: None,
                user_object_count: None,
                thread_count: None,
            },
            WebView2MetricsSample::default(),
        )
    }

    impl CpuUsageSampler {
        pub fn sample(&mut self) -> Option<f64> {
            None
        }
    }
}

pub use imp::sample_host_and_owned_webview2;
