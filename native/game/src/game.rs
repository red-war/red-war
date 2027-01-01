//! The thread that the game runs on.

use crate::details::{Details, Work};
use crate::host::Host;
use crate::navigator::Navigator;
use crate::page::Page;
use crate::platform::{self, Audio, FastCores, Window};
use crate::ui::{SystemFont, Ui};
use crate::vsync::{Pictures, Vsync};
use crate::{Message, Question, allocator};
use ruffle_common::duration::FloatDuration;
use ruffle_core::config::Letterbox;
use ruffle_core::events::{ImeEvent, ImeNotification, MouseButton, MouseWheelDelta, PlayerEvent, PlayerNotification};
use ruffle_core::font::DefaultFont;
use ruffle_core::inspect::{Countdowns, Selector};
use ruffle_core::{Player, PlayerBuilder, USUAL_SCALES, ViewportDimensions, profile};
use ruffle_frontend_utils::backends::storage::DiskStorageBackend;
use ruffle_render::backend::RenderBackend;
use ruffle_render_wgpu::backend::WgpuRenderBackend;
use ruffle_render_wgpu::pipeline_cache;
use ruffle_render_wgpu::target::SwapChainTarget;
use ruffle_render_wgpu::threaded::{FrameTiming, ThreadedRenderBackend};
use std::any::Any;
use std::path::PathBuf;
use std::sync::atomic::Ordering;
use std::sync::mpsc::{Receiver, RecvTimeoutError, TryRecvError};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use url::Url;

type Renderer = ThreadedRenderBackend<SwapChainTarget>;

fn renderer(player: &mut Player) -> &mut Renderer {
    <dyn Any>::downcast_mut(player.renderer_mut()).expect("made by Game::start")
}

/// How often the game goes on while nobody can see it and there's nothing to do in it, like it did in Flash Player.
const BACKGROUND_INTERVAL: Duration = Duration::from_millis(500);

/// How often to look for countdowns that shouldn't take as long as they do. A step of them is a second.
const HURRY_INTERVAL: Duration = Duration::from_millis(200);

/// The game disconnects players who haven't moved the mouse for ten minutes.
const MOUSE_INTERVAL: Duration = Duration::from_secs(60);

/// After a frame that took too long, the game catches up with as much as this.
const MAX_BACKLOG: Duration = Duration::from_millis(100);

/// A script that runs for this long has usually built a new scene.
const LONG_FRAME: Duration = Duration::from_millis(300);

/// When to have the game lay itself out again after that.
const LAYOUT_DELAYS: [Duration; 2] = [Duration::from_millis(1500), Duration::from_secs(8)];

/// How often to look for textures that aren't needed any more, and how many seconds it takes until they count as such.
const TEXTURE_INTERVAL: Duration = Duration::from_secs(10);
const TEXTURE_AGE: f64 = 60.0;

/// The same if there's hardly any memory left.
const SCARCE_TEXTURE_AGE: f64 = 3.0;

/// How long it can take at most until memory goes back to the system that was only needed to build scenes. On slow phones, there
/// can always be another one before the usual time for that has come.
const RELEASE_INTERVAL: Duration = Duration::from_secs(30);

/// How often to have everything drawn anew because of errors, and how many times in a row until it's of no use.
const RECOVERY_INTERVAL: Duration = Duration::from_secs(3);
const MAX_RECOVERIES: u32 = 3;

/// After this long in the background, everything goes that is only needed to show the game. Apps that take little memory
/// are less likely to get closed there.
const BACKGROUND_DELAY: Duration = Duration::from_secs(5);

/// How long until that's worth it again while a flow goes on there, since that keeps opening windows.
const WORKING_RELEASE_INTERVAL: Duration = Duration::from_secs(60);

/// How much larger a scene gets with each line that the wheel of the mouse is turned by.
const WHEEL_ZOOM: f64 = 1.1;

/// How long the user can have to wait for the game because it's tidying up.
const TIDYING_STEP: Duration = Duration::from_millis(1);

/// How many more frames have to be late than in time until the game counts as busy, and the other way round afterwards.
const LATE_FRAMES: u32 = 40;

/// Finds everything on the stage that fits a selector. If there's a mistake in that, it's a string with everything from there on.
fn find(player: &mut Player, selector: &str, keys: &str) -> serde_json::Value {
    match selector.parse::<Selector>() {
        // Question.Find.PRESENCE: match as usual, but don't describe each result or probe click points for it.
        Ok(selector) if keys == "?" => player.inspect(|inspector| inspector.has(&selector)).into(),
        Ok(selector) => {
            let keys: Vec<_> = keys.split(',').filter(|key| !key.is_empty()).collect();
            player.inspect(|inspector| inspector.find(&selector, &keys))
        }
        Err(e) => e.rest.into(),
    }
}

pub struct Movie {
    pub url: String,
    pub parameters: Vec<(String, String)>,

    /// The name of its element within the page.
    pub id: String,
    pub page: Url,

    /// The size that it was made for.
    pub width: f64,
    pub height: f64,
    pub storage: PathBuf,

    /// Paths of system fonts that should have Chinese characters, along with the index within the file. The first one of each that really
    /// has them is used.
    pub regular_fonts: Vec<(PathBuf, u32)>,
    pub bold_fonts: Vec<(PathBuf, u32)>,
}

/// A scene that gets larger or smaller after the wheel of the mouse was turned. For the player, that's like two fingers that move away
/// from each other or towards each other.
struct WheelZoom {
    /// Where the mouse was, which is in the middle between them.
    place: [f64; 2],

    /// How large the scene was at first.
    scale: f64,

    /// How much larger than that it is, and how much larger it's going to be. These are logarithms, so that it always looks the same.
    progress: f64,
    target: f64,
    last_step: Instant,

    /// When it has got any closer to that, or the wheel was turned.
    moved_at: Instant,
}

