//! Calls from the game, which go to its window or on to the main program.

use crate::link;
use crate::play::Event;
use game::App;
use game::ruffle_core::backend::navigator::{NavigationMethod, Request};
use game::ruffle_core::backend::ui::MouseCursor;
use serde_json::json;
use std::sync::{Arc, Mutex, mpsc};
use std::time::Duration;
use windows::Win32::Foundation::FILETIME;
use windows::Win32::System::ProcessStatus::{GetProcessMemoryInfo, PROCESS_MEMORY_COUNTERS, PROCESS_MEMORY_COUNTERS_EX};
use windows::Win32::System::Threading::{GetCurrentProcess, GetCurrentThread, GetProcessHandleCount, GetProcessTimes, GetThreadTimes};
use winit::event_loop::EventLoopProxy;

/// How long the game waits for its page.
const PAGE_TIMEOUT: Duration = Duration::from_secs(10);

pub struct WindowApp {
    /// Which one of the games it is that have been in the window. Nothing about an earlier one may get to the current one.
    pub game: u32,
    pub proxy: EventLoopProxy<Event>,

    /// What the browser has for the server that the page is from.
    pub cookies: Arc<Mutex<String>>,
    pub origin: String,
}

impl WindowApp {
    fn send(&self, event: Event) {
        let _ = self.proxy.send_event(event);
    }
}

/// The numbers of downloads are only different within a game, so that of the game becomes a part of them.
pub fn download_id(game: u32, id: i64) -> i64 {
    i64::from(game) << 32 | id
}

/// Returns the numbers of the game and the download.
pub fn split_download_id(id: i64) -> (u32, i64) {
    ((id >> 32) as u32, id & 0xFFFF_FFFF)
}

impl App for WindowApp {
    fn on_ended(&self, error: Option<&str>) {
        self.send(Event::Ended(self.game, error.map(Into::into)));
    }

    fn note(&self, event: &str) {
        link::send(json!({ "type": "note", "text": event }));
    }

    /// Called on the game thread, once a second and only while recording. CPU counters are in microseconds.
    fn on_details(&self, text: &str) {
        let mut memory = PROCESS_MEMORY_COUNTERS_EX::default();
        let mut handles = 0;
        let ticks = |time: FILETIME| (u64::from(time.dwHighDateTime) << 32) | u64::from(time.dwLowDateTime);
        let cpu = |thread: bool| {
            let [mut start, mut end, mut kernel, mut user] = [FILETIME::default(); 4];
            // SAFETY: The handles refer to this process and the calling thread. Only the four times are written.
            unsafe {
                if thread {
                    GetThreadTimes(GetCurrentThread(), &mut start, &mut end, &mut kernel, &mut user)
                } else {
                    GetProcessTimes(GetCurrentProcess(), &mut start, &mut end, &mut kernel, &mut user)
                }
            }
            .ok().map(|_| (ticks(kernel) + ticks(user)) / 10)
        };
        // SAFETY: PROCESS_MEMORY_COUNTERS_EX starts with the fields of PROCESS_MEMORY_COUNTERS.
        unsafe {
            let size = size_of::<PROCESS_MEMORY_COUNTERS_EX>() as u32;
            let _ = GetProcessMemoryInfo(GetCurrentProcess(), (&raw mut memory).cast::<PROCESS_MEMORY_COUNTERS>(), size);
            let _ = GetProcessHandleCount(GetCurrentProcess(), &mut handles);
        }
        link::send(json!({
            "type": "details", "text": text, "cpu": cpu(false), "gameCpu": cpu(true), "handles": handles,
            "memory": memory.PrivateUsage, "rss": memory.WorkingSetSize, "peakRss": memory.PeakWorkingSetSize,
        }));
    }

    fn on_connection_change(&self, connected: bool) {
        link::send(json!({ "type": "connection", "connected": connected }));
    }

    fn on_answer(&self, id: i64, answer: Option<&str>) {
        link::send(json!({ "type": "answer", "id": id, "answer": answer }));
    }

    fn set_typing(&self, is_typing: bool) {
        self.send(Event::Typing(is_typing));
    }

    fn restart_typing(&self) {
        self.send(Event::RestartTyping);
    }

    fn set_cursor(&self, cursor: MouseCursor) {
        self.send(Event::Cursor(cursor));
    }

