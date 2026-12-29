//! Runs the game with Ruffle on a thread of its own, and draws it onto a window of the program that this is a part of.
//!
//! That program has a `Host` for each game. What it asks for there only leaves messages for the game's thread, which can be busy with a
//! script for a while. The other way round, the game calls the program's `App`.

mod allocator;
mod details;
mod game;
mod host;
mod navigator;
mod page;
mod platform;
mod sockets;
mod ui;
mod vsync;

pub use game::Movie;
pub use host::{App, Fetched, Host};
pub use page::from_json;
pub use platform::Window;
#[cfg(windows)]
pub use platform::prefer_graphics;
pub use ruffle_core;

use async_task::Runnable;
use game::Game;
use ruffle_common::file_store;
use ruffle_core::events::PlayerEvent;
use ruffle_core::external::Value;
use ruffle_core::inspect::Selector;
use std::io;
use std::panic::{self, AssertUnwindSafe};
use std::path::Path;
use std::sync::{Arc, Mutex, mpsc};
use std::thread;

#[global_allocator]
static ALLOCATOR: allocator::Allocator = allocator::Allocator;

pub enum Message {
    /// A task that the game waits for, such as a download, can go on.
    Task(Runnable),

    /// Draw on this window from now on, or don't. The sender is used once the last one isn't needed any more.
    /// Comes with the number of windows that there have been, see `Host::set_window`.
    Window(Option<Window>, u32, mpsc::SyncSender<()>),
    Resized,

    /// How much room to leave at each side, in pixels of the window.
    Sides(f64),
    Scale(f64),
    Loaded,

    /// The width and height of the room below the game.
    Footer(f64, f64),

    /// The screen shows another picture, and the game waits for that, see `vsync::Pictures`.
    Picture,

    /// Whether nobody can see the game.
    Background(bool),

    /// Whether a flow runs, which needs the game to go on as usual even if nobody can see it.
    Working(bool),
    Volume(f32),

    /// The system is about to run out of memory.
    LowMemory,

    /// Whether to tell the program with `App::on_details` how well the game runs.
    Details(bool),
    Smooth(bool),

    /// Selectors for what's only there along with a scene that can be zoomed, with one for each kind of them, and one for menus
    /// that come up in scenes.
    Zoomable(Vec<String>, String),

    /// Whether they all have their usual size for now.
    ZoomPaused(bool),

    /// Two fingers are at these places. The first one is the one that takes the place of the mouse.
    Pinch([[f64; 2]; 2]),

    /// One of the two has gone up, which can be the first one.
    PinchEnd([[f64; 2]; 2], bool),

    /// The wheel of the mouse was turned by this many lines while the mouse was at this place. That zooms a scene.
    Wheel([f64; 2], f64),
    Event(PlayerEvent),
    Text(String),

    /// Text that the keyboard could still replace, for example with Chinese characters.
    Composing(String),

    /// The keyboard leaves that text as it is.
    ComposingEnd,

    /// The page calls one of the functions that the game has made available.
    Call(String, Vec<Value>),

    /// The program wants to know something about the stage. The number goes back along with the answer.
    Ask(i64, Question),

    /// The graphics processor doesn't work any more, for this reason.
    GraphicsLost(String),
    Quit,
}

pub enum Question {
    /// What there is at this place of the window.
    At(f64, f64),
    Record(f64, f64),

    /// A script must never click an arbitrary one of several matches.
    Press(String),

    /// Client pixels and the viewport size for which they were computed.
    Tap { x: u32, y: u32, width: u32, height: u32 },

    /// What fits a selector, along with the values that have these names. There are commas between them.
    Find(String, String),

    /// The parts of what fits a selector, down to this depth.
    Outline(String, u32),

    /// What was clicked on, which is the first thing that fits a selector and that a click gets to.
    Click(String),

    /// Whether this text could be put into the only field that fits a selector.
    Fill(String, String),

    /// Has countdowns be over sooner that are in functions of the game with one of these texts. With none, or once no flow runs any more,
    /// they take their time again. The answer tells for which texts there is one, and how many steps were left out until now.
    Hurry(Vec<String>),
}

/// What went wrong on the thread that has just panicked.
static PANIC: Mutex<Option<String>> = Mutex::new(None);

/// Has to be called once before anything else.
pub fn set_up() {
    platform::set_up();
    panic::set_hook(Box::new(|info| {
        let thread = thread::current();
        let error = format!("{info} in thread {}", thread.name().unwrap_or("unnamed"));
        log::error!("{error}");
        *PANIC.lock().unwrap_or_else(|e| e.into_inner()) = Some(error);
    }));
}

