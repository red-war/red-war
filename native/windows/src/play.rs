//! The window that shows a game, along with the page that the game belongs to. The page stays open, because the two of them call each other's
//! functions. It only takes the place of the game while it has something of its own to show, such as the list of servers.

use crate::app::{WindowApp, split_download_id};
use crate::link::{self, Input};
use crate::mark::Mark;
use crate::{keys, page::Page, shop::Shop, sight, with_icon};
use game::ruffle_core::backend::ui::MouseCursor;
use game::ruffle_core::events::{ImeEvent, MouseButton, PlayerEvent};
use game::ruffle_core::external::Value as FlashValue;
use game::{Fetched, Host, Message, Movie, Question};
use serde_json::{Value, json};
use std::path::PathBuf;
use std::sync::mpsc::SyncSender;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use std::{process, thread};
use url::form_urlencoded;
use windows::Win32::Foundation::HWND;
use windows::Win32::System::ProcessStatus::{GetProcessMemoryInfo, PROCESS_MEMORY_COUNTERS, PROCESS_MEMORY_COUNTERS_EX};
use windows::Win32::System::Threading::GetCurrentProcess;
use windows::Win32::UI::WindowsAndMessaging::{SW_HIDE, SW_RESTORE, SW_SHOW, SW_SHOWMINNOACTIVE, ShowWindow};
use winit::application::ApplicationHandler;
use winit::dpi::{LogicalSize, PhysicalPosition, PhysicalSize};
use winit::event::{ElementState, Ime, KeyEvent, Modifiers, MouseButton as WindowButton, MouseScrollDelta, WindowEvent};
use winit::event_loop::{ActiveEventLoop, ControlFlow, EventLoop, EventLoopProxy};
use winit::raw_window_handle::{HasWindowHandle, RawWindowHandle};
use winit::window::{CursorIcon, Window, WindowId};
use wry::{MemoryUsageLevel, PageLoadEvent, WebViewExtWindows};

/// The main program doesn't have to know more often than this where the mouse is.
const RECORDING_INTERVAL: Duration = Duration::from_millis(8);
const INSPECTION_INTERVAL: Duration = Duration::from_millis(80);

/// How often to find out what the player can see of the window.
const LOOK_INTERVAL: Duration = Duration::from_millis(500);

/// How long the game can take to save its data when the window is closed.
const MAX_END_TIME: Duration = Duration::from_secs(4);
const STATS_INTERVAL: Duration = Duration::from_secs(2);

/// How many pixels a line is, for touchpads.
const LINE_HEIGHT: f64 = 40.0;

pub enum Event {
    /// Something from the main program that is about the window.
    Message(Value),

    /// The main program has ended.
    Close,

    /// Something from the script in the page, see `game.js`.
    Page(Value),
    PageStarted,
    PageLoaded,

    /// The player is done in the window for paying.
    ShopClosed,

    /// Something that the game wants to have done in the page. The sender gets the result, as JSON.
    Evaluate(String, Option<SyncSender<String>>),

    /// The page can call the game by this name.
    Callback(String),
    Typing(bool),
    RestartTyping,
    Cursor(MouseCursor),

    /// The game with this number is over, maybe because of an error.
    Ended(u32, Option<String>),
}

/// The game that runs, along with its number. The thread that hears from the main program has to know it as well.
type Current = Arc<Mutex<Option<(u32, Arc<Host>)>>>;

/// Which games can be heard.
#[derive(Clone, Copy, PartialEq)]
enum Sound {
    Always,
    WhileFocused,
    Never,
}

#[derive(Clone, PartialEq)]
struct Settings {
    sound: Sound,

    /// Whether to show what moves on its way from one frame to the next, in the window that the player looks at.
    is_smooth: bool,
    scale: f64,

    /// The width and height of the room below the game.
    footer: (f64, f64),

    /// Whether the taskbar doesn't have the window while it's minimized. The main program has an icon for getting it back then.
    goes_to_tray: bool,
}

impl Settings {
    fn read(message: &Value) -> Self {
        Self {
            sound: match message["sound"].as_str() {
                Some("always") => Sound::Always,
                Some("never") => Sound::Never,
                _ => Sound::WhileFocused,
            },
            is_smooth: message["smooth"].as_bool().unwrap_or(true),
            scale: message["scale"].as_f64().unwrap_or(1.0),
            footer: (message["footer"][0].as_f64().unwrap_or_default(), message["footer"][1].as_f64().unwrap_or_default()),
            goes_to_tray: message["tray"].as_bool().unwrap_or_default(),
        }
    }
}

