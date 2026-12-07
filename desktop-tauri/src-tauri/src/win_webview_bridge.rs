#![cfg(target_os = "windows")]

use serde_json::{json, Value};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::OnceLock;
use std::time::{Duration, Instant};
use tauri::webview::PageLoadEvent;
use tauri::{AppHandle, Manager, Theme, WebviewUrl, WebviewWindow, WebviewWindowBuilder, WindowEvent};
use tokio::sync::oneshot;
use url::Url;
use webview2_com::Microsoft::Web::WebView2::Win32::{
    ICoreWebView2Cookie, ICoreWebView2CookieManager, ICoreWebView2_2,
    COREWEBVIEW2_COOKIE_SAME_SITE_KIND_LAX,
};
use webview2_com::{take_pwstr, GetCookiesCompletedHandler};
use windows_core::{Interface, HSTRING, PCWSTR, PWSTR};

const BRIDGE_WINDOW_LABEL: &str = "lindo-bridge-host";
const BROWSER_WINDOW_LABEL: &str = "lindo-forum-browser";

static VERIFY_CANCELLED: AtomicBool = AtomicBool::new(false);
static BRIDGE_LOADING: AtomicBool = AtomicBool::new(false);
static BRIDGE_ORIGIN_404: AtomicBool = AtomicBool::new(false);
static BRIDGE_INTERACTIVE: AtomicBool = AtomicBool::new(false);
static BRIDGE_CHALLENGE_SEEN: AtomicBool = AtomicBool::new(false);
static POST_CHALLENGE_NAVS: AtomicU64 = AtomicU64::new(0);
static EVAL_SEQ: AtomicU64 = AtomicU64::new(1);
static RELOAD_EPOCH: AtomicU64 = AtomicU64::new(0);
static PROTOCOL_REGISTERED: OnceLock<()> = OnceLock::new();
static CACHED_BRIDGE_UA: OnceLock<std::sync::Mutex<String>> = OnceLock::new();

fn configure_forum_webview<'a, R: tauri::Runtime, M: Manager<R>>(
    mut builder: WebviewWindowBuilder<'a, R, M>,
    app: &AppHandle,
    window_label: &'static str,
) -> WebviewWindowBuilder<'a, R, M> {
    let mode_pref = app
        .try_state::<std::sync::Arc<crate::bridge::BridgeEngine>>()
        .map(|e| e.state.lock().unwrap().preferences.ech_routing_mode.clone())
        .unwrap_or_else(|| "smart_auto".to_string());
    if let Some((args, data_dir)) = crate::ech_desktop::windows_webview_proxy_args(&mode_pref) {
        builder = builder
            .data_directory(data_dir)
            .additional_browser_args(&args);
    } else {
        let data_dir = crate::legacy::lindo_home_dir().join("webview2-forum");
        let _ = std::fs::create_dir_all(&data_dir);
        builder = builder.data_directory(data_dir);
    }
    let host = app.clone();
    let load_host = app.clone();
    builder
        .on_navigation(move |url| {
            if !matches!(url.scheme(), "discourse" | "lindo")
                || !matches!(url.host_str(), Some("auth_redirect" | "qr-login"))
            {
                if window_label == BRIDGE_WINDOW_LABEL && is_forum_host(url.host_str()) {
                    if let Some(engine) = host.try_state::<std::sync::Arc<crate::bridge::BridgeEngine>>() {
                        engine.notify_verify_event();
                    }
                }
                return true;
            }
            let left_site_window = window_label == BRIDGE_WINDOW_LABEL;
            if left_site_window {
                VERIFY_CANCELLED.store(true, Ordering::SeqCst);
            }
            if let Some(window) = host.get_webview_window(window_label) {
                let _ = window.hide();
            }
            let app = host.clone();
            let raw = url.to_string();
            tauri::async_runtime::spawn(async move {
                if let Some(engine) = app.try_state::<std::sync::Arc<crate::bridge::BridgeEngine>>() {
                    let _ = engine.handle_window_redirect(&app, &raw, left_site_window).await;
                }
            });
            false
        })
        .on_page_load(move |_wv, payload| {
            if window_label != BRIDGE_WINDOW_LABEL {
                return;
            }
            match payload.event() {
                PageLoadEvent::Started => {
                    BRIDGE_LOADING.store(true, Ordering::Relaxed);
                    if is_forum_host(payload.url().host_str()) {
                        if let Some(engine) =
                            load_host.try_state::<std::sync::Arc<crate::bridge::BridgeEngine>>()
                        {
                            engine.notify_verify_event();
                        }
                    }
                }
                PageLoadEvent::Finished => {
                    BRIDGE_LOADING.store(false, Ordering::Relaxed);
                    if let Some(engine) =
                        load_host.try_state::<std::sync::Arc<crate::bridge::BridgeEngine>>()
                    {
                        engine.notify_verify_event();
                    }
                }
            }
        })
}

