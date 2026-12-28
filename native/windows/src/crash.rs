//! Writes down where the program was when it crashed. With the symbols of the same build, that tells which function it was in.

use std::ffi::c_void;
use std::fmt::Write;
use windows::Win32::Foundation::HMODULE;
use windows::Win32::System::Diagnostics::Debug::{EXCEPTION_POINTERS, RtlCaptureStackBackTrace, SetUnhandledExceptionFilter};
use windows::Win32::System::LibraryLoader::{
    GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS, GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT, GetModuleFileNameW, GetModuleHandleExW,
};
use windows::core::PCWSTR;

/// Windows can't go through more of them at once.
const MOST_FRAMES: usize = 62;

pub fn watch() {
    // SAFETY: The function is there for as long as the program.
    unsafe { SetUnhandledExceptionFilter(Some(on_crash)) };
}

/// The name of the library that the address is in, and where within that.
fn describe(address: *const c_void) -> String {
    let mut module = HMODULE::default();
    let flags = GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT;
    // SAFETY: The address doesn't have to be valid.
    if unsafe { GetModuleHandleExW(flags, PCWSTR(address.cast()), &mut module) }.is_err() {
        return format!("{address:?}");
    }
    let mut path = [0; 512];
    // SAFETY: The module is there, since the program is running code of it.
    let length = unsafe { GetModuleFileNameW(Some(module), &mut path) } as usize;
    let path = String::from_utf16_lossy(&path[..length]);
    let name = path.rsplit('\\').next().unwrap_or_default();
    format!("{name}+{:#x}", address as usize - module.0 as usize)
}

unsafe extern "system" fn on_crash(info: *const EXCEPTION_POINTERS) -> i32 {
    // SAFETY: Windows has filled this in.
    let (code, address) = unsafe {
        let record = &*(*info).ExceptionRecord;
        (record.ExceptionCode.0, record.ExceptionAddress)
    };
    let thread = std::thread::current();
    let mut text = format!("CRASH {code:08x} at {} in thread {}", describe(address), thread.name().unwrap_or("unnamed"));
    let mut frames = [std::ptr::null_mut(); MOST_FRAMES];
    // SAFETY: There's room for as many.
    let count = unsafe { RtlCaptureStackBackTrace(0, &mut frames, None) };
    for frame in &frames[..count.into()] {
        let _ = write!(text, "\n  {}", describe(*frame));
    }
    eprintln!("{text}");
    // The program still ends the way that it would have without this
    0
}
