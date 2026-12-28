//! Finds out where a thread spends its time within the library, for as long as somebody wants to know. The addresses only mean something
//! along with the symbols of the same version, which tell the functions that they belong to.

use libc::{c_int, c_void};
use std::collections::HashMap;
use std::ffi::CStr;
use std::fmt::Write;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::{cmp, mem, ptr};

/// How long the thread has to work until it's looked at again, in nanoseconds. Most phones take a few times as long.
const INTERVAL: libc::c_long = 1_000_000;

const MAX_SAMPLES: usize = 12_000;
static SAMPLES: [AtomicUsize; MAX_SAMPLES] = [const { AtomicUsize::new(0) }; MAX_SAMPLES];
static COUNT: AtomicUsize = AtomicUsize::new(0);

/// How many places a report has. The rest are only there a few times each.
const MAX_PLACES: usize = 500;

/// Addresses that are this close to each other count as the same place.
const PLACE_SIZE: usize = 16;

/// This interrupts the thread anywhere, so there isn't much that it can do.
extern "C" fn on_signal(_: c_int, _: *mut libc::siginfo_t, context: *mut c_void) {
    // SAFETY: That's what comes along with the signal.
    let registers = unsafe { &(*context.cast::<libc::ucontext_t>()).uc_mcontext };
    #[cfg(target_arch = "aarch64")]
    let address = registers.pc as usize;
    #[cfg(target_arch = "x86_64")]
    let address = registers.gregs[libc::REG_RIP as usize] as usize;
    if let Some(sample) = SAMPLES.get(COUNT.fetch_add(1, Ordering::Relaxed)) {
        sample.store(address, Ordering::Relaxed);
    }
}

pub struct Samples(libc::timer_t);

impl Samples {
    /// Begins to look at the current thread.
    pub fn start() -> Option<Self> {
        // SAFETY: All of these structures consist of numbers that can be zero.
        unsafe {
            let mut action: libc::sigaction = mem::zeroed();
            action.sa_sigaction = on_signal as *const () as usize;
            action.sa_flags = libc::SA_SIGINFO | libc::SA_RESTART | libc::SA_ONSTACK;
            if libc::sigaction(libc::SIGPROF, &action, ptr::null_mut()) != 0 {
                return None;
            }
            let mut event: libc::sigevent = mem::zeroed();
            event.sigev_notify = libc::SIGEV_THREAD_ID;
            event.sigev_signo = libc::SIGPROF;
            event.sigev_notify_thread_id = libc::gettid();
            let mut timer = mem::zeroed();
            // As long as the thread waits for something, it isn't disturbed
            if libc::timer_create(libc::CLOCK_THREAD_CPUTIME_ID, &mut event, &mut timer) != 0 {
                return None;
            }
            let interval = libc::timespec { tv_sec: 0, tv_nsec: INTERVAL };
            libc::timer_settime(timer, 0, &libc::itimerspec { it_interval: interval, it_value: interval }, ptr::null_mut());
            COUNT.store(0, Ordering::Relaxed);
            Some(Self(timer))
        }
    }

    /// Lists the places where the thread was since the last time, each with how often it was there.
    pub fn report(&mut self) -> String {
        let count = COUNT.swap(0, Ordering::Relaxed);
        let (mut own, mut others) = (HashMap::<usize, u32>::new(), HashMap::<String, u32>::new());
        let base = library_at(on_signal as *const () as usize).map(|library| library.dli_fbase as usize);
        for sample in &SAMPLES[..count.min(MAX_SAMPLES)] {
            let address = sample.load(Ordering::Relaxed);
            match library_at(address) {
                Some(library) if Some(library.dli_fbase as usize) == base => {
                    *own.entry((address - library.dli_fbase as usize) / PLACE_SIZE * PLACE_SIZE).or_default() += 1;
                }
                library => *others.entry(library.map_or_else(|| "elsewhere".into(), |library| describe(&library))).or_default() += 1,
            }
        }
        let mut text = format!("{count} samples of the game's thread, by their places in the library:");
        for (place, times) in most(own) {
            let _ = write!(text, " {place:x}:{times}");
        }
        text += "\n    in other libraries:";
        for (name, times) in most(others) {
            let _ = write!(text, " {name}:{times}");
        }
        text
    }
}

fn most<T: Ord>(places: HashMap<T, u32>) -> impl Iterator<Item = (T, u32)> {
    let mut places: Vec<_> = places.into_iter().collect();
    places.sort_unstable_by_key(|(_, times)| cmp::Reverse(*times));
    places.into_iter().take(MAX_PLACES)
}

fn library_at(address: usize) -> Option<libc::Dl_info> {
    // SAFETY: Any address will do, and there's nothing in the structure that can't be zero.
    unsafe {
        let mut library = mem::zeroed();
        (libc::dladdr(address as *const c_void, &mut library) != 0).then_some(library)
    }
}

/// Its name, along with that of the function if that's known.
fn describe(library: &libc::Dl_info) -> String {
    let [file, function] = [library.dli_fname, library.dli_sname].map(|name| {
        // SAFETY: Names stay for as long as the library does, and nothing unloads them.
        if name.is_null() { "".into() } else { unsafe { CStr::from_ptr(name) }.to_string_lossy() }
    });
    format!("{}/{function}", file.rsplit('/').next().unwrap_or_default())
}

impl Drop for Samples {
    fn drop(&mut self) {
        // What happens for the signal stays the same. There could still be one on its way, which would end the app otherwise.
        // SAFETY: Nothing uses it after this.
        unsafe { libc::timer_delete(self.0) };
    }
}
