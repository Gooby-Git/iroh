// SPDX-License-Identifier: LGPL-3.0-only
// Copyright (C) 2026 the Iroh authors.
//! VL-5 JNI vs FFM A/B (feature `ffi-bench`, never in a shipped build): the residency read path as plain C entry points
//! for `java.lang.foreign` downcalls, same work and same return convention as the JNI `storeGetPackedInto`.

use crate::cell::Key;
use crate::jni::store;
use std::panic::{catch_unwind, AssertUnwindSafe};

/// Returned for an IO error or a panic (the JNI path throws instead).
pub const FFI_ERROR: i32 = i32::MIN;

/// Crossing cost only (the FFM twin of JNI `abi()`).
#[no_mangle]
pub extern "C" fn iroh_lod_ffi_abi() -> i32 {
    crate::ABI
}

/// The packed section into `[dst, dst + capacity)`: its length; -1 when not stored; `-(needed) - 2` when too small;
/// `FFI_ERROR` on an IO error or panic.
#[no_mangle]
pub extern "C" fn iroh_lod_ffi_get_packed_into(h: i64, key: i64, uniform_too: i32, dst: *mut u8, capacity: i32) -> i32 {
    if h == 0 || dst.is_null() || capacity < 0 {
        return FFI_ERROR;
    }
    let r = catch_unwind(AssertUnwindSafe(|| {
        let out = unsafe { std::slice::from_raw_parts_mut(dst, capacity as usize) };
        store(h).get_packed_into(Key::unpack(key), uniform_too != 0, out)
    }));
    match r {
        Ok(Ok(None)) => -1,
        Ok(Ok(Some(n))) if n <= capacity as usize => n as i32,
        Ok(Ok(Some(n))) => -(n as i32) - 2,
        _ => FFI_ERROR,
    }
}