impl WheelZoom {
    /// How long it takes until about a third of the way is left, in seconds.
    const TIME: f64 = 0.045;

    /// Nobody would see the rest of the way if it's less than this.
    const PRECISION: f64 = 0.004;

    /// How long to wait for more after that. Touchpads tell about very small steps, which wouldn't do anything by themselves. The game also
    /// needs a frame to get to know where the scene is in the end.
    const PAUSE: Duration = Duration::from_millis(100);

    /// How far the mouse can get from there until it's about another place, in pixels.
    const MAX_DISTANCE: f64 = 20.0;

    fn new(place: [f64; 2], scale: f64) -> Self {
        let now = Instant::now();
        Self { place, scale, progress: 0.0, target: 0.0, last_step: now, moved_at: now }
    }

    /// Goes on from how large the scene is now. If there's a limit to that, turning the wheel any further hasn't done anything.
    fn turn(&mut self, change: f64, scale: f64) {
        let reached = (scale / self.scale).ln();
        if (self.progress - reached).abs() > Self::PRECISION {
            (self.progress, self.target) = (reached, reached);
        }
        self.target += change;
        self.moved_at = Instant::now();
    }

    fn is_about(&self, place: [f64; 2]) -> bool {
        (0..2).all(|i| (place[i] - self.place[i]).abs() <= Self::MAX_DISTANCE)
    }

    /// Where it ends. What's close to the usual size gets exactly to that.
    fn end(&self) -> f64 {
        if USUAL_SCALES.contains(&(self.scale * self.target.exp())) { -self.scale.ln() } else { self.target }
    }

    /// They are so far away from each other that the scale is precise, which makes no difference to anything else.
    fn fingers(&self) -> [[f64; 2]; 2] {
        let ([x, y], distance) = (self.place, 1_000.0 * self.progress.exp());
        [[x - distance, y], [x + distance, y]]
    }

    /// Goes on as far as it should have got by now. Returns false if it has been there for a while.
    fn advance(&mut self) -> bool {
        let now = Instant::now();
        let passed = now.duration_since(self.last_step).as_secs_f64();
        let mut rest = (self.end() - self.progress) * (-passed / Self::TIME).exp();
        if rest.abs() > Self::PRECISION {
            self.moved_at = now;
        } else {
            rest = 0.0;
        }
        self.progress = self.end() - rest;
        self.last_step = now;
        now.duration_since(self.moved_at) < Self::PAUSE
    }
}

pub struct Game {
    host: Arc<Host>,
    movie: Movie,
    receiver: Receiver<Message>,
    player: Option<Arc<Mutex<Player>>>,

    /// Tells when a text field gets or loses the focus.
    notifications: Option<async_channel::Receiver<PlayerNotification>>,

    /// What the keyboard is composing. It's shown as part of the text field.
    composing: String,

    /// Has the drawing thread make a picture each time that the screen shows one.
    vsync: Option<Vsync>,
    pictures: Arc<Pictures>,

    /// What the game is drawn on, unless there's nothing for that at the moment.
    window: Option<Window>,

    /// The width of the room at each side of the game, in pixels of the window.
    sides: f64,

    /// How much larger than usual to show the game.
    scale: f64,

    /// The width and height of the room below the game, in its own pixels.
    footer: (f64, f64),

    /// Whether to show what moves on its way from one frame to the next.
    is_smooth: bool,

    /// Which scenes the user can zoom, what menus in them are like, and whether that's switched off for now.
    zoomable: (Vec<Selector>, Option<Selector>),
    is_zoom_paused: bool,
    volume: f32,

    /// Whether nobody can see the game, and whether it has to go on as usual even then.
    in_background: bool,
    is_working: bool,

    /// When to let go of textures or, in the background, of everything that isn't needed there.
    next_release: Instant,

    /// Until then, nothing is done about errors of the graphics. The other one is how many times in a row there were some.
    next_recovery: Instant,
    recoveries: u32,

    /// What the game has got to so far.
    last_tick: Instant,
    next_tick: Instant,
    next_mouse_move: Instant,
    mouse_x: f64,
    layouts: Vec<Instant>,
    last_memory_release: Instant,
    fast_cores: Option<Arc<FastCores>>,

    /// When the screen was touched, until there's a frame that was made after that.
    touched_at: Option<i64>,
    is_touched: bool,

    /// Where the mouse has got to, unless the game knows. It can tell more often than the screen shows anything.
    mouse_place: Option<[f64; 2]>,

    /// What turning the wheel hasn't quite done yet.
    wheel_zoom: Option<WheelZoom>,

    /// Whether the user has moved something that isn't shown yet.
    has_dragged: bool,

    /// Whether the game has had a frame to react to everything else that the user has done. Only then does a picture in
    /// between look as it should.
    is_settled: bool,

    /// Which picture of the screen it was when the game has last reacted to the mouse or shown anything.
    last_shown: u64,

    /// Goes up with every frame that is late, and down with every other one.
    late_frames: u32,

    /// Whether the game can't keep up with its frame rate at the moment.
    is_busy: bool,

    /// What the game doesn't have to wait for at the moment, see `Question::Hurry`.
    countdowns: Option<Countdowns>,
    next_hurry: Instant,

    /// Only there while somebody wants to know why the game is slow.
    details: Option<Details>,
}