    fn set_clipboard(&self, text: &str) {
        if let Err(e) = arboard::Clipboard::new().and_then(|mut clipboard| clipboard.set_text(text)) {
            log::warn!("Can't copy: {e}");
        }
    }

    fn clipboard(&self) -> Option<String> {
        arboard::Clipboard::new().and_then(|mut clipboard| clipboard.get_text()).ok()
    }

    /// Flash Player treats the function as code, too, so it isn't always just a name.
    fn call_page(&self, function: &str, args: &str) -> Option<String> {
        let (sender, result) = mpsc::sync_channel(1);
        let script = format!("(() => {{ try {{ return ({function})(...{args}) }} catch (e) {{ console.warn(e); return null }} }})()");
        self.send(Event::Evaluate(script, Some(sender)));
        let result = result.recv_timeout(PAGE_TIMEOUT);
        if result.is_err() {
            self.note("the page takes too long to answer");
        }
        result.ok()
    }

    fn on_callback_available(&self, name: &str) {
        self.send(Event::Callback(name.into()));
    }

    /// The browser opens new windows on its own, along with the login that it has.
    fn navigate(&self, url: &str, target: &str, body: Option<&str>) {
        if let Some(script) = url.strip_prefix("javascript:") {
            let script = percent_decode(script);
            return self.send(Event::Evaluate(script, None));
        }
        let script = format!("({OPEN})({}, {}, {})", json!(url), json!(target), json!(body));
        self.send(Event::Evaluate(script, None));
    }

    /// The main program does it, since it also has the files that are there already.
    fn fetch(&self, id: i64, url: &str, request: &Request) -> bool {
        let method = match request.method() {
            NavigationMethod::Get => "GET",
            NavigationMethod::Post => "POST",
        };
        let headers: Vec<_> = request.headers().iter().flat_map(|(name, value)| [name, value]).collect();
        let is_own = url.strip_prefix(&self.origin).is_some_and(|rest| rest.is_empty() || rest.starts_with('/'));
        let cookies = is_own.then(|| self.cookies.lock().unwrap().clone()).filter(|cookies| !cookies.is_empty());
        let (body, content_type) = request.body().as_ref().map(|(body, content_type)| (body, content_type)).unzip();
        link::send(json!({
            "type": "fetch", "id": download_id(self.game, id), "url": url, "method": method, "headers": headers, "cookies": cookies,
            "body": body, "contentType": content_type,
        }));
        true
    }
}

/// Opens an address, with the variables in the body if there are any.
const OPEN: &str = r#"(url, target, body) => {
  if (body === null) {
    if (["_self", "_top", "_parent"].includes(target)) location.href = url; else window.open(url, target || "_blank");
    return;
  }
  const form = document.createElement("form");
  Object.assign(form, { method: "post", action: url, target: target || "_blank" });
  for (const [name, value] of new URLSearchParams(body)) {
    form.append(Object.assign(document.createElement("input"), { type: "hidden", name, value }));
  }
  document.body.append(form);
  form.submit();
  form.remove();
}"#;

fn percent_decode(text: &str) -> String {
    let mut bytes = Vec::with_capacity(text.len());
    let mut rest = text.as_bytes();
    while let Some((&first, tail)) = rest.split_first() {
        let code = tail.get(..2).filter(|_| first == b'%').and_then(|code| std::str::from_utf8(code).ok());
        match code.and_then(|code| u8::from_str_radix(code, 16).ok()) {
            Some(byte) => {
                bytes.push(byte);
                rest = &tail[2..];
            }
            None => {
                bytes.push(first);
                rest = tail;
            }
        }
    }
    String::from_utf8_lossy(&bytes).into_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn scripts_in_addresses_are_decoded() {
        assert_eq!(percent_decode("alert(%22a%20b%22)"), "alert(\"a b\")");
        assert_eq!(percent_decode("%E4%B8%80%"), "一%");
        assert_eq!(percent_decode("100%zz%4"), "100%zz%4");
    }

    #[test]
    fn downloads_belong_to_a_game() {
        for (game, id) in [(1, 1), (7, 0xFFFF_FFFF), (0, 5)] {
            assert_eq!(split_download_id(download_id(game, id)), (game, id));
        }
    }
}