struct Play {
    task: Value,
    settings: Settings,
    proxy: EventLoopProxy<Event>,
    current: Current,

    /// How many games there have been in the window, and the one that starts once the last one has ended.
    count: u32,
    next: Option<Value>,
    cookies: Arc<Mutex<String>>,

    /// The functions of the game that its page can call.
    callbacks: Vec<String>,

    // These go before the window that they are in, or that they belong to.
    shop: Option<Shop>,
    mark: Option<Mark>,
    page: Option<Page>,
    window: Option<Window>,

    /// Whether the page is in front of the game.
    is_covered: bool,
    is_focused: bool,

    /// Whether this is the game that the player has used last. They can go on watching it while they use another program.
    is_watched: bool,
    is_in_sight: bool,
    looked_at: Instant,
    is_minimized: bool,
    is_closing: bool,

    /// A flow runs. What the player does would get in its way, so the game doesn't get to know about it.
    is_working: bool,
    /// Unlike a flow, repeated clicks must use the same layout as the recorded points.
    is_clicking: bool,

    /// The main program gets to know what the player does before the game does.
    is_recording: bool,
    is_inspecting: bool,
    is_detailed: bool,
    is_typing: bool,
    is_down: bool,

    /// Where the mouse is, and whether the main program doesn't know that yet while it's recording.
    mouse: [f64; 2],
    has_moved: bool,
    moved_at: Instant,
    modifiers: Modifiers,

    /// What the game was last told about how it's shown: whether it can be seen, how loud and how smooth it is, and its scale.
    shown: Option<(bool, f32, bool, f64)>,
}

pub fn run(task: &Value) {
    game::prefer_graphics(task["graphics"].as_str().unwrap_or_default());
    let events = EventLoop::with_user_event().build().expect("this is the main thread");
    let proxy = events.create_proxy();
    let current = Current::default();
    let (reader, reader_current) = (proxy.clone(), current.clone());
    thread::spawn(move || listen(&reader_current, &reader));
    let stats_current = current.clone();
    thread::spawn(move || send_stats(&stats_current));
    let mut play = Play {
        settings: Settings::read(&task["settings"]),
        task: task.clone(),
        proxy,
        current,
        count: 0,
        next: None,
        cookies: Default::default(),
        callbacks: Vec::new(),
        shop: None,
        mark: None,
        page: None,
        window: None,
        is_covered: false,
        is_focused: false,
        is_watched: task["watched"].as_bool().unwrap_or_default(),
        is_in_sight: true,
        looked_at: Instant::now(),
        is_minimized: false,
        is_closing: false,
        is_working: false,
        is_clicking: false,
        is_recording: false,
        is_inspecting: false,
        is_detailed: false,
        is_typing: false,
        is_down: false,
        mouse: [0.0; 2],
        has_moved: false,
        moved_at: Instant::now(),
        modifiers: Default::default(),
        shown: None,
    };
    let _ = events.run_app(&mut play);
}