fn cached_bridge_ua() -> &'static std::sync::Mutex<String> {
    CACHED_BRIDGE_UA.get_or_init(|| std::sync::Mutex::new(String::new()))
}

fn is_forum_host(host: Option<&str>) -> bool {
    let Some(h) = host else { return false };
    let lower = h.to_ascii_lowercase();
    lower == "linux.do" || lower.ends_with(".linux.do")
}

fn register_windows_url_protocols_once() {
    PROTOCOL_REGISTERED.get_or_init(|| {
        let Ok(exe_path) = std::env::current_exe() else {
            return;
        };
        let Some(exe_str) = exe_path.to_str() else {
            return;
        };
        let cmd_val = format!("\"{}\" \"%1\"", exe_str);
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x08000000;

        for scheme in ["discourse", "lindo"] {
            let base_key = format!(r"HKCU\Software\Classes\{scheme}");
            let cmd_key = format!(r"{base_key}\shell\open\command");
            let _ = std::process::Command::new("reg")
                .args(["add", &base_key, "/ve", "/d", &format!("URL:{scheme} Protocol"), "/f"])
                .creation_flags(CREATE_NO_WINDOW)
                .status();
            let _ = std::process::Command::new("reg")
                .args(["add", &base_key, "/v", "URL Protocol", "/d", "", "/f"])
                .creation_flags(CREATE_NO_WINDOW)
                .status();
            let _ = std::process::Command::new("reg")
                .args(["add", &cmd_key, "/ve", "/d", &cmd_val, "/f"])
                .creation_flags(CREATE_NO_WINDOW)
                .status();
        }
    });
}

fn ensure_bridge_window(app: &AppHandle) -> Result<WebviewWindow, String> {
    if let Some(existing) = app.get_webview_window(BRIDGE_WINDOW_LABEL) {
        return Ok(existing);
    }
    let init_url: Url = "about:blank"
        .parse()
        .map_err(|e| format!("Invalid init URL: {e}"))?;

    // Preserve genuine Edge WebView2 User-Agent and untouched document DOM (zero initialization scripts).
    let wv = configure_forum_webview(
        WebviewWindowBuilder::new(app, BRIDGE_WINDOW_LABEL, WebviewUrl::External(init_url)),
        app,
        BRIDGE_WINDOW_LABEL,
    )
        .title("linux.do · 安全验证与登录")
        .inner_size(680.0, 560.0)
        .min_inner_size(380.0, 400.0)
        .resizable(true)
        .visible(false)
        .center()
        .build()
        .map_err(|e| format!("无法初始化 WebView2 桥接实例: {e}"))?;

    wv.on_window_event({
        let wv_clone = wv.clone();
        let app_clone = app.clone();
        move |event| {
            if let WindowEvent::CloseRequested { api, .. } = event {
                api.prevent_close();
                VERIFY_CANCELLED.store(true, Ordering::SeqCst);
                let _ = wv_clone.hide();
                if let Some(engine) =
                    app_clone.try_state::<std::sync::Arc<crate::bridge::BridgeEngine>>()
                {
                    engine.notify_verify_event();
                }
            }
        }
    });

    Ok(wv)
}

fn open_or_reuse_browser_window(app: &AppHandle, target_url: Url, dark: bool) -> Result<(), String> {
    let theme = if dark { Theme::Dark } else { Theme::Light };
    if let Some(existing) = app.get_webview_window(BROWSER_WINDOW_LABEL) {
        let _ = existing.set_theme(Some(theme));
        let _ = existing.navigate(target_url);
        let _ = existing.unminimize();
        let _ = existing.show();
        let _ = existing.set_focus();
        return Ok(());
    }

    let browser = configure_forum_webview(
        WebviewWindowBuilder::new(
            app,
            BROWSER_WINDOW_LABEL,
            WebviewUrl::External(target_url),
        ),
        app,
        BROWSER_WINDOW_LABEL,
    )
    .title("linux.do")
    .inner_size(1120.0, 780.0)
    .min_inner_size(720.0, 520.0)
    .resizable(true)
    .theme(Some(theme))
    .center()
    .visible(true)
    .focused(true)
    .build()
    .map_err(|e| format!("无法打开内置浏览器窗口: {e}"))?;

    browser.on_window_event({
        let b_clone = browser.clone();
        move |event| {
            if let WindowEvent::CloseRequested { api, .. } = event {
                api.prevent_close();
                let _ = b_clone.hide();
            }
        }
    });

    Ok(())
}

async fn eval_single_sync(wv: &WebviewWindow, js: String) -> Result<String, String> {
    let (tx, rx) = oneshot::channel::<String>();
    let cell = std::sync::Mutex::new(Some(tx));
    wv.eval_with_callback(js, move |raw_json| {
        if let Ok(mut guard) = cell.lock() {
            if let Some(sender) = guard.take() {
                let _ = sender.send(raw_json);
            }
        }
    })
    .map_err(|e| format!("WebView2 脚本调用失败: {e}"))?;

    tokio::time::timeout(Duration::from_secs(6), rx)
        .await
        .map_err(|_| "WebView2 同步脚本读取超时".to_string())?
        .map_err(|_| "WebView2 回调通道已关闭".to_string())
}