/// Starts a game, which ends with `Message::Quit`. The folder is for data that doesn't have to stay in memory. Several games can have
/// the same one, also in different processes.
pub fn start(app: impl App + 'static, movie: Movie, data_folder: &Path) -> io::Result<Arc<Host>> {
    let (sender, receiver) = mpsc::channel();
    let host = Arc::new(Host::new(Box::new(app), sender));
    if let Err(e) = file_store::set_folder(data_folder) {
        host.app.note(&format!("everything stays in memory: {e}"));
    }
    platform::set_pipeline_folder(data_folder);

    let game_host = host.clone();
    // Scripts can call each other deeply.
    thread::Builder::new().name("game".into()).stack_size(64 << 20).spawn(move || run(game_host, movie, receiver))?;
    Ok(host)
}

fn run(host: Arc<Host>, movie: Movie, receiver: mpsc::Receiver<Message>) {
    host.app.on_start();
    // Keep ownership outside the catch until it's safe to drop the player and its local tasks on this thread.
    let mut game = None;
    let result = panic::catch_unwind(AssertUnwindSafe(|| {
        let current = game.insert(Game::new(host.clone(), movie, receiver));
        let result = current.run();
        current.close();
        drop(game.take());
        result
    }));
    let error = match result {
        Ok(Ok(())) => None,
        Ok(Err(error)) => {
            log::error!("{error}");
            Some(error)
        }
        Err(_) => {
            if let Some(game) = game {
                game.abandon();
            }
            host.end();
            Some(PANIC.lock().unwrap_or_else(|e| e.into_inner()).take().unwrap_or_default())
        }
    };
    // Until the renderer has stopped its thread, set_window(None) must still be able to stop it using the window.
    host.set_refresher(None);
    host.app.on_ended(error.as_deref());
}