/// Passes on what the main program says. The game gets most of it directly, so that it doesn't depend on the window.
fn listen(current: &Current, proxy: &EventLoopProxy<Event>) {
    let host = || current.lock().unwrap().as_ref().map(|(_, host)| host.clone());
    // What an earlier game had asked for isn't of any use for this one
    let downloader = |id: i64| {
        let (game, id) = split_download_id(id);
        let current = current.lock().unwrap();
        current.as_ref().filter(|(number, _)| *number == game).map(|(_, host)| (host.clone(), id))
    };
    while let Some(input) = link::read() {
        let message = match input {
            Input::Data(id, data) => {
                if let Some((host, id)) = downloader(id) {
                    host.on_fetched(id, Fetched::Data(data));
                }
                continue;
            }
            Input::Message(message) => message,
        };
        let id = message["id"].as_i64().unwrap_or_default();
        let text = |key: &str| message[key].as_str().unwrap_or_default().to_owned();
        let number = |key: &str| message[key].as_f64().unwrap_or_default();
        match message["type"].as_str().unwrap_or_default() {
            "response" => {
                let event = Fetched::Response {
                    status: number("status") as u16,
                    url: text("url"),
                    content_type: message["contentType"].as_str().map(Into::into),
                    length: message["length"].as_u64(),
                    redirected: message["redirected"].as_bool().unwrap_or_default(),
                };
                if let Some((host, id)) = downloader(id) {
                    host.on_fetched(id, event);
                }
            }
            "fetched" => {
                if let Some((host, id)) = downloader(id) {
                    if let Some(error) = message["error"].as_str() {
                        host.on_fetched(id, Fetched::Failed(error.into()));
                    }
                    host.end_fetch(id);
                }
            }
            "ask" => {
                let question = match message["what"].as_str().unwrap_or_default() {
                    "at" => Question::At(number("x"), number("y")),
                    "record" => Question::Record(number("x"), number("y")),
                    "find" => Question::Find(text("selector"), text("keys")),
                    "outline" => Question::Outline(text("selector"), number("depth") as u32),
                    "click" => Question::Click(text("selector")),
                    "press" => Question::Press(text("selector")),
                    "tap" => {
                        let pixel = |key: &str| message[key].as_u64().and_then(|n| u32::try_from(n).ok()).unwrap_or(u32::MAX);
                        Question::Tap { x: pixel("x"), y: pixel("y"), width: pixel("width"), height: pixel("height") }
                    }
                    "hurry" => {
                        let texts = message["texts"].as_array().into_iter().flatten();
                        Question::Hurry(texts.filter_map(|text| text.as_str().map(Into::into)).collect())
                    }
                    _ => Question::Fill(text("selector"), text("text")),
                };
                match host() {
                    Some(host) => host.ask(id, question),
                    None => link::send(json!({ "type": "answer", "id": id, "answer": null })),
                }
            }
            "cancel" => {
                if let Some(host) = host() {
                    host.cancel_clicks(id);
                }
            }
            "mouse" => {
                let (x, y, button) = (number("x"), number("y"), MouseButton::Left);
                let event = match message["action"].as_str().unwrap_or_default() {
                    "move" => PlayerEvent::MouseMove { x, y },
                    "down" => PlayerEvent::MouseDown { x, y, button, index: None },
                    "up" => PlayerEvent::MouseUp { x, y, button },
                    _ => PlayerEvent::MouseLeave,
                };
                if let Some(host) = host() {
                    host.send(Message::Event(event));
                }
            }
            _ => {
                let _ = proxy.send_event(Event::Message(message));
            }
        }
    }
    let _ = proxy.send_event(Event::Close);
}

fn send_stats(current: &Current) {
    loop {
        thread::sleep(STATS_INTERVAL);
        let Some((_, host)) = current.lock().unwrap().clone() else { continue };
        let mut memory = PROCESS_MEMORY_COUNTERS_EX::default();
        let size = size_of::<PROCESS_MEMORY_COUNTERS_EX>() as u32;
        // SAFETY: The call only fills in the figures, which begin like those of the usual kind.
        let _ = unsafe { GetProcessMemoryInfo(GetCurrentProcess(), (&raw mut memory).cast::<PROCESS_MEMORY_COUNTERS>(), size) };
        link::send(json!({ "type": "stats", "values": host.stats.values(), "memory": memory.PrivateUsage }));
    }
}

/// Fonts with Chinese characters, regular and bold. Those without serifs come first.
fn find_fonts() -> [Vec<(PathBuf, u32)>; 2] {
    let folder = PathBuf::from(std::env::var_os("SystemRoot").unwrap_or_else(|| "C:\\Windows".into())).join("Fonts");
    let regular = ["msyh.ttc", "msyh.ttf", "simhei.ttf", "Deng.ttf", "simsun.ttc"];
    let bold = ["msyhbd.ttc", "msyhbd.ttf", "simhei.ttf", "Dengb.ttf", "simsun.ttc"];
    [regular, bold]
        .map(|names| names.map(|name| folder.join(name)).into_iter().filter(|path| path.exists()).map(|path| (path, 0)).collect())
}

impl Play {
    fn text(&self, key: &str) -> &str {
        self.task[key].as_str().unwrap_or_default()
    }

    fn host(&self) -> Option<Arc<Host>> {
        self.current.lock().unwrap().as_ref().map(|(_, host)| host.clone())
    }

    fn send(&self, message: Message) {
        if let Some(host) = self.host() {
            host.send(message);
        }
    }