async fn eval_async_promise(
    wv: &WebviewWindow,
    script: &str,
    timeout_secs: u64,
) -> Result<Value, String> {
    let slot = format!("__lindo_r_{}", EVAL_SEQ.fetch_add(1, Ordering::Relaxed));
    let launch_js = format!(
        r#"(() => {{
  window.__lindoAsyncStore = window.__lindoAsyncStore || Object.create(null);
  (async () => {{
    try {{
      const val = await ({script});
      window.__lindoAsyncStore["{slot}"] = JSON.stringify({{ done: true, ok: true, value: val === undefined ? null : val }});
    }} catch (err) {{
      window.__lindoAsyncStore["{slot}"] = JSON.stringify({{ done: true, ok: false, error: String((err && err.message) || err || "Eval error") }});
    }}
  }})();
  return true;
}})()"#
    );

    wv.eval(launch_js)
        .map_err(|e| format!("WebView2 启动异步脚本失败: {e}"))?;

    poll_async_slot(wv, &slot, timeout_secs).await
}

async fn poll_async_slot(
    wv: &WebviewWindow,
    slot: &str,
    timeout_secs: u64,
) -> Result<Value, String> {
    let poll_js = format!(
        r#"(() => {{
  const st = window.__lindoAsyncStore;
  if (!st) return "";
  const hit = st["{slot}"];
  if (hit !== undefined) {{
    delete st["{slot}"];
    return hit;
  }}
  return "";
}})()"#
    );

    let deadline = Instant::now() + Duration::from_secs(timeout_secs.max(2));
    let mut delay_ms = 10u64;
    let mut last_poll_err: Option<String> = None;

    while Instant::now() < deadline {
        tokio::time::sleep(Duration::from_millis(delay_ms)).await;
        delay_ms = (delay_ms + 12).min(55);

        let raw = match eval_single_sync(wv, poll_js.clone()).await {
            Ok(r) => {
                last_poll_err = None;
                r
            }
            Err(e) => {
                last_poll_err = Some(e);
                continue;
            }
        };
        let trimmed = raw.trim();
        if trimmed.is_empty() || trimmed == "null" || trimmed == "\"\"" {
            continue;
        }
        // `eval_with_callback` returns a JSON-encoded string of our `JSON.stringify(...)` payload
        let inner_json_str: String = match serde_json::from_str::<String>(trimmed) {
            Ok(s) => s,
            Err(_) => trimmed.to_string(),
        };
        if inner_json_str.is_empty() {
            continue;
        }
        let envelope: Value = match serde_json::from_str(&inner_json_str) {
            Ok(v) => v,
            Err(e) => {
                let cleanup_js = format!(
                    r#"if (window.__lindoAsyncStore) {{ delete window.__lindoAsyncStore["{slot}"]; }}"#
                );
                let _ = wv.eval(cleanup_js);
                return Err(format!("解析 WebView2 返回结果失败: {e}"));
            }
        };
        if envelope.get("ok").and_then(|b| b.as_bool()) == Some(true) {
            return Ok(envelope.get("value").cloned().unwrap_or(Value::Null));
        } else {
            let err_msg = envelope
                .get("error")
                .and_then(|e| e.as_str())
                .unwrap_or("WebView2 script execution failed");
            return Err(err_msg.to_string());
        }
    }

    let cleanup_js = format!(
        r#"if (window.__lindoAsyncStore) {{ delete window.__lindoAsyncStore["{slot}"]; }}"#
    );
    let _ = wv.eval(cleanup_js);
    if let Some(err) = last_poll_err {
        Err(format!("WebView2 异步操作超时 ({err})"))
    } else {
        Err("WebView2 异步操作超时".to_string())
    }
}

fn purge_storage_auth_js(wv: &WebviewWindow) {
    let _ = wv.eval(
        r#"try {
  if (location.hostname === 'linux.do') {
    for (const k of ['authentication_data']) {
      try { localStorage.removeItem(k); } catch (_) {}
      try { sessionStorage.removeItem(k); } catch (_) {}
    }
  }
} catch (_) {}"#,
    );
}



#[derive(Debug, Clone, PartialEq, Eq)]
struct WinForumCookie {
    name: String,
    value: String,
    /// Exact raw WebView2 domain including leading dot (e.g. `".linux.do"` vs host-only `"linux.do"`).
    /// NEVER pass through `cookie::Cookie::domain()`, which strips the leading dot and breaks
    /// both `hostOnly` detection and WebView2 `DeleteCookie` for dot-prefixed domains!
    domain: String,
    path: String,
}