impl Game {
    pub fn new(host: Arc<Host>, movie: Movie, receiver: Receiver<Message>) -> Self {
        let now = Instant::now();
        Self {
            host,
            movie,
            receiver,
            player: None,
            notifications: None,
            composing: String::new(),
            vsync: None,
            pictures: Default::default(),
            window: None,
            sides: 0.0,
            scale: 1.0,
            footer: (0.0, 0.0),
            is_smooth: true,
            zoomable: Default::default(),
            is_zoom_paused: false,
            volume: 1.0,
            in_background: false,
            is_working: false,
            next_release: now + TEXTURE_INTERVAL,
            next_recovery: now,
            recoveries: 0,
            last_tick: now,
            next_tick: now,
            next_mouse_move: now,
            mouse_x: 0.0,
            layouts: Vec::new(),
            last_memory_release: now,
            fast_cores: FastCores::find().map(Arc::new),
            touched_at: None,
            is_touched: false,
            mouse_place: None,
            wheel_zoom: None,
            has_dragged: false,
            is_settled: false,
            last_shown: 0,
            late_frames: 0,
            is_busy: false,
            countdowns: None,
            next_hurry: now,
            details: None,
        }
    }

    /// Returns once the program has closed the game or there's no way to draw it any more.
    pub fn run(&mut self) -> Result<(), String> {
        platform::raise_priority();
        loop {
            let is_due = self.has_moved() && self.pictures.has_next(self.last_shown);
            let mut message = self.wait(if is_due { Instant::now() } else { self.next_tick });
            // Everything that has arrived comes first. The game gives up on a connection that it doesn't hear of within ten
            // seconds, even if that has long been open.
            loop {
                match message {
                    Ok(Message::Quit) | Err(RecvTimeoutError::Disconnected) => return Ok(()),
                    Ok(Message::GraphicsLost(reason)) => return Err(format!("the graphics processor has failed: {reason}")),
                    Ok(message) => self.receive(message)?,
                    Err(RecvTimeoutError::Timeout) => break,
                }
                message = self.receiver.try_recv().map_err(|_| RecvTimeoutError::Timeout);
            }
            let now = Instant::now();
            if self.player.is_some() && now >= self.next_tick {
                self.tick()?;
            } else if self.has_moved() && self.pictures.current() != self.last_shown {
                self.last_shown = self.pictures.current();
                self.follow_mouse();
                if self.has_dragged {
                    self.show(FrameTiming::Same);
                }
                self.pictures.finish();
            }
            self.tell_details();
        }
    }

    fn tell_details(&mut self) {
        let Some(details) = self.details.as_mut().filter(|details| details.is_due()) else { return };
        let Some(player) = &self.player else { return };
        let describe_memory =
            |player: &mut Player| renderer(player).ask(|backend| backend.describe_memory()) + "\n" + &allocator::describe();
        let text = details.describe(&self.host.stats, &mut player.lock().unwrap(), describe_memory);
        self.host.app.on_details(&text);
    }

    /// Has to be called after some work, with the time at which that has begun.
    fn note_work(&mut self, work: Work, start: Instant) {
        if let Some(details) = &mut self.details {
            details.add(work, start);
        }
    }

    /// Whether there's something to do before the next frame. It's enough to do that once for each picture of the screen.
    fn has_moved(&self) -> bool {
        self.mouse_place.is_some() || self.wheel_zoom.is_some() || self.has_dragged
    }

    /// Waits for a message, but only until then if the game runs. Makes use of that time.
    fn wait(&self, until: Instant) -> Result<Message, RecvTimeoutError> {
        let Some(player) = &self.player else {
            return self.receiver.recv().map_err(|_| RecvTimeoutError::Disconnected);
        };
        loop {
            profile::enter("waiting");
            match self.receiver.try_recv() {
                Ok(message) => return Ok(message),
                Err(TryRecvError::Disconnected) => return Err(RecvTimeoutError::Disconnected),
                Err(TryRecvError::Empty) => {}
            }
            let end = Instant::now() + TIDYING_STEP;
            if end + TIDYING_STEP > until || !player.lock().unwrap().collect_garbage(end) {
                profile::enter("waiting");
                return self.receiver.recv_timeout(until.saturating_duration_since(Instant::now()));
            }
        }
    }

    /// Gives memory back that was only needed to build a scene.
    fn release_memory(&mut self) {
        self.last_memory_release = Instant::now();
        if let Some(player) = &self.player {
            player.lock().unwrap().release_file_data();
        }
        allocator::release_unused();
    }

    /// Lets go of what isn't shown.
    fn release_textures(&mut self) {
        let Some(player) = &self.player else { return };
        self.next_release = Instant::now() + TEXTURE_INTERVAL;
        let mut player = player.lock().unwrap();
        if !self.in_background {
            let frames = TEXTURE_AGE * player.frame_rate();
            player.release_textures(frames as u32);
            return renderer(&mut player).execute(|_| pipeline_cache::save());
        }

        // Nothing is rendered until it's in front again.
        self.next_release += if self.is_working { WORKING_RELEASE_INTERVAL } else { Duration::from_secs(24 * 60 * 60) };
        renderer(&mut player).stop_showing();
        player.release_textures(0);
        renderer(&mut player).ask(|backend| backend.release_unused_memory());
        player.collect_all_garbage();
        drop(player);
        self.release_memory();
    }

    /// Gives back as much as possible while the game goes on, which stops for a moment. It's better than being ended by the system.
    fn save_memory(&mut self) {
        let Some(player) = &self.player else { return };
        let mut player = player.lock().unwrap();
        player.collect_all_garbage();
        let frames = SCARCE_TEXTURE_AGE * player.frame_rate();
        player.release_textures(frames as u32);
        renderer(&mut player).ask(|backend| backend.release_unused_memory());
        drop(player);
        self.release_memory();
    }

    /// There can't be a new picture as long as something is wrong with it. This has the textures made again, in case that one of
    /// them is the reason.
    fn recover_graphics(&mut self) -> Result<(), String> {
        let Some(player) = &self.player else { return Ok(()) };
        let Some(error) = self.host.take_graphics_error() else {
            self.recoveries = 0;
            return Ok(());
        };
        self.next_recovery = Instant::now() + RECOVERY_INTERVAL;
        self.recoveries += 1;
        if self.recoveries > MAX_RECOVERIES {
            // The program shows a message then, and can start the game again.
            return Err(format!("nothing can be drawn any more: {error}"));
        }

        let mut player = player.lock().unwrap();
        renderer(&mut player).stop_showing();
        player.release_textures(0);
        renderer(&mut player).ask(|backend| backend.release_unused_memory());
        // What was still going to be drawn with the old ones doesn't matter.
        self.host.take_graphics_error();
        Ok(())
    }