    fn open(&mut self, events: &ActiveEventLoop) -> Result<(), String> {
        let place = &self.task["place"];
        let number = |i: usize| place[i].as_i64().map(|number| number as i32);
        let is_active = self.task["active"].as_bool().unwrap_or(true);
        let mut attributes = with_icon(Window::default_attributes())
            .with_title(self.text("title"))
            .with_active(is_active)
            .with_min_inner_size(LogicalSize::new(400, 300))
            .with_inner_size(LogicalSize::new(950, 730));
        if let (Some(x), Some(y), Some(width), Some(height)) = (number(0), number(1), number(2), number(3)) {
            attributes = attributes.with_inner_size(PhysicalSize::new(width, height));
            // It could have been on a screen that isn't there any more
            let is_visible = events.available_monitors().any(|monitor| {
                let (corner, size) = (monitor.position(), monitor.size());
                let is_within = |place: i32, start: i32, length: u32| place > start - 100 && place < start + length as i32 - 100;
                is_within(x + width / 2, corner.x, size.width) && is_within(y, corner.y, size.height)
            });
            if is_visible {
                attributes = attributes.with_position(PhysicalPosition::new(x, y));
            }
        }
        let window = events.create_window(attributes).map_err(|e| e.to_string())?;

        let script = format!(
            "window.nativeGame = {{ postMessage: (text) => window.ipc.postMessage(text) }};\n{}",
            self.text("script"),
        );
        let (messages, loads) = (self.proxy.clone(), self.proxy.clone());
        let page = Page::open(&window, self.text("folder").as_ref(), self.text("url"), |builder| {
            builder
                // That would activate the window
                .with_focused(is_active)
                .with_initialization_script_for_main_only(script, true)
                .with_ipc_handler(move |request| {
                    if let Ok(message) = serde_json::from_str(request.body()) {
                        let _ = messages.send_event(Event::Page(message));
                    }
                })
                .with_on_page_load_handler(move |event, _| {
                    let _ = loads.send_event(match event {
                        PageLoadEvent::Started => Event::PageStarted,
                        PageLoadEvent::Finished => Event::PageLoaded,
                    });
                })
        });
        self.page = Some(page.map_err(|e| e.to_string())?);
        self.window = Some(window);
        Ok(())
    }

    fn handle(&self) -> Option<isize> {
        match self.window.as_ref()?.window_handle().ok()?.as_raw() {
            RawWindowHandle::Win32(handle) => Some(handle.hwnd.get()),
            _ => None,
        }
    }

    /// The page has a game now.
    fn start(&mut self, movie: Value) {
        if self.host().is_some() {
            // There can only be one of them at a time that draws on the window
            self.next = Some(movie);
            return self.stop();
        }
        let (Some(page), Some(handle)) = (&self.page, self.handle()) else { return };
        let text = |key: &str| movie[key].as_str().unwrap_or_default().to_owned();
        let Ok(address) = text("page").parse::<url::Url>() else { return };
        let cookies = page.view.cookies_for_url(address.as_str()).unwrap_or_default();
        let cookies: Vec<_> = cookies.iter().map(|cookie| format!("{}={}", cookie.name(), cookie.value())).collect();
        *self.cookies.lock().unwrap() = cookies.join("; ");

        self.count += 1;
        let app = WindowApp {
            game: self.count,
            proxy: self.proxy.clone(),
            cookies: self.cookies.clone(),
            origin: address.origin().ascii_serialization(),
        };
        let [regular_fonts, bold_fonts] = find_fonts();
        let variables = text("variables");
        let content = Movie {
            url: text("url"),
            parameters: form_urlencoded::parse(variables.as_bytes()).into_owned().collect(),
            id: text("name"),
            page: address,
            width: movie["width"].as_f64().unwrap_or(950.0),
            height: movie["height"].as_f64().unwrap_or(730.0),
            storage: self.text("storage").into(),
            regular_fonts,
            bold_fonts,
        };
        let host = match game::start(app, content, self.text("data").as_ref()) {
            Ok(host) => host,
            Err(e) => return link::send(json!({ "type": "ended", "error": e.to_string() })),
        };
        let scenes = self.task["scenes"].as_array().into_iter().flatten().filter_map(|scene| scene.as_str().map(Into::into));
        host.send(Message::Zoomable(scenes.collect(), self.text("menus").into()));
        host.send(Message::Footer(self.settings.footer.0, self.settings.footer.1));
        *self.current.lock().unwrap() = Some((self.count, host.clone()));
        self.is_covered = false;
        self.shown = None;
        self.update();
        let handle = handle.try_into().expect("a window always has a handle");
        host.send(Message::Working(self.is_working));
        if self.is_detailed {
            host.send(Message::Details(true));
        }
        host.set_window(Some(game::Window(handle)));
        link::send(json!({ "type": "start", "variables": variables }));
        self.send_size();
        self.show_page(false);
        self.report_cover();
    }