impl WinForumCookie {
    fn clean_domain(&self) -> &str {
        self.domain
            .strip_prefix('.')
            .unwrap_or(&self.domain)
            .trim_end_matches('.')
    }

    fn host_only(&self) -> bool {
        !self.domain.starts_with('.')
    }
}

unsafe fn extract_win32_cookie(ck: &ICoreWebView2Cookie) -> Result<WinForumCookie, String> {
    let mut name = PWSTR::null();
    ck.Name(&mut name)
        .map_err(|e| format!("读取 Cookie 名称失败: {e}"))?;
    let name = take_pwstr(name);

    let mut value = PWSTR::null();
    ck.Value(&mut value)
        .map_err(|e| format!("读取 Cookie 值失败: {e}"))?;
    let value = take_pwstr(value);

    let mut domain = PWSTR::null();
    ck.Domain(&mut domain)
        .map_err(|e| format!("读取 Cookie 域名失败: {e}"))?;
    let domain = take_pwstr(domain);

    let mut path = PWSTR::null();
    ck.Path(&mut path)
        .map_err(|e| format!("读取 Cookie 路径失败: {e}"))?;
    let path = take_pwstr(path);

    Ok(WinForumCookie {
        name,
        value,
        domain: if domain.is_empty() {
            "linux.do".to_string()
        } else {
            domain
        },
        path: if path.is_empty() {
            "/".to_string()
        } else {
            path
        },
    })
}

async fn with_cookie_manager_cookies<F>(
    wv: &WebviewWindow,
    uri: Option<&'static str>,
    op: F,
) -> Result<Vec<WinForumCookie>, String>
where
    F: FnOnce(&ICoreWebView2CookieManager, Vec<(WinForumCookie, ICoreWebView2Cookie)>) -> Result<Vec<WinForumCookie>, String>
        + Send
        + 'static,
{
    let (tx, rx) = oneshot::channel::<Result<Vec<WinForumCookie>, String>>();
    let tx_cell = std::sync::Arc::new(std::sync::Mutex::new(Some(tx)));
    let op_cell = std::sync::Mutex::new(Some(op));

    wv.with_webview(move |platform_wv| {
        let send_err = |cell: &std::sync::Arc<std::sync::Mutex<Option<oneshot::Sender<Result<Vec<WinForumCookie>, String>>>>>, msg: String| {
            if let Ok(mut g) = cell.lock() {
                if let Some(sender) = g.take() {
                    let _ = sender.send(Err(msg));
                }
            }
        };

        let cookie_manager = unsafe {
            let core = match platform_wv.controller().CoreWebView2() {
                Ok(c) => c,
                Err(e) => {
                    send_err(&tx_cell, format!("获取 CoreWebView2 失败: {e}"));
                    return;
                }
            };
            let wv2: ICoreWebView2_2 = match core.cast() {
                Ok(v) => v,
                Err(e) => {
                    send_err(&tx_cell, format!("转换 ICoreWebView2_2 失败: {e}"));
                    return;
                }
            };
            match wv2.CookieManager() {
                Ok(cm) => cm,
                Err(e) => {
                    send_err(&tx_cell, format!("获取 WebView2 CookieManager 失败: {e}"));
                    return;
                }
            }
        };

        let uri_hstring = uri.map(HSTRING::from);
        let uri_pcwstr = uri_hstring
            .as_ref()
            .map(|h| PCWSTR::from_raw(h.as_ptr()))
            .unwrap_or(PCWSTR::null());

        let cm_for_cb = cookie_manager.clone();
        let tx_for_cb = std::sync::Arc::clone(&tx_cell);
        let op_for_cb = op_cell;

        let handler = GetCookiesCompletedHandler::create(Box::new(move |error_code, list| {
            let outcome: Result<Vec<WinForumCookie>, String> = (|| {
                error_code.map_err(|e| format!("读取 WebView2 Cookie 失败: {e}"))?;
                let mut raw_items = Vec::new();
                if let Some(list) = list {
                    unsafe {
                        let mut count = 0u32;
                        list.Count(&mut count)
                            .map_err(|e| format!("读取 Cookie 数量失败: {e}"))?;
                        raw_items.reserve(count as usize);
                        for idx in 0..count {
                            if let Ok(ck) = list.GetValueAtIndex(idx) {
                                if let Ok(meta) = extract_win32_cookie(&ck) {
                                    raw_items.push((meta, ck));
                                }
                            }
                        }
                    }
                }
                let Some(cb) = op_for_cb.lock().ok().and_then(|mut g| g.take()) else {
                    return Err("WebView2 Cookie 回调已消耗".to_string());
                };
                cb(&cm_for_cb, raw_items)
            })();
            if let Ok(mut g) = tx_for_cb.lock() {
                if let Some(sender) = g.take() {
                    let _ = sender.send(outcome);
                }
            }
            Ok(())
        }));

        let call_res = unsafe { cookie_manager.GetCookies(uri_pcwstr, &handler) };

        if let Err(e) = call_res {
            send_err(&tx_cell, format!("调用 WebView2 GetCookies 失败: {e}"));
        }
    })
    .map_err(|e| format!("调度 WebView2 Cookie 操作失败: {e}"))?;

    tokio::time::timeout(Duration::from_secs(6), rx)
        .await
        .map_err(|_| "WebView2 Cookie 操作超时".to_string())?
        .map_err(|_| "WebView2 Cookie 回调通道已关闭".to_string())?
}