    pub fn close(&mut self) {
        self.vsync = None;
        self.host.end();
        // Keep the player here until its tasks have been dropped, also in case saving panics. Its destructor saves again.
        if let Some(player) = &self.player {
            player.lock().unwrap().flush_shared_objects();
        }
    }

    /// After a panic, only the thread following the screen can safely be stopped here.
    pub fn abandon(mut self) {
        let vsync = self.vsync.take();
        std::mem::forget(self);
        drop(vsync);
    }

    fn receive(&mut self, message: Message) -> Result<(), String> {
        let start = Instant::now();
        let work = match message {
            Message::Task(_) => Work::Tasks,
            Message::Event(_) | Message::Pinch(_) | Message::PinchEnd(..) | Message::Wheel(..) => Work::Input,
            Message::Ask(..) => Work::Questions,
            _ => Work::Other,
        };
        if let Some(details) = &mut self.details {
            details.begin_message(work);
        }
        self.react_to(message)?;
        if let Some(details) = &mut self.details {
            details.add(work, start);
            details.finish(start, None);
        }
        Ok(())
    }

    fn react_to(&mut self, message: Message) -> Result<(), String> {
        match message {
            Message::Event(PlayerEvent::MouseMove { x, y }) => {
                self.mouse_place = Some([x, y]);
                return Ok(());
            }
            Message::Task(_) | Message::Picture => {}
            Message::Wheel(..) if self.wheel_zoom.is_some() => {}
            // Whatever it is, it happens at that place, and it's about what the scene is going to look like
            _ => {
                self.finish_zoom();
                self.follow_mouse();
            }
        }
        match message {
            Message::Task(task) => {
                task.run();
            }
            // This was only about waking up
            Message::Picture => {}
            Message::Window(window, number, done) => {
                // The program can have taken it away again while a script was running.
                let result = self.set_window(window.filter(|_| self.host.is_current(number)));
                let _ = done.send(());
                result?;
            }
            Message::Resized => self.update_viewport(0.0),
            Message::Sides(width) => {
                self.sides = width;
                if let Some(player) = &self.player {
                    player.lock().unwrap().set_side_width(width);
                }
                self.update_viewport(0.0);
            }
            Message::Scale(scale) => {
                self.scale = scale;
                self.update_viewport(0.0);
            }
            Message::Footer(width, height) => {
                self.footer = (width, height);
                if let Some(player) = &self.player {
                    player.lock().unwrap().set_footer_height(height);
                }
                self.update_viewport(0.0);
            }
            Message::Loaded => {
                // It only notices the mode when that changes, so it has to be there first.
                if let Some(player) = &self.player {
                    player.lock().unwrap().set_fullscreen(true);
                }
            }
            Message::Background(in_background) => self.set_background(in_background),
            Message::Working(is_working) => {
                self.is_working = is_working;
                if !is_working {
                    self.countdowns = None;
                }
                self.next_tick = Instant::now();
                if self.in_background {
                    self.next_release = self.next_tick + if is_working { WORKING_RELEASE_INTERVAL } else { BACKGROUND_DELAY };
                }
            }
            Message::Volume(volume) => {
                self.volume = volume;
                self.update_volume();
            }
            Message::LowMemory => self.save_memory(),
            Message::Details(is_wanted) => {
                // The last one has to end before there's another one
                self.details = None;
                self.details = is_wanted.then(|| Details::new(&self.host.stats));
            }
            Message::Smooth(is_smooth) => {
                self.is_smooth = is_smooth;
                if let Some(player) = &self.player {
                    player.lock().unwrap().set_tracks_motion(is_smooth);
                }
            }
            // The game starts after this
            Message::Zoomable(scenes, menus) => {
                let scenes = scenes.iter().filter_map(|scene| scene.parse().ok());
                self.zoomable = (scenes.collect(), menus.parse().ok());
            }
            Message::ZoomPaused(is_paused) => {
                self.is_zoom_paused = is_paused;
                if let Some(player) = &self.player {
                    player.lock().unwrap().set_zoom_paused(is_paused);
                }
            }
            Message::Pinch(fingers) => self.pinch(fingers),
            Message::PinchEnd(fingers, is_first_up) => self.end_pinch(fingers, is_first_up),
            Message::Wheel(place, lines) => self.turn_wheel(place, lines),
            Message::Event(event) => self.handle(event),
            Message::Text(text) => {
                self.composing.clear();
                self.handle(PlayerEvent::Ime(ImeEvent::Commit(text)));
            }
            Message::Composing(text) => {
                let end = text.len();
                self.composing.clone_from(&text);
                self.handle(PlayerEvent::Ime(ImeEvent::Preedit(text, Some((end, end)))));
            }
            Message::ComposingEnd => {
                let text = std::mem::take(&mut self.composing);
                if !text.is_empty() {
                    self.handle(PlayerEvent::Ime(ImeEvent::Commit(text)));
                }
            }
            Message::Call(name, args) => {
                if let Some(player) = &self.player {
                    player.lock().unwrap().call_internal_interface(&name, args);
                }
            }
            Message::Ask(id, question) => {
                let answer = self.answer(id, &question);
                self.host.app.on_answer(id, answer.as_deref());
            }
            Message::GraphicsLost(_) | Message::Quit => unreachable!("handled by run"),
        }
        Ok(())
    }

