//! Has mimalloc allocate the memory.

use libmimalloc_sys as mi;
use std::alloc::{GlobalAlloc, Layout};
use std::ptr;

/// The crate `mimalloc` has the same, but always asks for a certain alignment. For most sizes, that leads to larger blocks
/// than necessary, such as 64 bytes instead of 48.
pub struct Allocator;

/// Whether every block of that size has the alignment.
fn is_always_aligned(size: usize, align: usize) -> bool {
    align <= 8 || (align <= 16 && size >= 16)
}

// SAFETY: All of the functions are meant to be used in this way.
unsafe impl GlobalAlloc for Allocator {
    #[inline]
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        let (size, align) = (layout.size(), layout.align());
        if is_always_aligned(size, align) {
            unsafe { mi::mi_malloc(size) }.cast()
        } else {
            unsafe { mi::mi_malloc_aligned(size, align) }.cast()
        }
    }

    #[inline]
    unsafe fn alloc_zeroed(&self, layout: Layout) -> *mut u8 {
        let (size, align) = (layout.size(), layout.align());
        if is_always_aligned(size, align) {
            unsafe { mi::mi_zalloc(size) }.cast()
        } else {
            unsafe { mi::mi_zalloc_aligned(size, align) }.cast()
        }
    }

    #[inline]
    unsafe fn dealloc(&self, block: *mut u8, _: Layout) {
        unsafe { mi::mi_free(block.cast()) };
    }

    #[inline]
    unsafe fn realloc(&self, block: *mut u8, layout: Layout, size: usize) -> *mut u8 {
        let align = layout.align();
        if is_always_aligned(size, align) {
            unsafe { mi::mi_realloc(block.cast(), size) }.cast()
        } else {
            unsafe { mi::mi_realloc_aligned(block.cast(), size, align) }.cast()
        }
    }
}

/// Describes how much memory it has got from the system, in megabytes.
pub fn describe() -> String {
    let [mut size, mut peak, mut faults] = [0; 3];
    let no = ptr::null_mut;
    // SAFETY: This only fills in what there's a place for.
    unsafe { mi::mi_process_info(no(), no(), no(), no(), no(), &mut size, &mut peak, &mut faults) };
    format!("allocator: {} (max {}), {faults} page faults so far", size >> 20, peak >> 20)
}

/// Gives memory back to the system that isn't used.
pub fn release_unused() {
    // SAFETY: This can be called at any time.
    unsafe { mi::mi_collect(true) };
}