    /// Has the game save its data and end.
    fn stop(&mut self) {
        self.callbacks.clear();
        let host = self.current.lock().unwrap().as_ref().map(|(_, host)| host.clone());
        if let Some(host) = host {
            host.set_window(None);
            host.send(Message::Quit);
        }
    }

    fn close(&mut self, events: &ActiveEventLoop) {
        if self.host().is_none() || self.is_closing {
            return events.exit();
        }
        self.is_closing = true;
        self.shop = None;
        if let Some(window) = &self.window {
            window.set_visible(false);
        }
        self.stop();
        thread::spawn(|| {
            thread::sleep(MAX_END_TIME);
            process::exit(0);
        });
    }

    fn on_ended(&mut self, events: &ActiveEventLoop, error: Option<String>) {
        *self.current.lock().unwrap() = None;
        if self.is_closing {
            return events.exit();
        }
        if error.is_some() {
            // It could still hold on to the window, so there can't be another one here
            link::send(json!({ "type": "ended", "error": error }));
            thread::sleep(Duration::from_millis(100));
            process::exit(1);
        }
        link::send(json!({ "type": "ended", "error": null }));
        if let Some(movie) = self.next.take() {
            self.start(movie);
        }
    }

    /// Either the page or the game is in front.
    fn show_page(&self, is_shown: bool) {
        let Some(page) = &self.page else { return };
        // The browser isn't told that the page can't be seen, since it would hardly run its scripts then
        // SAFETY: The window belongs to the page.
        let _ = unsafe { ShowWindow(page.view.hwnd(), if is_shown { SW_SHOW } else { SW_HIDE }) };
        let _ = page.view.set_memory_usage_level(if is_shown { MemoryUsageLevel::Normal } else { MemoryUsageLevel::Low });
        // This would activate the window as well, even if the player does something else in the meantime
        if !is_shown && self.handle().is_some_and(|handle| sight::is_in_front(HWND(handle as *mut _))) {
            let _ = page.view.focus_parent();
        }
    }

    fn open_shop(&mut self, events: &ActiveEventLoop, message: &Value) {
        self.shop = None;
        let (Some(window), Some(handle)) = (&self.window, self.handle()) else { return };
        let number = |key: &str| message[key].as_f64().unwrap_or_default();
        let (size, url) = (LogicalSize::new(number("width"), number("height")), message["url"].as_str().unwrap_or_default());
        let proxy = self.proxy.clone();
        let on_close = move || {
            let _ = proxy.send_event(Event::ShopClosed);
        };
        match Shop::open(events, (window, handle), self.text("folder").as_ref(), url, size, on_close) {
            Ok(shop) => {
                self.shop = Some(shop);
                self.report_cover();
            }
            Err(e) => log::error!("There's no window for paying: {e}"),
        }
    }

    /// While the window is minimized, it's either in the taskbar or nowhere.
    fn place_minimized(&self) {
        if let (Some(handle), true) = (self.handle(), self.is_minimized) {
            // `winit` doesn't get to know about this. It shows the window again by itself once that isn't minimized any more.
            // SAFETY: The window belongs to this thread.
            let _ = unsafe { ShowWindow(HWND(handle as *mut _), if self.settings.goes_to_tray { SW_HIDE } else { SW_SHOWMINNOACTIVE }) };
        }
    }

    /// Shows the window again, wherever it is.
    fn show_window(&self) {
        let (Some(window), Some(handle)) = (&self.window, self.handle()) else { return };
        if self.is_minimized {
            // `winit` would forget that it was maximized before
            // SAFETY: The window belongs to this thread.
            let _ = unsafe { ShowWindow(HWND(handle as *mut _), SW_RESTORE) };
        }
        window.focus_window();
    }

    /// Finds out whether the player uses this window, and whether they can see it.
    fn look(&mut self) {
        self.looked_at = Instant::now();
        let Some(window) = self.handle().map(|handle| HWND(handle as *mut _)) else { return };
        let is_focused = sight::is_in_front(window);
        if is_focused && !self.is_focused {
            // The main program tells this one and the others who is watched now
            link::send(json!({ "type": "focused" }));
        }
        self.is_focused = is_focused;
        self.is_in_sight = is_focused || sight::is_in_sight(window);
        self.update();
    }