    /// Describes something on the stage in JSON, or its parts as lines of text.
    fn answer(&mut self, id: i64, question: &Question) -> Option<String> {
        let mut player = self.player.as_ref()?.lock().unwrap();
        let answer = match question {
            Question::At(x, y) => player.inspect(|inspector| inspector.at(*x, *y).to_string()),
            Question::Record(x, y) => player.inspect(|inspector| inspector.record(*x, *y).to_string()),
            Question::Press(selector) => {
                let selector = selector.parse::<Selector>().ok()?;
                let point = player.inspect(|inspector| inspector.direct_point(&selector));
                drop(player);
                let Some([x, y]) = point else { return Some("false".into()) };
                return self.press(id, x, y);
            }
            Question::Tap { x, y, width, height } => {
                let size = player.viewport_dimensions();
                if (*width, *height) != (size.width, size.height) || x >= width || y >= height {
                    return Some("false".into());
                }
                drop(player);
                return self.press(id, f64::from(*x), f64::from(*y));
            }
            Question::Fill(selector, text) => {
                let selector = selector.parse::<Selector>().ok()?;
                if !self.can_click(id) {
                    return None;
                }
                player.inspect(|inspector| inspector.fill(&selector, text)).to_string()
            }
            Question::Hurry(texts) => {
                let skipped = self.countdowns.take().map_or(0, |last| last.skipped());
                let mut countdowns = Countdowns::new(texts.clone());
                if !texts.is_empty() {
                    player.inspect(|inspector| inspector.hurry(&mut countdowns));
                }
                let answer = serde_json::json!({ "found": countdowns.found(), "skipped": skipped });
                self.countdowns = Some(countdowns).filter(|_| !texts.is_empty());
                answer.to_string()
            }
            Question::Find(selector, keys) => find(&mut player, selector, keys).to_string(),
            Question::Outline(selector, depth) => match selector.parse::<Selector>() {
                Ok(selector) => player.inspect(|inspector| inspector.outline(&selector, *depth)),
                Err(e) => e.to_string(),
            },
            Question::Click(selector) => {
                let found = find(&mut player, selector, "");
                drop(player);
                if !self.can_click(id) {
                    return None;
                }
                if found.is_string() { found.to_string() } else { self.click(&found).to_string() }
            }
        };
        Some(answer)
    }

    /// A click is one operation on the game thread. Stopping must not leave the button held down.
    fn press(&mut self, id: i64, x: f64, y: f64) -> Option<String> {
        if !self.can_click(id) {
            return None;
        }
        // Down sets the mouse position too. Don't let a separate move open a tooltip over the button.
        let button = MouseButton::Left;
        self.handle(PlayerEvent::MouseDown { x, y, button, index: None });
        self.handle(PlayerEvent::MouseUp { x, y, button });
        Some("true".into())
    }

    fn can_click(&self, id: i64) -> bool {
        (self.is_visible() || self.is_working) && !self.is_touched && !self.host.is_cancelled(id)
    }

    /// Clicks on the first one of these that a click gets to, and returns it. Nothing else happens in the game until it's done, so
    /// that everything still is the way that it was found.
    fn click(&mut self, elements: &serde_json::Value) -> serde_json::Value {
        let elements = elements.as_array().into_iter().flatten();
        for element in elements {
            let point = &element["point"];
            let (Some(x), Some(y)) = (point[0].as_f64(), point[1].as_f64()) else { continue };
            let button = MouseButton::Left;
            self.handle(PlayerEvent::MouseMove { x, y });
            self.handle(PlayerEvent::MouseDown { x, y, button, index: None });
            self.handle(PlayerEvent::MouseUp { x, y, button });
            return element.clone();
        }
        serde_json::Value::Null
    }

    /// Does what the mouse has done since the last picture of the screen.
    fn follow_mouse(&mut self) {
        if let Some(zoom) = &mut self.wheel_zoom {
            // The player gets to know where it is after that
            if !zoom.advance() {
                return self.finish_zoom();
            }
            let fingers = zoom.fingers();
            if let Some(player) = &self.player {
                self.has_dragged |= player.lock().unwrap().pinch(fingers);
            }
        } else if let Some([x, y]) = self.mouse_place.take() {
            self.handle(PlayerEvent::MouseMove { x, y });
        }
    }

    fn handle(&mut self, event: PlayerEvent) {
        let Some(player) = &self.player else { return };
        let mut player = player.lock().unwrap();
        if matches!(event, PlayerEvent::MouseMove { .. }) {
            self.next_mouse_move = Instant::now() + MOUSE_INTERVAL;
        }
        match event {
            PlayerEvent::MouseDown { .. } | PlayerEvent::MouseUp { .. } => {
                self.touched_at = Some(self.host.stats.now());
                self.is_touched = matches!(event, PlayerEvent::MouseDown { .. });
                self.is_settled = false;
                player.set_mouse_in_stage(true);
            }
            PlayerEvent::MouseMove { .. } => {
                self.has_dragged |= self.is_touched && self.is_settled;
                player.set_mouse_in_stage(true);
            }
            PlayerEvent::MouseLeave => player.set_mouse_in_stage(false),
            _ => self.is_settled = false,
        }
        player.handle_event(event);
        drop(player);
        self.follow_focus();
    }

    /// Without a scene that can be zoomed, the second finger doesn't get in the way of the first one.
    fn pinch(&mut self, fingers: [[f64; 2]; 2]) {
        let Some(player) = &self.player else { return };
        if player.lock().unwrap().pinch(fingers) {
            self.is_touched = true;
            self.has_dragged |= self.is_settled;
            self.follow_focus();
        } else {
            let [x, y] = fingers[0];
            self.handle(PlayerEvent::MouseMove { x, y });
        }
    }

