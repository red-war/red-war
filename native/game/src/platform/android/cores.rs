//! Chooses which processor cores the game runs on.

use std::fs;

/// Lets the current thread go first if there's not enough time for all of them, like those of Android that draw.
pub fn raise_priority() {
    const URGENT_DISPLAY: i32 = -8;
    // SAFETY: This only concerns the thread, which is what 0 stands for.
    if unsafe { libc::setpriority(libc::PRIO_PROCESS, 0, URGENT_DISPLAY) } != 0 {
        log::warn!("Can't raise the priority: {}", std::io::Error::last_os_error());
    }
}

/// The fastest cores of the phone.
pub struct FastCores(libc::cpu_set_t);

impl FastCores {
    pub fn find() -> Option<Self> {
        let speeds: Vec<u64> = (0..libc::CPU_SETSIZE as usize)
            .map_while(|core| fs::read_to_string(format!("/sys/devices/system/cpu/cpu{core}/cpufreq/cpuinfo_max_freq")).ok())
            .map(|speed| speed.trim().parse().unwrap_or_default())
            .collect();
        // Some phones have a single core that is faster than all others, which other threads want to use as well.
        let mut sorted = speeds.clone();
        sorted.sort_unstable_by(|a, b| b.cmp(a));
        let limit = *sorted.get(1)?;
        if limit == *sorted.last()? {
            return None;
        }
        // SAFETY: This is plain data, and zero stands for an empty set.
        let mut cores: libc::cpu_set_t = unsafe { std::mem::zeroed() };
        for (core, _) in speeds.iter().enumerate().filter(|(_, speed)| **speed >= limit) {
            // SAFETY: The number of cores is within the size of the set.
            unsafe { libc::CPU_SET(core, &mut cores) };
        }
        Some(Self(cores))
    }

    /// Has the current thread run on these cores only, until Android decides otherwise. It does so whenever the app comes to
    /// the front or leaves.
    ///
    /// Phones prefer slow cores, and run even the fast ones at a low speed, for threads that aren't busy all the time. The
    /// game's thread often waits for the graphics processor, so it looks like one of those although each frame is late.
    pub fn use_them(&self) {
        // SAFETY: The call only reads the set.
        if unsafe { libc::sched_setaffinity(0, size_of::<libc::cpu_set_t>(), &self.0) } != 0 {
            log::warn!("Can't choose processor cores: {}", std::io::Error::last_os_error());
        }
    }
}