/// Returns nothing for a valid selector, or the part starting at the first error.
pub fn selector_error(selector: &str) -> Option<String> {
    selector.parse::<Selector>().err().map(|e| e.rest.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;
    use ruffle_core::backend::navigator::Request;
    use ruffle_core::backend::ui::MouseCursor;
    use ruffle_core::socket::{ConnectionState, SocketAction, SocketHandle};
    use std::io::{Read, Write};
    use std::net::{TcpListener, TcpStream};
    use std::rc::Rc;
    use std::time::{Duration, Instant};

    #[derive(Debug, PartialEq)]
    enum AppEvent {
        Ended(Option<String>),
        Connected(bool),
    }

    struct TestApp(mpsc::Sender<AppEvent>);

    impl App for TestApp {
        fn on_ended(&self, error: Option<&str>) {
            self.0.send(AppEvent::Ended(error.map(str::to_owned))).unwrap();
        }

        fn on_connection_change(&self, connected: bool) {
            let _ = self.0.send(AppEvent::Connected(connected));
        }

        fn note(&self, _: &str) {}
        fn on_answer(&self, _: i64, _: Option<&str>) {}
        fn set_typing(&self, _: bool) {}
        fn restart_typing(&self) {}
        fn set_cursor(&self, _: MouseCursor) {}
        fn set_clipboard(&self, _: &str) {}
        fn on_callback_available(&self, _: &str) {}
        fn navigate(&self, _: &str, _: &str, _: Option<&str>) {}

        fn clipboard(&self) -> Option<String> {
            None
        }

        fn call_page(&self, _: &str, _: &str) -> Option<String> {
            None
        }

        fn fetch(&self, _: i64, _: &str, _: &Request) -> bool {
            true
        }
    }

    fn test_host() -> (Arc<Host>, mpsc::Receiver<Message>, mpsc::Receiver<AppEvent>) {
        let (sender, receiver) = mpsc::channel();
        let (events, result) = mpsc::channel();
        (Arc::new(Host::new(Box::new(TestApp(events)), sender)), receiver, result)
    }

    fn end_without_a_window(message: Message, expected: Option<&str>) {
        let (host, receiver, ended) = test_host();
        let weak = Arc::downgrade(&host);
        let movie = Movie {
            url: "https://example.invalid/game.swf".into(),
            parameters: Vec::new(),
            id: String::new(),
            page: "https://example.invalid/".parse().unwrap(),
            width: 800.0,
            height: 600.0,
            storage: Default::default(),
            regular_fonts: Vec::new(),
            bold_fonts: Vec::new(),
        };
        // A pending download keeps a local task alive until closing the game wakes it.
        let events = host.fetch(&movie.url, &Request::get(movie.url.clone()));
        let local = Rc::new(());
        let held = local.clone();
        let future = async move {
            let _ = events.recv().await;
            drop(held);
        };
        let sender = host.sender.clone();
        let (task, handle) = async_task::spawn_local(future, move |task| {
            let _ = sender.send(Message::Task(task));
        });
        handle.detach();
        task.schedule();
        host.send(message);
        run(host.clone(), movie, receiver);

        assert_eq!(ended.try_recv().unwrap(), AppEvent::Ended(expected.map(str::to_owned)));
        assert_eq!(Rc::strong_count(&local), 1);
        assert!(Host::active(&weak).is_none());
        assert!(host.sender.send(Message::Quit).is_err());
        drop(host);
        assert!(weak.upgrade().is_none());
        assert_eq!(ended.try_recv(), Err(mpsc::TryRecvError::Disconnected));
    }

    #[test]
    fn quitting_before_the_first_window_releases_the_host() {
        end_without_a_window(Message::Quit, None);
    }

    #[test]
    fn losing_graphics_reports_the_error_and_releases_the_host() {
        end_without_a_window(Message::GraphicsLost("lost".into()), Some("the graphics processor has failed: lost"));
    }

    const TIMEOUT: Duration = Duration::from_secs(5);

    #[track_caller]
    fn wait_until(done: impl Fn() -> bool) {
        let start = Instant::now();
        while !done() {
            assert!(start.elapsed() < TIMEOUT);
            thread::sleep(Duration::from_millis(1));
        }
    }

    fn connect(host: &Arc<Host>) -> (async_channel::Sender<Vec<u8>>, async_channel::Receiver<SocketAction>, TcpStream) {
        let server = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        let port = server.local_addr().unwrap().port();
        let (outgoing, receiver) = async_channel::unbounded();
        let (sender, actions) = async_channel::unbounded();
        let handle = SocketHandle::default();
        sockets::connect(host.clone(), "127.0.0.1".into(), port, TIMEOUT, handle, receiver, sender);
        wait_until(|| !actions.is_empty() || actions.is_closed());
        assert_eq!(actions.try_recv().unwrap(), SocketAction::Connect(handle, ConnectionState::Connected));
        let (peer, _) = server.accept().unwrap();
        peer.set_read_timeout(Some(TIMEOUT)).unwrap();
        (outgoing, actions, peer)
    }

    #[test]
    fn ending_only_wakes_the_sockets_of_that_game() {
        let (host, _, events) = test_host();
        let (outgoing, actions, mut peer) = connect(&host);
        assert_eq!(events.try_recv(), Ok(AppEvent::Connected(true)));
        let (other, _, _) = test_host();
        other.end();
        outgoing.try_send(vec![42]).unwrap();
        let mut received = [0];
        peer.read_exact(&mut received).unwrap();
        assert_eq!(received, [42]);
        assert_eq!(Arc::strong_count(&host), 1);

        // Keep both the server and the game's sender open. Neither thread should have to wait for them.
        host.end();
        wait_until(|| actions.is_closed() && outgoing.receiver_count() == 0);
        assert_eq!(events.try_recv(), Err(mpsc::TryRecvError::Empty));
    }

    #[test]
    fn closing_an_old_socket_leaves_an_idle_connection_alone() {
        let (host, _, events) = test_host();
        let (old, old_actions, _old_peer) = connect(&host);
        let (outgoing, actions, mut peer) = connect(&host);
        assert_eq!(events.try_recv(), Ok(AppEvent::Connected(true)));
        assert_eq!(events.try_recv(), Ok(AppEvent::Connected(true)));

        drop(old);
        #[cfg(windows)]
        thread::sleep(sockets::CHECK_INTERVAL + Duration::from_millis(100));
        wait_until(|| old_actions.is_closed());
        assert_eq!(old_actions.try_recv(), Ok(SocketAction::Close(SocketHandle::default())));
        assert_eq!(events.try_recv(), Err(mpsc::TryRecvError::Empty));

        peer.write_all(&[17]).unwrap();
        wait_until(|| !actions.is_empty() || actions.is_closed());
        assert_eq!(actions.try_recv(), Ok(SocketAction::Data(SocketHandle::default(), vec![17])));
        drop(peer);
        wait_until(|| actions.is_closed() && outgoing.receiver_count() == 0);
        assert_eq!(events.try_recv(), Ok(AppEvent::Connected(false)));
    }
}