    /// What's left of the gesture is up to the other finger, unless only the first one counts.
    fn end_pinch(&mut self, fingers: [[f64; 2]; 2], is_first_up: bool) {
        let Some(player) = &self.player else { return };
        let is_zooming = player.lock().unwrap().end_pinch(fingers[usize::from(is_first_up)]);
        if !is_zooming && is_first_up {
            let [x, y] = fingers[0];
            self.handle(PlayerEvent::MouseUp { x, y, button: MouseButton::Left });
        }
    }

    /// Zooms the scene at this place, if there is one.
    fn turn_wheel(&mut self, place: [f64; 2], lines: f64) {
        if self.wheel_zoom.as_ref().is_some_and(|zoom| !zoom.is_about(place)) {
            self.finish_zoom();
        }
        let Some(player) = &self.player else { return };
        let mut player = player.lock().unwrap();
        if self.wheel_zoom.is_none() && !self.is_touched {
            let zoom = WheelZoom::new(place, player.scene_scale());
            if player.pinch(zoom.fingers()) {
                self.wheel_zoom = Some(zoom);
                self.is_touched = true;
            } else {
                // The next time, there can be a scene at that place
                player.end_pinch(place);
            }
        }
        if let Some(zoom) = &mut self.wheel_zoom {
            zoom.turn(lines * WHEEL_ZOOM.ln(), player.scene_scale());
        } else {
            drop(player);
            self.handle(PlayerEvent::MouseWheel { delta: MouseWheelDelta::Lines(lines) });
        }
    }

    fn finish_zoom(&mut self) {
        let Some(mut zoom) = self.wheel_zoom.take() else { return };
        zoom.progress = zoom.end();
        let [x, y] = zoom.place;
        if let Some(player) = &self.player {
            let mut player = player.lock().unwrap();
            player.pinch(zoom.fingers());
            player.end_pinch(zoom.place);
        }
        self.handle(PlayerEvent::MouseUp { x, y, button: MouseButton::Left });
        self.has_dragged = true;
    }

    /// A text field keeps what has been composed in it when it loses the focus, so that must not get into the next one.
    fn follow_focus(&mut self) {
        let Some(notifications) = &self.notifications else { return };
        let mut is_lost = false;
        while let Ok(PlayerNotification::ImeNotification(notification)) = notifications.try_recv() {
            is_lost |= matches!(notification, ImeNotification::ImeNotReady);
        }
        if is_lost {
            self.composing.clear();
            self.host.app.restart_typing();
        }
    }

    fn is_visible(&self) -> bool {
        self.window.is_some() && !self.in_background
    }

    /// Whether it's enough that the game goes on every now and then.
    fn is_idle(&self) -> bool {
        self.in_background && !self.is_working
    }

    fn follow_screen(&self) {
        if let Some(vsync) = &self.vsync {
            vsync.set_running(self.is_visible());
        }
    }

    fn set_window(&mut self, window: Option<Window>) -> Result<(), String> {
        self.window = window.filter(|window| window.size().is_some());
        self.follow_screen();
        let Some(size) = self.window.as_ref().and_then(Window::size) else {
            if let Some(player) = &self.player {
                // There may still be a frame on its way to the old one.
                renderer(&mut player.lock().unwrap()).stop_showing();
            }
            return Ok(());
        };
        if let (Some(player), Some(window)) = (&self.player, &self.window) {
            let mut player = player.lock().unwrap();
            // SAFETY: The window is there for as long as it's used, see `Window`.
            if let Err(e) = unsafe { renderer(&mut player).recreate_surface_unsafe(window.target(), size) } {
                self.host.app.note(&format!("can't draw any more: {e}"));
                self.window = None;
            }
        } else {
            self.start(size)?;
        }
        self.follow_screen();
        self.update_viewport(0.0);
        Ok(())
    }

    /// Starts to draw with the first one of the ways that the system has for that and that works.
    fn open_renderer(&self, size: (u32, u32)) -> Result<Renderer, String> {
        let window = self.window.as_ref().expect("there has to be something to draw on");
        let power = wgpu::PowerPreference::HighPerformance;
        for backend in platform::backends() {
            // SAFETY: See `set_window`.
            let renderer = unsafe { WgpuRenderBackend::for_window_unsafe(window.target(), size, backend, power, None) };
            let renderer = renderer.and_then(|renderer| {
                let device = renderer.device().clone();
                let host = Arc::downgrade(&self.host);
                device.on_uncaptured_error(Arc::new(move |error| {
                    if let Some(host) = Host::active(&host) {
                        host.on_graphics_error(error);
                    }
                }));
                let renderer = Renderer::new(renderer)?;
                let host = Arc::downgrade(&self.host);
                device.set_device_lost_callback(move |reason, message| {
                    if reason != wgpu::DeviceLostReason::Destroyed && let Some(host) = Host::active(&host) {
                        host.send(Message::GraphicsLost(message));
                    }
                });
                Ok(renderer)
            });
            match renderer {
                Ok(renderer) => return Ok(renderer),
                Err(e) => self.host.app.note(&format!("can't draw with {backend:?}: {e}")),
            }
        }
        Err("there's no way to draw".into())
    }

