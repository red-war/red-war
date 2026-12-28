//! Takes down how well the game runs, in more detail than `Stats`, for as long as somebody wants to know why it's slow.

use crate::host::Stats;
use crate::platform::Samples;
use ruffle_core::{Player, profile};
use ruffle_render_wgpu::counts::{self, Counts};
use std::fmt::{self, Display, Write};
use std::time::{Duration, Instant, SystemTime};

const INTERVAL: Duration = Duration::from_secs(1);
const SLOW: Duration = Duration::from_millis(100);

/// One tick (including draws and collection) or one incoming message, not the entire reporting interval.
struct Span {
    name: &'static str,
    cpu: Option<Duration>,
    work: u64,
    before: [Duration; NAMES.len()],
}

/// How many of those it takes until there's something about the scripts, the stage and the memory. It's more to read, and takes a moment.
const ROUNDS: u32 = 10;

/// The first time, that comes sooner.
const FIRST_ROUND: u32 = 2;

/// Something that happens several times.
#[derive(Default)]
struct Times {
    count: u32,
    total: Duration,
    longest: Duration,
}

impl Times {
    fn add(&mut self, time: Duration) {
        self.count += 1;
        self.total += time;
        self.longest = self.longest.max(time);
    }
}

fn milliseconds(time: Duration) -> f64 {
    time.as_secs_f64() * 1_000.0
}

impl Display for Times {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let average = milliseconds(self.total) / f64::from(self.count.max(1));
        write!(f, "{} x {average:.1} (max {:.1})", self.count, milliseconds(self.longest))
    }
}

/// What the game's thread does, other than waiting.
#[derive(Clone, Copy)]
pub enum Work {
    /// The game has gone on, with its scripts and timers and what came from the server.
    Scripts,

    /// It has told the drawing thread how everything looks.
    Showing,
    Garbage,

    /// Something was done with the mouse or the keyboard.
    Input,

    /// The program has asked something, such as where a button is.
    Questions,

    /// Something that was downloaded has been read, for example.
    Tasks,
    Other,
}

const NAMES: [&str; 7] = ["scripts", "showing", "garbage", "input", "questions", "tasks", "other"];

pub struct Details {
    start: Instant,
    round: u32,
    works: [Times; NAMES.len()],

    /// How long each frame has taken along with everything that belongs to it, in milliseconds.
    frames: Vec<u32>,
    span: Option<Span>,
    slow: String,

    /// What there had been until then.
    last_pictures: [i64; 2],
    last_work: u64,

    /// Where the thread is within the library, if the system can tell.
    samples: Option<Samples>,
}

impl Details {
    /// Has to be called on the thread of the game.
    pub fn new(stats: &Stats) -> Self {
        counts::set_wanted(true);
        profile::start();
        Self {
            start: Instant::now(),
            round: ROUNDS - FIRST_ROUND,
            works: Default::default(),
            frames: Vec::new(),
            span: None,
            slow: String::new(),
            last_pictures: pictures_of(stats),
            last_work: u64::MAX,
            samples: Samples::start(),
        }
    }

    pub fn add(&mut self, work: Work, start: Instant) {
        self.works[work as usize].add(start.elapsed());
    }

    pub fn begin_message(&mut self, work: Work) {
        self.begin(NAMES[work as usize], 0);
    }

    /// A separate draw can also happen between two ticks, for example when dragging the map.
    pub fn begin(&mut self, name: &'static str, work: u64) -> bool {
        if self.span.is_some() {
            return false;
        }
        self.span = Some(Span { name, cpu: crate::platform::thread_cpu(), work, before: self.works.each_ref().map(|times| times.total) });
        counts::take_waits();
        profile::begin_span(name);
        true
    }

    pub fn finish(&mut self, start: Instant, tick: Option<(u32, &mut Player)>) {
        let Some(span) = self.span.take() else { return };
        let elapsed = start.elapsed();
        if let Some((frames, _)) = &tick
            && *frames > 0
        {
            self.frames.push(elapsed.as_millis() as u32);
        }
        if elapsed < SLOW {
            profile::end_span(false);
            return;
        }
        let since_epoch = SystemTime::now().duration_since(SystemTime::UNIX_EPOCH).unwrap_or_default();
        let cpu = span.cpu.zip(crate::platform::thread_cpu()).and_then(|(a, b)| b.checked_sub(a));
        let waits = counts::take_waits();
        let report = profile::end_span(true);
        let _ = write!(
            self.slow,
            "\nslow {}: {:.1} ms, startUnixMs={}",
            span.name,
            milliseconds(elapsed),
            since_epoch.saturating_sub(elapsed).as_millis()
        );
        if let Some((frames, player)) = tick {
            let work = player.work_done().saturating_sub(span.work);
            let _ = write!(self.slow, ", frames={frames}, lastFrame={}, {work} calls and branches", player.frames_run());
        }
        if let Some(cpu) = cpu {
            // Windows accounts CPU time in scheduler ticks. It can round past wall time.
            let _ = write!(self.slow, ", thread CPU ~{:.1} ms", milliseconds(cpu));
        }
        for (index, before) in span.before.into_iter().enumerate() {
            let duration = self.works[index].total - before;
            if !duration.is_zero() {
                let _ = write!(self.slow, " | {} {:.1}", NAMES[index], milliseconds(duration));
            }
        }
        let _ =
            write!(self.slow, " | drawing waits (ms): queue {:.1}, reply {:.1}{report}", milliseconds(waits.queue), milliseconds(waits.answer));
    }

