//! A window for a single game on Windows, or for logging in. The main program starts one of these for each of them, and talks to it by way of
//! `link`. The first message tells what it's for.

#![cfg_attr(windows, windows_subsystem = "windows")]

#[cfg(windows)]
mod app;
#[cfg(windows)]
mod crash;
#[cfg(windows)]
mod keys;
#[cfg(windows)]
mod link;
#[cfg(windows)]
mod login;
#[cfg(windows)]
mod mark;
#[cfg(windows)]
mod page;
#[cfg(windows)]
mod password;
#[cfg(windows)]
mod play;
#[cfg(windows)]
mod shop;
#[cfg(windows)]
mod sight;

/// Has windows show the icon that `build.rs` puts into the program.
#[cfg(windows)]
fn with_icon(attributes: winit::window::WindowAttributes) -> winit::window::WindowAttributes {
    use winit::platform::windows::{IconExtWindows, WindowAttributesExtWindows};

    let icon = winit::window::Icon::from_resource(1, None).ok();
    attributes.with_window_icon(icon.clone()).with_taskbar_icon(icon)
}

#[cfg(windows)]
fn main() {
    use link::Input;

    struct Logger;

    /// The main program keeps what comes from there.
    impl log::Log for Logger {
        fn enabled(&self, metadata: &log::Metadata<'_>) -> bool {
            // That one has a line for everything that is still there at the end
            metadata.level() <= log::Level::Warn && !metadata.target().starts_with("gpu_allocator")
        }

        fn log(&self, record: &log::Record<'_>) {
            if self.enabled(record.metadata()) {
                // SAFETY: This only reads the system clock. The detailed log uses local time too.
                let t = unsafe { windows::Win32::System::SystemInformation::GetLocalTime() };
                eprintln!(
                    "{:04}-{:02}-{:02} {:02}:{:02}:{:02}.{:03} pid={} {} {}: {}",
                    t.wYear, t.wMonth, t.wDay, t.wHour, t.wMinute, t.wSecond, t.wMilliseconds,
                    std::process::id(), record.level(), record.target(), record.args()
                );
            }
        }

        fn flush(&self) {}
    }

    let _ = log::set_logger(&Logger);
    log::set_max_level(log::LevelFilter::Warn);
    game::set_up();
    crash::watch();
    let Some(Input::Message(task)) = link::read() else { return explain() };
    match task["type"].as_str() {
        Some("play") => play::run(&task),
        Some("log in") => login::run(&task),
        _ => check_selectors(&task),
    }
}

/// Somebody has opened this program by itself.
#[cfg(windows)]
fn explain() {
    use windows::Win32::UI::WindowsAndMessaging::{MB_ICONINFORMATION, MessageBoxW};
    use windows::core::w;

    // SAFETY: This only shows two texts.
    unsafe { MessageBoxW(None, w!("请打开“红警多开.exe”，游戏窗口由它来打开。"), w!("红警多开"), MB_ICONINFORMATION) };
}

/// Tells for each selector whether there's anything wrong with it. This doesn't need a game.
#[cfg(windows)]
fn check_selectors(first: &serde_json::Value) {
    let check = |message: &serde_json::Value| {
        let rest = message["selector"].as_str().and_then(game::selector_error);
        link::send(serde_json::json!({ "type": "answer", "id": message["id"], "answer": rest }));
    };
    check(first);
    while let Some(link::Input::Message(message)) = link::read() {
        check(&message);
    }
}

#[cfg(not(windows))]
fn main() {}
