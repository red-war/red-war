//! What the game and the program that shows it have to do with each other.

use crate::sockets::Socket;
use crate::{Message, Question, Window};
use async_channel::{Receiver, Sender};
use ruffle_core::backend::navigator::Request;
use ruffle_core::backend::ui::MouseCursor;
use ruffle_render_wgpu::target::SwapChainTarget;
use ruffle_render_wgpu::threaded::{Picture, Refresher};
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicI64, AtomicU32, AtomicU64, Ordering};
use std::sync::{Arc, Mutex, Weak, mpsc};
use std::time::{Duration, Instant};

/// What the game needs from the program. All of this can be called from any thread.
pub trait App: Send + Sync {
    /// The first call on the thread of the game.
    fn on_start(&self) {}

    /// The game's thread has ended, either because the program wanted that or with an error.
    fn on_ended(&self, error: Option<&str>);

    /// Adds a line to what is kept for error reports.
    fn note(&self, event: &str);

    /// Describes how well the game runs, in several lines. Only comes after `Message::Details`.
    fn on_details(&self, _text: &str) {}
    fn on_connection_change(&self, connected: bool);

    /// Answers `Message::Ask`, with nothing if there's no game yet.
    fn on_answer(&self, id: i64, answer: Option<&str>);

    /// The player begins or stops to type something into the game.
    fn set_typing(&self, is_typing: bool);

    /// What's typed from now on goes somewhere else, so the keyboard has to forget what it was composing.
    fn restart_typing(&self);
    fn set_cursor(&self, cursor: MouseCursor);
    fn set_clipboard(&self, text: &str);
    fn clipboard(&self) -> Option<String>;

    /// Runs a function of the page, and waits for what it returns. Both the arguments and the result are JSON.
    fn call_page(&self, function: &str, args: &str) -> Option<String>;

    /// The game can now be called by this name from the page.
    fn on_callback_available(&self, name: &str);

    /// Opens a page, with the variables in `body` if that is given.
    fn navigate(&self, url: &str, target: &str, body: Option<&str>);

    /// Starts a download. What becomes of it goes to `Host::on_fetched` and `Host::end_fetch` with the same number, from any thread.
    /// Returns whether that's possible.
    fn fetch(&self, id: i64, url: &str, request: &Request) -> bool;
}

/// What becomes of a download. It has ended once the channel is closed.
pub enum Fetched {
    Response {
        status: u16,
        url: String,
        content_type: Option<String>,
        length: Option<u64>,
        redirected: bool,
    },
    Data(Vec<u8>),
    Failed(String),
}

/// Figures for a performance monitor. All times are in microseconds.
pub struct Stats {
    start: Instant,

    /// What the screen has shown. There can be several pictures of each frame of the game.
    pictures: AtomicU64,
    drawing_time: AtomicU64,
    pub(crate) frames: AtomicU64,
    pub(crate) frame_time: AtomicU64,
    pub(crate) frame_rate: AtomicU64,

    /// When the game was last touched, along with the first frame that was made after that.
    pub(crate) touch: Mutex<Option<(i64, u64)>>,

    /// How long it took until that frame was shown.
    reaction_time: AtomicI64,

    /// Since when the player has been busy with the current frame, or zero in between.
    pub(crate) busy_since: AtomicI64,

    /// When the server was sent a sign of life that it hasn't answered yet, or zero.
    pub(crate) asked_at: AtomicI64,

    /// How long the server took to answer the last one.
    pub(crate) latency: AtomicI64,
}

impl Default for Stats {
    fn default() -> Self {
        Self {
            start: Instant::now(),
            pictures: Default::default(),
            drawing_time: Default::default(),
            frames: Default::default(),
            frame_time: Default::default(),
            frame_rate: Default::default(),
            touch: Default::default(),
            reaction_time: AtomicI64::new(-1),
            busy_since: Default::default(),
            asked_at: Default::default(),
            latency: AtomicI64::new(-1),
        }
    }
}

impl Stats {
    /// The time that the ones above are given in. Never zero.
    pub(crate) fn now(&self) -> i64 {
        self.start.elapsed().as_micros() as i64 + 1
    }