    /// Tells the game how it's shown, as far as that has changed.
    fn update(&mut self) {
        let volume = match self.settings.sound {
            Sound::Always => 1.0,
            Sound::WhileFocused if self.is_focused => 1.0,
            _ => 0.0,
        };
        let is_smooth = self.settings.is_smooth && (self.is_focused || self.is_watched && self.is_in_sight);
        // If it's larger, some windows don't fit any more, and flows couldn't get to all of their buttons
        let scale = if self.is_working && !self.is_clicking { 1.0 } else { self.settings.scale };
        let new = (self.is_minimized, volume, is_smooth, scale);
        let Some(host) = self.host() else { return };
        let old = self.shown.replace(new);
        if old.is_none_or(|old| old.0 != new.0) {
            host.send(Message::Background(new.0));
        }
        if old.is_none_or(|old| old.1 != new.1) {
            host.send(Message::Volume(new.1));
        }
        if old.is_none_or(|old| old.2 != new.2) {
            host.send(Message::Smooth(new.2));
        }
        if old.is_none_or(|old| old.3 != new.3) {
            host.send(Message::Scale(new.3));
        }
    }

    fn on_message(&mut self, events: &ActiveEventLoop, message: &Value) {
        let is_on = message["on"].as_bool().unwrap_or_default();
        match message["type"].as_str().unwrap_or_default() {
            "settings" => {
                let settings = Settings::read(message);
                if settings.footer != self.settings.footer {
                    self.send(Message::Footer(settings.footer.0, settings.footer.1));
                }
                let has_moved = settings.goes_to_tray != self.settings.goes_to_tray;
                self.settings = settings;
                if has_moved {
                    self.place_minimized();
                }
                self.update();
            }
            "working" => {
                self.is_working = is_on;
                self.is_clicking = is_on && message["clicking"].as_bool().unwrap_or(false);
                if std::mem::take(&mut self.is_down) {
                    self.release();
                }
                self.send(Message::Working(is_on));
                if !self.is_clicking {
                    self.send(Message::ZoomPaused(is_on));
                }
                self.update();
            }
            "recording" => self.is_recording = is_on,
            "details" if self.task["diagnostics"] == true => {
                self.is_detailed = is_on;
                self.send(Message::Details(is_on));
            }
            "inspect" if self.task["diagnostics"] == true => {
                if std::mem::take(&mut self.is_down) && !self.is_inspecting {
                    self.release();
                }
                self.has_moved = false;
                self.is_inspecting = is_on;
                self.mark = None;
                if is_on {
                    self.send(Message::Event(PlayerEvent::MouseLeave));
                }
            }
            "watched" => {
                self.is_watched = is_on;
                self.update();
            }
            "title" => {
                if let (Some(window), Some(title)) = (&self.window, message["text"].as_str()) {
                    window.set_title(title);
                }
            }
            "mark" => {
                let places = message["places"].as_array().into_iter().flatten();
                let places: Vec<[i32; 4]> = places.map(|place| std::array::from_fn(|i| place[i].as_i64().unwrap_or_default() as i32)).collect();
                self.mark = None;
                if let (Some(handle), Some(window), false) = (self.handle(), &self.window, places.is_empty()) {
                    self.mark = Mark::show(HWND(handle as *mut _), window.inner_size().into(), &places).ok();
                }
            }
            "open" => {
                if let (Some(page), Some(url)) = (&self.page, message["url"].as_str()) {
                    let _ = page.view.load_url(url);
                }
            }
            "place" => {
                let number = |i: usize| message["place"][i].as_i64().unwrap_or_default() as i32;
                if let Some(window) = &self.window {
                    window.set_minimized(false);
                    window.set_maximized(false);
                    window.set_outer_position(PhysicalPosition::new(number(0), number(1)));
                    // This is about the outer size, but only the inner one can be set
                    let (outer, inner) = (window.outer_size(), window.inner_size());
                    let border = (outer.width as i32 - inner.width as i32, outer.height as i32 - inner.height as i32);
                    let _ = window.request_inner_size(PhysicalSize::new((number(2) - border.0).max(1), (number(3) - border.1).max(1)));
                }
            }
            "show" => self.show_window(),
            "close" => self.close(events),
            _ => {}
        }
    }

    /// A click meant for the game must not go behind a page or payment dialog.
    fn report_cover(&self) {
        link::send(json!({ "type": "covered", "on": self.is_covered || self.shop.is_some() }));
    }

    fn on_page(&mut self, events: &ActiveEventLoop, message: Value) {
        match message["type"].as_str().unwrap_or_default() {
            "movie" => self.start(message),
            "call" => {
                let args = message["args"].as_str().and_then(|args| serde_json::from_str(args).ok()).map(game::from_json);
                let args = if let Some(FlashValue::List(args)) = args { args } else { Vec::new() };
                self.send(Message::Call(message["name"].as_str().unwrap_or_default().into(), args));
            }
            "covered" => {
                self.is_covered = message["covered"].as_bool().unwrap_or_default();
                self.show_page(self.is_covered || self.host().is_none());
                self.report_cover();
            }
            // Flows must never buy anything
            "pay" if !self.is_working => self.open_shop(events, &message),
            _ => {}
        }
    }