unsafe fn add_host_only_forum_cookie_win32(
    cm: &ICoreWebView2CookieManager,
    name: &str,
    value: &str,
    persistent: bool,
) -> Result<(), String> {
    let ck = cm
        .CreateCookie(
            &HSTRING::from(name),
            &HSTRING::from(value),
            &HSTRING::from("linux.do"),
            &HSTRING::from("/"),
        )
        .map_err(|e| format!("创建 WebView2 Cookie 失败: {e}"))?;
    let _ = ck.SetIsHttpOnly(true);
    let _ = ck.SetIsSecure(true);
    let _ = ck.SetSameSite(COREWEBVIEW2_COOKIE_SAME_SITE_KIND_LAX);
    if persistent {
        let expires = (chrono::Utc::now().timestamp() + 60 * 86_400) as f64;
        let _ = ck.SetExpires(expires);
    }
    cm.AddOrUpdateCookie(&ck)
        .map_err(|e| format!("写入 WebView2 Cookie 失败: {e}"))
}

async fn read_forum_cookies_native(wv: &WebviewWindow) -> Result<Vec<WinForumCookie>, String> {
    with_cookie_manager_cookies(wv, Some("https://linux.do/"), |_cm, items| {
        Ok(items
            .into_iter()
            .map(|(meta, _)| meta)
            .filter(|c| is_forum_host(Some(c.clean_domain())))
            .collect())
    })
    .await
}

pub(crate) async fn clear_connect_cookies_native(wv: &WebviewWindow) -> Result<(), String> {
    // Pass `None` (`PCWSTR::null()`) so WebView2 returns ALL profile cookies, including both
    // `connect.linux.do` host-only cookies AND dot-prefixed `.connect.linux.do` domain cookies.
    with_cookie_manager_cookies(wv, None, |cm, items| {
        for (meta, raw) in items {
            if meta.clean_domain().eq_ignore_ascii_case("connect.linux.do") {
                unsafe {
                    cm.DeleteCookie(&raw)
                        .map_err(|e| format!("清理 Connect 会话失败: {e}"))?;
                }
            }
        }
        Ok(Vec::new())
    })
    .await?;
    Ok(())
}

