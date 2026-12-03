use serde_json::Value;
use tauri::AppHandle;

/// Explicit platform capability matrix so shared logic (`bridge.rs`, `lib.rs`) branches on
/// documented engine capabilities rather than ad-hoc OS checks, keeping macOS, Windows, and Linux
/// strictly isolated where engines differ while sharing 100% of common logic.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct PlatformCaps {
    /// WebKitGTK navigation error recovery, first-boot UA recording, and XHR OTP headers on Linux.
    pub linux_webkit_quirks: bool,
    /// Closing the main window exits the application cleanly instead of hiding to background tray/dock.
    pub close_main_exits_app: bool,
}

#[cfg(target_os = "linux")]
pub const CAPS: PlatformCaps = PlatformCaps {
    linux_webkit_quirks: true,
    close_main_exits_app: true,
};

#[cfg(not(target_os = "linux"))]
pub const CAPS: PlatformCaps = PlatformCaps {
    linux_webkit_quirks: false,
    close_main_exits_app: false,
};

#[cfg(target_os = "windows")]
pub async fn native_webview_call(
    app_opt: Option<&AppHandle>,
    method: &str,
    params: Value,
    timeout_secs: u64,
) -> Result<Value, String> {
    crate::win_webview_bridge::native_call(app_opt, method, params, timeout_secs).await
}

#[cfg(target_os = "linux")]
pub async fn native_webview_call(
    app_opt: Option<&AppHandle>,
    method: &str,
    params: Value,
    timeout_secs: u64,
) -> Result<Value, String> {
    crate::linux_webview_bridge::native_call(app_opt, method, params, timeout_secs).await
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_platform_caps_match_target_os() {
        if cfg!(target_os = "linux") {
            assert!(CAPS.linux_webkit_quirks);
            assert!(CAPS.close_main_exits_app);
        } else {
            assert!(!CAPS.linux_webkit_quirks);
            assert!(!CAPS.close_main_exits_app);
        }
    }
}