    fn evaluate(&self, script: &str, sender: Option<SyncSender<String>>) {
        let Some(page) = &self.page else { return };
        let on_result = move |result| {
            if let Some(sender) = &sender {
                let _ = sender.try_send(result);
            }
        };
        if let Err(e) = page.view.evaluate_script_with_callback(script, on_result) {
            log::warn!("The page can't be asked: {e}");
        }
    }

    fn send_size(&self) {
        let Some(window) = &self.window else { return };
        let (size, corner) = (window.inner_size(), window.outer_position().unwrap_or_default());
        // While it's minimized, it's somewhere far away and has no size
        if size.width == 0 || size.height == 0 {
            return;
        }
        link::send(json!({ "type": "place", "place": [corner.x, corner.y, size.width, size.height] }));
    }

    /// Whether what the player does is for the game.
    fn takes_input(&self) -> bool {
        !self.is_working && !self.is_covered && self.host().is_some()
    }

    fn on_mouse(&mut self, action: &str) {
        let [x, y] = self.mouse;
        // The inspector gets the pointer in client pixels. Picking an element must never click it in the game.
        if self.is_inspecting {
            if action != "up" {
                link::send(json!({ "type": "inspect", "x": x, "y": y, "pick": action == "down" }));
            }
            return;
        }
        if self.is_recording && (self.is_down || action != "move") {
            return link::send(json!({ "type": "mouse", "action": action, "x": x, "y": y }));
        }
        let button = MouseButton::Left;
        self.send(Message::Event(match action {
            "move" => PlayerEvent::MouseMove { x, y },
            "down" => PlayerEvent::MouseDown { x, y, button, index: None },
            _ => PlayerEvent::MouseUp { x, y, button },
        }));
    }

    /// Lets go outside of everything, so that nothing is clicked.
    fn release(&self) {
        self.send(Message::Event(PlayerEvent::MouseUp { x: -10_000.0, y: -10_000.0, button: MouseButton::Left }));
        self.send(Message::Event(PlayerEvent::MouseLeave));
    }

    /// That has to be known before anything else.
    fn flush_move(&mut self) {
        if std::mem::take(&mut self.has_moved) {
            self.moved_at = Instant::now();
            self.on_mouse("move");
        }
    }

    fn on_key(&self, event: &KeyEvent) {
        let key = keys::describe(event);
        if event.state == ElementState::Released {
            return self.send(Message::Event(PlayerEvent::KeyUp { key }));
        }
        self.send(Message::Event(PlayerEvent::KeyDown { key }));
        if let Some(code) = keys::text_control(event, self.modifiers) {
            self.send(Message::Event(PlayerEvent::TextControl { code }));
        } else {
            for codepoint in event.text.iter().flat_map(|text| text.chars()) {
                self.send(Message::Event(PlayerEvent::TextInput { codepoint }));
            }
        }
    }
}

impl ApplicationHandler<Event> for Play {
    fn resumed(&mut self, events: &ActiveEventLoop) {
        if self.window.is_some() {
            return;
        }
        if let Err(e) = self.open(events) {
            link::send(json!({ "type": "ended", "error": e }));
            events.exit();
        }
    }