    /// Whether it's time for `describe`.
    pub fn is_due(&self) -> bool {
        self.start.elapsed() >= INTERVAL
    }

    /// Describes everything since the last time, with all times in milliseconds. `describe_memory` tells what the graphics processor has.
    pub fn describe(&mut self, stats: &Stats, player: &mut Player, describe_memory: impl FnOnce(&mut Player) -> String) -> String {
        let start = Instant::now();
        let seconds = (start - self.start).as_secs_f64();
        self.start = start;
        let (pictures, work) = (pictures_of(stats), player.work_done());
        let [count, time] = [0, 1].map(|i| pictures[i] - self.last_pictures[i]);
        let done = work.saturating_sub(self.last_work);
        (self.last_pictures, self.last_work) = (pictures, work);

        let frames = std::mem::take(&mut self.frames);
        let mut text = format!("{:.1} frames/s of {:.0}: ", frames.len() as f64 / seconds, player.frame_rate());
        let list: Vec<_> = frames.iter().map(u32::to_string).collect();
        text += &list.join(" ");
        for (name, times) in NAMES.iter().zip(std::mem::take(&mut self.works)) {
            if times.count > 0 {
                let _ = write!(text, " | {name} {times}");
            }
        }
        let _ = write!(text, " | {:.0} thousand calls and branches per frame\n    ", done as f64 / 1_000.0 / frames.len().max(1) as f64);

        let drawn = counts::take();
        let each = |amount: f64| amount / (count.max(1) as f64);
        let Counts { passes, draws, instances, filters, .. } = drawn;
        let _ = write!(
            text,
            "{:.1} pictures/s, {:.1} each with {:.1} until there was something to draw on; {:.1} draw start to completion callback (max {:.1}); \
             {:.1} passes, {:.1} filters, {:.0} draws of {:.0} things; {} new textures, {:.2} MB of pictures",
            count as f64 / seconds,
            each(time as f64 / 1_000.0),
            each(milliseconds(drawn.waiting_time)),
            milliseconds(drawn.gpu_time) / f64::from(drawn.measured.max(1)),
            milliseconds(drawn.longest_gpu_time),
            each(passes.into()),
            each(filters.into()),
            each(draws.into()),
            each(instances.into()),
            drawn.new_textures,
            drawn.uploads as f64 / 1e6,
        );

        let surface = [drawn.configure, drawn.acquire, drawn.submit, drawn.present];
        if !self.slow.is_empty() || surface.iter().any(|&time| time >= Duration::from_millis(5)) {
            let [configure, acquire, submit, present] = surface.map(milliseconds);
            let _ = write!(
                text,
                "\n    surface interval maxima (ms): configure {configure:.1}, acquire {acquire:.1}, submit {submit:.1}, present {present:.1}"
            );
        }
        text += &self.slow;
        self.slow.clear();

        self.round += 1;
        if self.round >= ROUNDS {
            self.round = 0;
            profile::enter("details");
            let _ = write!(text, "\n{}\n{}{}", describe_memory(player), player.census(), profile::report());
            if let Some(samples) = &mut self.samples {
                let _ = writeln!(text, "{}", samples.report());
            }
            let _ = write!(text, "all of this took {:.1} ms", milliseconds(start.elapsed()));
        }
        text
    }
}

impl Drop for Details {
    fn drop(&mut self) {
        counts::set_wanted(false);
        profile::stop();
    }
}

/// How many there have been, and how long all of them took in microseconds.
fn pictures_of(stats: &Stats) -> [i64; 2] {
    let values = stats.values();
    [values[0], values[1]]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_slow_message_has_its_own_work_even_without_a_frame() {
        let mut details = Details::new(&Stats::default());
        details.begin_message(Work::Input);
        details.add(Work::Input, Instant::now());
        details.finish(Instant::now(), None);
        assert!(details.slow.is_empty());

        details.begin_message(Work::Tasks);
        assert!(!details.begin("draw", 0));
        let start = Instant::now() - SLOW;
        details.add(Work::Tasks, start);
        details.finish(start, None);
        assert!(details.slow.contains("slow tasks:"));
        assert!(details.slow.contains(" | tasks "));
        assert!(!details.slow.contains("input"));
        assert!(details.frames.is_empty());
        assert_eq!(details.works[Work::Input as usize].count, 1);
    }
}