pub async fn native_call(
    app_opt: Option<&AppHandle>,
    method: &str,
    params: Value,
    timeout_secs: u64,
) -> Result<Value, String> {
    let app = app_opt
        .cloned()
        .ok_or_else(|| "Tauri AppHandle 尚未就绪".to_string())?;

    match method {
        "init" => {
            VERIFY_CANCELLED.store(false, Ordering::SeqCst);
            BRIDGE_CHALLENGE_SEEN.store(false, Ordering::Relaxed);
            POST_CHALLENGE_NAVS.store(0, Ordering::Relaxed);
            register_windows_url_protocols_once();
            let wv = ensure_bridge_window(&app)?;
            purge_storage_auth_js(&wv);
            Ok(json!({}))
        }
        "resetAccountBrowser" => {
            if let Some(browser) = app.get_webview_window(BROWSER_WINDOW_LABEL) {
                browser
                    .destroy()
                    .map_err(|e| format!("关闭旧账号网页失败: {e}"))?;
            }
            let store = ensure_bridge_window(&app)?;
            clear_connect_cookies_native(&store).await?;
            Ok(json!({}))
        }
        "openBrowser" => {
            let raw_url = params.get("url").and_then(|v| v.as_str()).unwrap_or("");
            let parsed: Url = raw_url
                .parse()
                .map_err(|_| "无效的社区链接".to_string())?;
            if parsed.scheme() != "https" || !is_forum_host(parsed.host_str()) {
                return Err("仅允许在内置浏览器打开 linux.do 域名".to_string());
            }
            let dark = params.get("dark").and_then(|v| v.as_bool()).unwrap_or(true);
            open_or_reuse_browser_window(&app, parsed, dark)?;
            Ok(json!({}))
        }
        "show" => {
            let wv = ensure_bridge_window(&app)?;
            VERIFY_CANCELLED.store(false, Ordering::SeqCst);
            let dark = params.get("dark").and_then(|v| v.as_bool()).unwrap_or(true);
            let login = params.get("login").and_then(|v| v.as_bool()).unwrap_or(false);
            let forum_connection = params.get("forumConnection").and_then(|v| v.as_bool()).unwrap_or(false);
            let _ = wv.set_theme(Some(if dark { Theme::Dark } else { Theme::Light }));
            let _ = wv.set_title(if login { "登录 LINUX DO" } else { "安全确认" });
            let _ = wv.set_resizable(true);
            if login || forum_connection {
                let _ = wv.set_min_size(Some(tauri::LogicalSize::new(420.0, 460.0)));
                let _ = wv.set_size(tauri::LogicalSize::new(540.0, 620.0));
            } else {
                // Match macOS unclipped 480x380 verification window with ZERO DOM/CSS tampering on `/challenge`.
                let _ = wv.set_min_size(Some(tauri::LogicalSize::new(420.0, 340.0)));
                let _ = wv.set_size(tauri::LogicalSize::new(480.0, 380.0));
            }
            let _ = wv.unminimize();
            let _ = wv.center();
            let _ = wv.show();
            let _ = wv.set_focus();
            Ok(json!({}))
        }
        "hide" => {
            BRIDGE_CHALLENGE_SEEN.store(false, Ordering::Relaxed);
            POST_CHALLENGE_NAVS.store(0, Ordering::Relaxed);
            if let Some(wv) = app.get_webview_window(BRIDGE_WINDOW_LABEL) {
                wv.hide().map_err(|err| err.to_string())?;
            }
            Ok(json!({}))
        }
        "status" => {
            let cancelled = VERIFY_CANCELLED.load(Ordering::SeqCst);
            let mut ua = cached_bridge_ua()
                .lock()
                .map(|g| g.clone())
                .unwrap_or_default();
            let loading = BRIDGE_LOADING.load(Ordering::Relaxed);
            let origin_404 = BRIDGE_ORIGIN_404.load(Ordering::Relaxed);
            let interactive_required = BRIDGE_INTERACTIVE.load(Ordering::Relaxed);

            // Cache navigator.userAgent once; never force synchronous `document.body.innerText` layout flushes on every poll tick.
            if ua.is_empty() {
                if let Some(wv) = app.get_webview_window(BRIDGE_WINDOW_LABEL) {
                    if let Ok(raw) =
                        eval_single_sync(&wv, "navigator.userAgent || ''".to_string()).await
                    {
                        let trimmed = raw.trim();
                        let parsed_ua: String = serde_json::from_str::<String>(trimmed)
                            .unwrap_or_else(|_| trimmed.trim_matches('"').to_string());
                        if !parsed_ua.is_empty() {
                            if let Ok(mut g) = cached_bridge_ua().lock() {
                                *g = parsed_ua.clone();
                            }
                            ua = parsed_ua;
                        }
                    }
                }
            }
            Ok(json!({
                "cancelled": cancelled,
                "loading": loading,
                "error": "",
                "origin404": origin_404,
                "interactiveRequired": interactive_required,
                "userReloading": false,
                "reloadEpoch": RELOAD_EPOCH.load(Ordering::Relaxed),
                "postChallengeNavs": POST_CHALLENGE_NAVS.load(Ordering::Relaxed),
                "maskVisible": Value::Null,
                "maskMessage": "",
                "processTerminated": false,
                "bridgeUa": ua
            }))
        }
        "setDockBadge" => {
            let label = params.get("label").and_then(|v| v.as_str()).unwrap_or("");
            if let Some(main_win) = app.get_webview_window("main") {
                let title = if label.is_empty() {
                    "Lindo".to_string()
                } else {
                    format!("Lindo ({label})")
                };
                let _ = main_win.set_title(&title);
            }
            Ok(json!({}))
        }
        "navigate" => {
            let wv = ensure_bridge_window(&app)?;
            VERIFY_CANCELLED.store(false, Ordering::SeqCst);
            BRIDGE_LOADING.store(true, Ordering::Relaxed);
            BRIDGE_ORIGIN_404.store(false, Ordering::Relaxed);
            BRIDGE_INTERACTIVE.store(false, Ordering::Relaxed);
            BRIDGE_CHALLENGE_SEEN.store(false, Ordering::Relaxed);
            POST_CHALLENGE_NAVS.store(0, Ordering::Relaxed);
            let raw_url = params.get("url").and_then(|v| v.as_str()).unwrap_or("");
            let parsed: Url = raw_url
                .parse()
                .map_err(|_| "无效的跳转目标".to_string())?;
            let valid = (parsed.scheme() == "https" && is_forum_host(parsed.host_str()))
                || parsed.as_str() == "about:blank";
            if !valid {
                return Err("非法跳转域名".to_string());
            }
            wv.navigate(parsed)
                .map_err(|e| format!("WebView2 导航失败: {e}"))?;
            Ok(json!({}))
        }
        "evaluate" => {
            let wv = ensure_bridge_window(&app)?;
            let script = params.get("script").and_then(|v| v.as_str()).unwrap_or("null");
            let isolated = params
                .get("isolated")
                .and_then(|v| v.as_bool())
                .unwrap_or(false);
            if isolated {
                let slot = format!("__lindo_r_{}", EVAL_SEQ.fetch_add(1, Ordering::Relaxed));
                let sync_or_thenable_js = format!(
                    r#"(() => {{
  try {{
    const val = ({script});
    if (val && (typeof val === 'object' || typeof val === 'function') && typeof val.then === 'function') {{
      window.__lindoAsyncStore = window.__lindoAsyncStore || Object.create(null);
      Promise.resolve(val).then(
        (resolved) => {{
          window.__lindoAsyncStore["{slot}"] = JSON.stringify({{ done: true, ok: true, value: resolved === undefined ? null : resolved }});
        }},
        (err) => {{
          window.__lindoAsyncStore["{slot}"] = JSON.stringify({{ done: true, ok: false, error: String((err && err.message) || err || "Eval error") }});
        }}
      );
      return JSON.stringify({{ pendingPromise: true }});
    }}
    return JSON.stringify({{ ok: true, value: val === undefined ? null : val }});
  }} catch (err) {{
    return JSON.stringify({{ ok: false, error: String((err && err.message) || err || "Eval error") }});
  }}
}})()"#
                );
                let raw = eval_single_sync(&wv, sync_or_thenable_js).await?;
                let trimmed = raw.trim();
                let inner_json_str: String = match serde_json::from_str::<String>(trimmed) {
                    Ok(s) => s,
                    Err(_) => trimmed.to_string(),
                };
                let envelope: Value = serde_json::from_str(&inner_json_str)
                    .map_err(|e| format!("解析 WebView2 返回结果失败: {e}"))?;
                if envelope.get("pendingPromise").and_then(|b| b.as_bool()) == Some(true) {
                    poll_async_slot(&wv, &slot, timeout_secs).await
                } else if envelope.get("ok").and_then(|b| b.as_bool()) == Some(true) {
                    Ok(envelope.get("value").cloned().unwrap_or(Value::Null))
                } else {
                    Err(envelope
                        .get("error")
                        .and_then(|e| e.as_str())
                        .unwrap_or("WebView2 script execution failed")
                        .to_string())
                }
            } else {
                eval_async_promise(&wv, script, timeout_secs).await
            }
        }
        "cookies" => {
            let wv = ensure_bridge_window(&app)?;
            let list = read_forum_cookies_native(&wv).await?;
            let out: Vec<Value> = list
                .into_iter()
                .map(|c| {
                    let host_only = c.host_only();
                    json!({
                        "name": c.name,
                        "value": c.value,
                        "domain": c.domain,
                        "path": c.path,
                        "hostOnly": host_only
                    })
                })
                .collect();
            Ok(json!({ "cookies": out }))
        }
        "setCookies" => {
            let wv = ensure_bridge_window(&app)?;
            let incoming = params
                .get("cookies")
                .and_then(|v| v.as_array())
                .cloned()
                .unwrap_or_default();

            // Site-owned Cloudflare cookies remain 100% managed by WebView2's native store; never delete or synthesize them.
            let target_pairs: Vec<(String, String)> = incoming
                .iter()
                .filter_map(|i| {
                    let name = i.get("name")?.as_str()?;
                    let val = i.get("value")?.as_str()?;
                    if val.is_empty() || !matches!(name, "_t" | "_forum_session") {
                        None
                    } else {
                        Some((name.to_string(), val.to_string()))
                    }
                })
                .collect();

            let target_names: std::collections::HashSet<String> =
                target_pairs.iter().map(|(n, _)| n.clone()).collect();
            if target_names.is_empty() {
                return Ok(json!({}));
            }

            // Enumerate all profile cookies (`None`) so both host-only `linux.do` and dot-prefixed
            // `.linux.do` variants across any path are cleanly deleted before writing fresh host-only cookies.
            with_cookie_manager_cookies(&wv, None, move |cm, items| {
                for (meta, raw) in items {
                    if meta.clean_domain().eq_ignore_ascii_case("linux.do")
                        && target_names.contains(&meta.name)
                    {
                        unsafe {
                            let _ = cm.DeleteCookie(&raw);
                        }
                    }
                }
                for (name, val) in target_pairs {
                    let persistent = name == "_t";
                    unsafe {
                        if let Err(err) = add_host_only_forum_cookie_win32(cm, &name, &val, persistent) {
                            log::warn!("[win_webview_bridge] setCookies failed for {name}: {err}");
                            return Err(err);
                        }
                    }
                }
                Ok(Vec::new())
            })
            .await?;
            Ok(json!({}))
        }
        "sweepAuthCookies" => {
            let wv = ensure_bridge_window(&app)?;
            let mode = params
                .get("mode")
                .and_then(|v| v.as_str())
                .unwrap_or("dedupe")
                .to_string();
            if mode == "clear" {
                purge_storage_auth_js(&wv);
            }
            let preferred_t = params
                .get("preferredT")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string();

            if mode == "clear" {
                with_cookie_manager_cookies(&wv, None, move |cm, items| {
                    for (meta, raw) in items {
                        if is_forum_host(Some(meta.clean_domain()))
                            && matches!(
                                meta.name.as_str(),
                                "_t" | "_forum_session" | "authentication_data" | "_rt"
                            )
                        {
                            unsafe {
                                let _ = cm.DeleteCookie(&raw);
                            }
                        }
                    }
                    Ok(Vec::new())
                })
                .await?;
                return Ok(json!({ "cleared": true }));
            }

            // Strictly deduplicate Discourse `_t` / `_forum_session` when needed (including dot-prefixed `.linux.do`
            // and any non-root paths); never touch `cf_clearance`!
            let swept_marker = with_cookie_manager_cookies(
                &wv,
                None,
                move |cm, items| {
                    let mut t_variants = Vec::new();
                    let mut fs_variants = Vec::new();
                    for (meta, raw) in items {
                        if !meta.clean_domain().eq_ignore_ascii_case("linux.do") {
                            continue;
                        }
                        if meta.name == "_t" && !meta.value.is_empty() {
                            t_variants.push((meta, raw));
                        } else if meta.name == "_forum_session" && !meta.value.is_empty() {
                            fs_variants.push((meta, raw));
                        }
                    }

                    let t_needs =
                        t_variants.len() > 1 || t_variants.iter().any(|(m, _)| !m.host_only());
                    let fs_needs =
                        fs_variants.len() > 1 || fs_variants.iter().any(|(m, _)| !m.host_only());

                    if !t_needs && !fs_needs {
                        return Ok(Vec::new());
                    }

                    let winner_t = if t_needs {
                        t_variants
                            .iter()
                            .find(|(m, _)| !preferred_t.is_empty() && m.value == preferred_t)
                            .or_else(|| t_variants.iter().rev().find(|(m, _)| m.host_only()))
                            .or_else(|| t_variants.last())
                            .map(|(m, _)| m.value.clone())
                    } else {
                        None
                    };

                    let winner_fs = if fs_needs {
                        fs_variants
                            .iter()
                            .rev()
                            .find(|(m, _)| m.host_only())
                            .or_else(|| fs_variants.last())
                            .map(|(m, _)| m.value.clone())
                    } else {
                        None
                    };

                    if t_needs {
                        for (_, raw) in t_variants {
                            unsafe {
                                let _ = cm.DeleteCookie(&raw);
                            }
                        }
                    }
                    if fs_needs {
                        for (_, raw) in fs_variants {
                            unsafe {
                                let _ = cm.DeleteCookie(&raw);
                            }
                        }
                    }
                    if let Some(wt) = winner_t {
                        unsafe {
                            if let Err(err) = add_host_only_forum_cookie_win32(cm, "_t", &wt, true) {
                                log::warn!("[win_webview_bridge] sweepAuthCookies failed restoring _t: {err}");
                                return Err(err);
                            }
                        }
                    }
                    if let Some(wfs) = winner_fs {
                        unsafe {
                            if let Err(err) =
                                add_host_only_forum_cookie_win32(cm, "_forum_session", &wfs, false)
                            {
                                log::warn!(
                                    "[win_webview_bridge] sweepAuthCookies failed restoring _forum_session: {err}"
                                );
                                return Err(err);
                            }
                        }
                    }
                    Ok(vec![WinForumCookie {
                        name: "swept".to_string(),
                        value: "1".to_string(),
                        domain: "linux.do".to_string(),
                        path: "/".to_string(),
                    }])
                },
            )
            .await?;
            Ok(json!({ "swept": !swept_marker.is_empty() }))
        }
        "clearCookies" | "deleteCookie" => {
            let wv = ensure_bridge_window(&app)?;
            let is_clear_all = method == "clearCookies";
            let target_name = params
                .get("name")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string();

            // Enumerate all profile cookies (`None`) and filter by `is_forum_host` so dot-prefixed
            // `.linux.do`, `.connect.linux.do`, `connect.linux.do`, and non-root paths are all deleted cleanly.
            with_cookie_manager_cookies(&wv, None, move |cm, items| {
                for (meta, raw) in items {
                    if is_forum_host(Some(meta.clean_domain()))
                        && (is_clear_all || meta.name == target_name)
                    {
                        unsafe {
                            let _ = cm.DeleteCookie(&raw);
                        }
                    }
                }
                Ok(Vec::new())
            })
            .await?;
            Ok(json!({}))
        }
        "setVerifyMask" => {
            // Never inject overlay DOM nodes into Cloudflare `/challenge` documents on Windows WebView2:
            // keep the Turnstile document 100% authentic and untouched.
            Ok(json!({}))
        }
        _ => Err(format!("Unsupported bridge command: {method}")),
    }
}