    fn window_event(&mut self, events: &ActiveEventLoop, id: WindowId, event: WindowEvent) {
        if self.window.as_ref().is_some_and(|window| window.id() != id) {
            if self.shop.take_if(|shop| !shop.on_event(id, &event)).is_some() {
                self.report_cover();
            }
            return;
        }
        match event {
            WindowEvent::Resized(size) => {
                self.is_minimized = size.width == 0 || size.height == 0;
                if self.settings.goes_to_tray {
                    self.place_minimized();
                }
                self.mark = None;
                self.update();
                if !self.is_minimized {
                    if let Some(page) = &self.page {
                        page.on_resized(size);
                    }
                    self.send(Message::Resized);
                    self.send_size();
                }
            }
            WindowEvent::Moved(_) => {
                self.mark = None;
                if !self.is_minimized {
                    self.send_size();
                }
            }
            // That can also be about the focus within this program, while the player uses another one
            WindowEvent::Focused(_) => self.look(),
            WindowEvent::CloseRequested => self.close(events),
            WindowEvent::ModifiersChanged(modifiers) => self.modifiers = modifiers,
            _ if !self.takes_input() => {}
            WindowEvent::CursorMoved { position, .. } => {
                self.mouse = [position.x, position.y];
                self.has_moved = self.is_recording || self.is_inspecting;
                if !self.has_moved {
                    self.on_mouse("move");
                }
            }
            WindowEvent::CursorLeft { .. } => {
                self.flush_move();
                if !self.is_down {
                    self.send(Message::Event(PlayerEvent::MouseLeave));
                }
            }
            WindowEvent::MouseInput { state, button: WindowButton::Left, .. } => {
                self.flush_move();
                let is_down = state == ElementState::Pressed;
                if is_down != self.is_down {
                    self.is_down = true;
                    self.on_mouse(if is_down { "down" } else { "up" });
                    self.is_down = is_down;
                }
                if is_down && let Some(window) = &self.window {
                    // The text that is about to be written goes there
                    window.set_ime_cursor_area(PhysicalPosition::new(self.mouse[0], self.mouse[1] + 10.0), PhysicalSize::new(1, 20));
                }
            }
            WindowEvent::MouseWheel { delta, .. } => {
                self.flush_move();
                let lines = match delta {
                    MouseScrollDelta::LineDelta(_, y) => f64::from(y),
                    MouseScrollDelta::PixelDelta(distance) => distance.y / LINE_HEIGHT,
                };
                self.send(Message::Wheel(self.mouse, lines));
            }
            WindowEvent::KeyboardInput { event, .. } => self.on_key(&event),
            WindowEvent::Ime(Ime::Preedit(text, cursor)) => self.send(Message::Event(PlayerEvent::Ime(ImeEvent::Preedit(text, cursor)))),
            WindowEvent::Ime(Ime::Commit(text)) => self.send(Message::Event(PlayerEvent::Ime(ImeEvent::Commit(text)))),
            _ => {}
        }
    }

    fn user_event(&mut self, events: &ActiveEventLoop, event: Event) {
        match event {
            Event::Message(message) => self.on_message(events, &message),
            Event::Close => self.close(events),
            Event::Page(message) => self.on_page(events, message),
            Event::PageStarted => {
                self.shop = None;
                self.next = None;
                self.stop();
                self.is_covered = false;
                self.show_page(true);
            }
            Event::PageLoaded => link::send(json!({ "type": "loaded" })),
            Event::ShopClosed => {
                self.shop = None;
                self.report_cover();
            }
            Event::Evaluate(script, sender) => self.evaluate(&script, sender),
            Event::Callback(name) => {
                self.evaluate(&format!("window.onGameCallback && onGameCallback({})", json!(name)), None);
                self.callbacks.push(name);
            }
            Event::Typing(is_typing) => {
                self.is_typing = is_typing;
                if let Some(window) = &self.window {
                    window.set_ime_allowed(is_typing);
                }
            }
            Event::RestartTyping => {
                if let Some(window) = self.window.as_ref().filter(|_| self.is_typing) {
                    window.set_ime_allowed(false);
                    window.set_ime_allowed(true);
                }
            }
            Event::Cursor(cursor) => {
                if let Some(window) = &self.window {
                    window.set_cursor(match cursor {
                        MouseCursor::Arrow => CursorIcon::Default,
                        MouseCursor::Hand => CursorIcon::Pointer,
                        MouseCursor::IBeam => CursorIcon::Text,
                        MouseCursor::Grab => CursorIcon::Grab,
                    });
                }
            }
            Event::Ended(game, error) => {
                if game == self.count {
                    self.on_ended(events, error);
                }
            }
        }
    }

    fn about_to_wait(&mut self, events: &ActiveEventLoop) {
        let now = Instant::now();
        if now >= self.looked_at + LOOK_INTERVAL {
            self.look();
        }
        let mut next = self.looked_at + LOOK_INTERVAL;
        if self.has_moved {
            let interval = if self.is_inspecting { INSPECTION_INTERVAL } else { RECORDING_INTERVAL };
            if now >= self.moved_at + interval {
                self.flush_move();
            } else {
                next = next.min(self.moved_at + interval);
            }
        }
        if let Some(end) = self.mark.as_ref().map(|mark| mark.end) {
            if now >= end {
                self.mark = None;
            } else {
                next = next.min(end);
            }
        }
        events.set_control_flow(ControlFlow::WaitUntil(next));
    }
}