    pub(crate) fn on_picture(&self, picture: Picture) {
        self.pictures.fetch_add(1, Ordering::Relaxed);
        self.drawing_time.fetch_add(picture.drawing_time.as_micros() as u64, Ordering::Relaxed);
        let touch = self.touch.lock().unwrap().take_if(|(_, frame)| picture.frame >= *frame);
        if let Some((touched_at, _)) = touch {
            self.reaction_time.store(self.now() - touched_at, Ordering::Relaxed);
        }
    }

    /// Returns the number of pictures drawn and the time that they took, the same for the game's own frames, how many of those
    /// the game wants to have per second, how long the last touch took to have an effect, since when the game has been busy, and
    /// how long the server takes to answer. What isn't known is negative.
    pub fn values(&self) -> [i64; 8] {
        let now = self.now();
        let since = |time: i64, unknown: i64| if time == 0 { unknown } else { now - time };
        [
            self.pictures.load(Ordering::Relaxed) as i64,
            self.drawing_time.load(Ordering::Relaxed) as i64,
            self.frames.load(Ordering::Relaxed) as i64,
            self.frame_time.load(Ordering::Relaxed) as i64,
            f64::from_bits(self.frame_rate.load(Ordering::Relaxed)).round() as i64,
            self.reaction_time.load(Ordering::Relaxed),
            since(self.busy_since.load(Ordering::Relaxed), 0),
            self.latency.load(Ordering::Relaxed).max(since(self.asked_at.load(Ordering::Relaxed), -1)),
        ]
    }
}

/// A game that runs, the way that the program sees it.
pub struct Host {
    pub app: Box<dyn App>,
    pub(crate) sender: mpsc::Sender<Message>,
    pub stats: Stats,

    /// Stopping a flow also cancels its clicks that are still waiting in the queue.
    cancelled_through: AtomicI64,

    /// How many times the program has set or taken away the window.
    windows: AtomicU32,

    /// What has the game shown on the window.
    refresher: Mutex<Option<Arc<Refresher<SwapChainTarget>>>>,

    /// How many errors of the graphics there have been, and the first one that the game hasn't reacted to yet.
    graphics_errors: AtomicU32,
    graphics_error: Mutex<Option<String>>,

    fetches: Mutex<HashMap<i64, Sender<Fetched>>>,
    last_fetch: AtomicI64,

    /// The program can still have the host after the game has ended.
    ended: AtomicBool,
    sockets: Mutex<Vec<Weak<Socket>>>,
}

impl Host {
    pub(crate) fn new(app: Box<dyn App>, sender: mpsc::Sender<Message>) -> Self {
        Self {
            app,
            sender,
            stats: Default::default(),
            cancelled_through: Default::default(),
            windows: Default::default(),
            refresher: Default::default(),
            graphics_errors: Default::default(),
            graphics_error: Default::default(),
            fetches: Default::default(),
            last_fetch: Default::default(),
            ended: Default::default(),
            sockets: Default::default(),
        }
    }

    /// Callbacks on other threads must neither keep the game alive nor start calling back after it has ended.
    pub(crate) fn active(host: &Weak<Self>) -> Option<Arc<Self>> {
        host.upgrade().filter(|host| !host.ended.load(Ordering::Acquire))
    }

    /// The game doesn't have to be there any more.
    pub fn send(&self, message: Message) {
        let _ = self.sender.send(message);
    }

    /// The answer goes to `App::on_answer` along with the number.
    pub fn ask(&self, id: i64, question: Question) {
        self.send(Message::Ask(id, question));
    }

    /// Has the clicks that were asked for with numbers up to this one not be done any more.
    pub fn cancel_clicks(&self, through: i64) {
        self.cancelled_through.fetch_max(through, Ordering::Release);
    }

    pub(crate) fn is_cancelled(&self, id: i64) -> bool {
        id <= self.cancelled_through.load(Ordering::Acquire)
    }