    fn start(&mut self, size: (u32, u32)) -> Result<(), String> {
        let mut renderer = self.open_renderer(size)?;
        let refresher = Arc::new(renderer.make_refresher());
        self.host.set_refresher(Some(refresher.clone()));
        let window = self.window.as_ref().expect("this is about drawing on it").id();
        self.vsync = Some(Vsync::start(window, self.host.sender.clone(), self.pictures.clone(), refresher));
        let (host, fast_cores) = (Arc::downgrade(&self.host), self.fast_cores.clone());
        renderer.execute(|_| platform::raise_priority());
        renderer.set_observer(move |picture| {
            let Some(host) = Host::active(&host) else { return };
            host.stats.on_picture(picture);
            if let Some(cores) = &fast_cores {
                cores.use_them();
            }
        });
        // The rest is several kilobytes long.
        let is_short = |line: &&str| !line.contains("features: ") && !line.starts_with("Current limits");
        let info = renderer.debug_info();
        let graphics: Vec<_> = info.lines().filter(is_short).collect();
        self.host.app.note(&format!("graphics: {}", graphics.join(", ")));

        let [regular, bold] = [&self.movie.regular_fonts, &self.movie.bold_fonts].map(|fonts| SystemFont::find(fonts));
        let names = [&regular, &bold].map(|font| font.as_ref().map_or("none".into(), |(_, path)| path.display().to_string()));
        self.host.app.note(&format!("fonts: {}", names.join(", ")));
        let ui = Ui {
            host: self.host.clone(),
            regular: regular.map(|(font, _)| font),
            bold: bold.map(|(font, _)| font),
            mouse_visible: true,
        };
        let page = self.movie.page.to_string();
        let (sender, notifications) = async_channel::unbounded();
        self.notifications = Some(notifications);
        let player = PlayerBuilder::new()
            .with_renderer(renderer)
            .with_audio(Audio::new())
            .with_navigator(Navigator { host: self.host.clone(), page: self.movie.page.clone() })
            .with_storage(Box::new(DiskStorageBackend::new(self.movie.storage.clone())))
            .with_video(ruffle_video_software::backend::SoftwareVideoBackend::new())
            .with_ui(ui)
            .with_external_interface(Box::new(Page { host: self.host.clone(), id: self.movie.id.clone() }))
            .with_notification_sender(sender)
            .with_autoplay(true)
            .with_letterbox(Letterbox::Off)
            .with_max_execution_duration(Duration::from_secs(300))
            .with_page_url(Some(page))
            .build();
        {
            let mut player = self.player.insert(player).lock().unwrap();
            // `with_autoplay` doesn't start the sound.
            player.set_is_playing(true);
            for font in [DefaultFont::Sans, DefaultFont::Serif, DefaultFont::Typewriter] {
                player.set_default_font(font, vec!["sans-serif".into()]);
            }
            player.set_mouse_in_stage(false);
            player.set_show_menu(false);
            player.set_fit_windows(true);
            let (scenes, menus) = std::mem::take(&mut self.zoomable);
            player.set_zoomable_scenes(scenes, menus);
            player.set_zoom_paused(self.is_zoom_paused);
            player.set_tracks_motion(self.is_smooth);
            player.set_side_width(self.sides);
            player.set_footer_height(self.footer.1);
            player.set_volume(if self.in_background { 0.0 } else { self.volume });
            let sender = self.host.sender.clone();
            let on_loaded = move |_: &_| {
                let _ = sender.send(Message::Loaded);
            };
            player.fetch_root_movie(self.movie.url.clone(), self.movie.parameters.clone(), Box::new(on_loaded));
        }
        (self.late_frames, self.is_busy) = (0, false);
        self.last_tick = Instant::now();
        self.next_tick = self.last_tick;
        Ok(())
    }

    /// Fits all of the game onto the screen, with the rest of that as additional room. The change makes the difference
    /// between two layouts, if the game has to notice one.
    fn update_viewport(&mut self, change: f64) {
        let Some(player) = &self.player else { return };
        let Some((width, height)) = self.window.as_ref().and_then(Window::size) else { return };
        let room = f64::from(width) - 2.0 * self.sides;
        let fitting = (room / self.movie.width).min(f64::from(height) / self.movie.height);
        // Without any room below the game, this isn't a limit because the width is zero.
        let widest = room / self.footer.0;
        player.lock().unwrap().set_viewport_dimensions(ViewportDimensions {
            width,
            height,
            scale_factor: (fitting * self.scale).min(widest) * (1.0 - change),
        });
    }

    fn set_background(&mut self, in_background: bool) {
        self.in_background = in_background;
        self.follow_screen();
        self.next_tick = Instant::now();
        self.next_mouse_move = self.next_tick + MOUSE_INTERVAL;
        self.next_release = self.next_tick + if in_background { BACKGROUND_DELAY } else { TEXTURE_INTERVAL };
        self.update_volume();
    }

    fn update_volume(&self) {
        if let Some(player) = &self.player {
            player.lock().unwrap().set_volume(if self.in_background { 0.0 } else { self.volume });
        }
    }

    /// Hands over how the game looks now to the drawing thread.
    fn show(&mut self, timing: FrameTiming) {
        self.has_dragged = false;
        self.last_shown = self.pictures.current();
        let Some(player) = self.player.as_ref().filter(|_| self.window.is_some()) else { return };
        let start = Instant::now();
        let separate = self.details.as_mut().is_some_and(|details| details.begin("draw", 0));
        let mut player = player.lock().unwrap();
        renderer(&mut player).set_timing(timing);
        if let Some(touched_at) = self.touched_at.take() {
            *self.host.stats.touch.lock().unwrap() = Some((touched_at, renderer(&mut player).frames() + 1));
        }
        player.render();
        drop(player);
        self.pictures.finish();
        if let Some(details) = &mut self.details {
            details.add(Work::Showing, start);
            if separate {
                details.finish(start, None);
            }
        }
    }