    /// Has the game be shown on another window, or on none. The last one can go away after this.
    pub fn set_window(&self, window: Option<Window>) {
        let number = self.windows.fetch_add(1, Ordering::Relaxed) + 1;
        if window.is_none() {
            // The game can take seconds to notice, while a script is running.
            self.stop_showing();
        }
        let (done, is_done) = mpsc::sync_channel(1);
        if self.sender.send(Message::Window(window, number, done)).is_ok() {
            let _ = is_done.recv_timeout(Duration::from_millis(200));
        }
    }

    /// Whether there hasn't been another window since the one with this number.
    pub(crate) fn is_current(&self, window: u32) -> bool {
        window == self.windows.load(Ordering::Relaxed)
    }

    pub(crate) fn set_refresher(&self, refresher: Option<Arc<Refresher<SwapChainTarget>>>) {
        *self.refresher.lock().unwrap_or_else(|e| e.into_inner()) = refresher;
    }

    /// Has the game not use its window any more, whatever it's doing.
    fn stop_showing(&self) {
        let refresher = self.refresher.lock().unwrap().clone();
        if let Some(refresher) = refresher {
            refresher.stop();
        }
    }

    /// For when something couldn't be drawn. The game goes on after that, see `Game::recover_graphics`.
    pub(crate) fn on_graphics_error(&self, error: wgpu::Error) {
        const MAX_NOTES: u32 = 10;

        if self.graphics_errors.fetch_add(1, Ordering::Relaxed) < MAX_NOTES {
            log::error!("graphics error: {error}");
            self.app.note(&format!("graphics error: {error}").replace('\n', " "));
        }
        self.graphics_error.lock().unwrap().get_or_insert_with(|| error.to_string());
    }

    pub(crate) fn take_graphics_error(&self) -> Option<String> {
        self.graphics_error.lock().unwrap().take()
    }

    /// Starts a download, and returns what becomes of it.
    pub(crate) fn fetch(&self, url: &str, request: &Request) -> Receiver<Fetched> {
        let (sender, receiver) = async_channel::unbounded();
        let mut fetches = self.fetches.lock().unwrap();
        if self.ended.load(Ordering::Acquire) {
            return receiver;
        }
        let id = self.last_fetch.fetch_add(1, Ordering::Relaxed) + 1;
        fetches.insert(id, sender);
        drop(fetches);
        if !self.app.fetch(id, url, request) {
            self.on_fetched(id, Fetched::Failed("This can't be downloaded".into()));
            self.end_fetch(id);
        }
        receiver
    }

    /// Returns whether the game still wants the rest.
    pub fn on_fetched(&self, id: i64, event: Fetched) -> bool {
        let fetches = self.fetches.lock().unwrap();
        fetches.get(&id).is_some_and(|sender| sender.try_send(event).is_ok())
    }

    pub fn end_fetch(&self, id: i64) {
        self.fetches.lock().unwrap().remove(&id);
    }

    /// The game can have ended while the connection was being made. Check that while holding the same lock as `end`.
    pub(crate) fn add_socket(&self, socket: &Arc<Socket>) -> bool {
        let mut sockets = self.sockets.lock().unwrap();
        if self.ended.load(Ordering::Acquire) {
            return false;
        }
        sockets.retain(|socket| socket.strong_count() != 0);
        sockets.push(Arc::downgrade(socket));
        true
    }

    /// Whether the game has lost its last connection. It can have opened another one before the old reader stops.
    pub(crate) fn remove_socket(&self, socket: &Arc<Socket>) -> bool {
        let mut sockets = self.sockets.lock().unwrap();
        sockets.retain(|other| other.as_ptr() != Arc::as_ptr(socket) && other.strong_count() != 0);
        sockets.is_empty() && !self.ended.load(Ordering::Acquire)
    }

    /// Also used after a panic. Wake the player's tasks while they can still be dropped on its thread.
    pub(crate) fn end(&self) {
        self.ended.store(true, Ordering::Release);
        let sockets = std::mem::take(&mut *self.sockets.lock().unwrap_or_else(|e| e.into_inner()));
        for socket in sockets.into_iter().filter_map(|socket| socket.upgrade()) {
            socket.close();
        }
        self.fetches.lock().unwrap_or_else(|e| e.into_inner()).clear();
    }
}