    fn tick(&mut self) -> Result<(), String> {
        self.follow_mouse();
        if self.has_dragged && platform::SHOWS_DRAGS_BEFORE_FRAMES {
            self.show(FrameTiming::Same);
        }
        let (Some(player), host) = (self.player.clone(), self.host.clone()) else { return Ok(()) };
        let stats = &host.stats;
        let start = Instant::now();
        let start_time = stats.now();
        stats.busy_since.store(start_time, Ordering::Relaxed);
        if let Some(details) = &mut self.details {
            details.begin("tick", player.lock().unwrap().work_done());
        }
        if let Some(cores) = self.fast_cores.as_ref().filter(|_| !self.is_idle()) {
            cores.use_them();
        }

        if (self.in_background || platform::STAYS_CONNECTED) && start >= self.next_mouse_move {
            self.next_mouse_move = start + MOUSE_INTERVAL;
            // Back and forth, too far away from the game to point at anything.
            self.mouse_x = if self.mouse_x == -10_000.0 { -20_000.0 } else { -10_000.0 };
            player.lock().unwrap().handle_event(PlayerEvent::MouseMove { x: self.mouse_x, y: -10_000.0 });
        }

        let (needs_render, frames) = {
            let mut player = player.lock().unwrap();
            let mut passed = start.saturating_duration_since(self.last_tick);
            if !self.is_idle() {
                // Frames that are overdue follow one by one, so that all of them can be seen.
                passed = passed.min(Duration::from_secs_f64(1.0 / player.frame_rate()));
            }
            self.last_tick += passed;
            if let Some(earliest) = start.checked_sub(MAX_BACKLOG)
                && self.last_tick < earliest
            {
                player.skip_frames(earliest - self.last_tick);
                self.last_tick = earliest;
            }
            let frames_before = player.frames_run();
            player.tick(FloatDuration::from_secs(passed.as_secs_f64()));
            if let Some(countdowns) = self.countdowns.as_mut().filter(|_| start >= self.next_hurry) {
                self.next_hurry = start + HURRY_INTERVAL;
                player.inspect(|inspector| inspector.hurry(countdowns));
            }
            (player.needs_render(), player.frames_run().wrapping_sub(frames_before))
        };
        self.note_work(Work::Scripts, start);
        self.is_settled |= frames > 0;
        if self.is_visible() && (needs_render || self.has_dragged) {
            let rate = player.lock().unwrap().frame_rate();
            let interval = Duration::from_secs_f64(1.0 / rate);
            self.show(match frames {
                0 => FrameTiming::Same,
                _ if self.touched_at.is_some() || self.has_dragged => FrameTiming::Urgent(interval),
                _ => FrameTiming::Next(interval),
            });
        }

        let mut player = player.lock().unwrap();
        if let Some(audio) = <dyn Any>::downcast_mut::<Audio>(player.audio_mut()) {
            audio.keep_alive();
        }
        // On slow phones, there can be no time left for this between two frames
        let tidying_start = Instant::now();
        player.collect_garbage(tidying_start + TIDYING_STEP);
        stats.frame_rate.store(player.frame_rate().to_bits(), Ordering::Relaxed);
        stats.frames.fetch_add(frames.into(), Ordering::Relaxed);
        stats.frame_time.fetch_add((stats.now() - start_time) as u64, Ordering::Relaxed);
        stats.busy_since.store(0, Ordering::Relaxed);

        let end = Instant::now();
        self.next_tick =
            if self.is_idle() { end + BACKGROUND_INTERVAL } else { self.last_tick + player.time_til_next_frame() };
        if frames > 0 {
            let is_late = self.next_tick <= end;
            self.late_frames = if is_late { LATE_FRAMES.min(self.late_frames + 1) } else { self.late_frames.saturating_sub(1) };
            if self.late_frames == if self.is_busy { 0 } else { LATE_FRAMES } {
                self.is_busy = !self.is_busy;
                player.set_busy(self.is_busy);
            }
        }
        if let Some(details) = &mut self.details {
            details.add(Work::Garbage, tidying_start);
            details.finish(start, Some((frames, &mut player)));
        }
        drop(player);
        self.follow_focus();

        if end >= self.next_recovery {
            self.recover_graphics()?;
        }
        if end >= self.next_release {
            self.release_textures();
        }

        // The game moves its parts to the edges when its size changes, but some that it adds afterwards stay where they
        // would be in the original size.
        if end.duration_since(start) > LONG_FRAME {
            self.layouts = LAYOUT_DELAYS.map(|delay| end + delay).to_vec();
            if end.duration_since(self.last_memory_release) > RELEASE_INTERVAL {
                self.release_memory();
            }
        }
        if self.layouts.first().is_some_and(|due| end >= *due) {
            self.layouts.remove(0);
            self.update_viewport(0.003);
            self.update_viewport(0.0);
            if self.layouts.is_empty() {
                self.release_memory();
            }
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn presence_matches_a_full_search_without_describing_results() {
        let movie = ruffle_core::tag_utils::SwfMovieData::empty(10, None);
        let player = PlayerBuilder::new().with_movie(movie).build();
        let mut player = player.lock().unwrap();
        assert_eq!(find(&mut player, "*", "?"), true);
        assert_eq!(find(&mut player, "#absent", "?"), false);
        for selector in ["*", "#absent", "#absent, *", "*:clickable", "*:nth(2)"] {
            let found = find(&mut player, selector, "");
            assert_eq!(find(&mut player, selector, "?"), !found.as_array().unwrap().is_empty());
        }
        let error = find(&mut player, "#?", "");
        assert!(error.is_string());
        assert_eq!(find(&mut player, "#?", "?"), error);
    }

    #[test]
    fn the_wheel_zooms_by_as_much_as_it_was_turned() {
        let turn = |first: f64, turns: &[f64]| {
            let (mut zoom, mut scale) = (WheelZoom::new([0.0, 0.0], first), first);
            for lines in turns {
                zoom.turn(lines * WHEEL_ZOOM.ln(), scale);
                zoom.progress = zoom.end();
                scale = (first * zoom.progress.exp()).clamp(0.4, 2.0);
            }
            (scale * 1e6).round() / 1e6
        };
        assert_eq!(turn(1.0, &[1.0, 1.0]), 1.21);
        assert_eq!(turn(1.0, &[0.1; 10]), 1.1, "Small steps get away from the usual size, too");
        assert_eq!(turn(1.15, &[-1.0]), 1.0, "It gets exactly to that if it's close");
        assert_eq!(turn(1.9, &[5.0, -1.0]), 1.818182, "Nothing was done beyond the limit that would have to be undone first");
    }
}
