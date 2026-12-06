//! The 5-function C API (`include/iroh_bridge.h`) consumed via cinterop on iOS.

use std::ptr::null_mut;

pub const PB_SYNC_TIMEOUT: i32 = 0;
pub const PB_SYNC_EVENT: i32 = 1;
pub const PB_SYNC_CLOSED: i32 = 2;
pub const PB_SYNC_OK: i32 = 0;
pub const PB_SYNC_ERROR: i32 = -1;

/// Bytes owned by Rust and returned from `pb_sync_*`; must be freed with [pb_sync_bytes_free].
#[repr(C)]
pub struct PbSyncBytes {
    pub data: *mut u8,
    pub length: usize,
}

fn into_sync_bytes(vec: Vec<u8>) -> PbSyncBytes {
    let boxed = vec.into_boxed_slice();
    let length = boxed.len();
    PbSyncBytes { data: Box::into_raw(boxed).cast(), length }
}

unsafe fn slice_from_raw<'a>(ptr: *const u8, len: usize) -> &'a [u8] {
    if ptr.is_null() || len == 0 { &[] } else { unsafe { std::slice::from_raw_parts(ptr, len) } }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pb_sync_node_create(config_cbor: *const u8, config_len: usize, out_reply: *mut PbSyncBytes) -> i32 {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| unsafe {
        if out_reply.is_null() {
            return PB_SYNC_ERROR;
        }
        let reply = crate::node::create(slice_from_raw(config_cbor, config_len));
        *out_reply = into_sync_bytes(reply);
        PB_SYNC_OK
    }));
    result.unwrap_or(PB_SYNC_ERROR)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pb_sync_send_command(
    node: u64,
    cmd_cbor: *const u8,
    cmd_len: usize,
    out_reply: *mut PbSyncBytes,
) -> i32 {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| unsafe {
        if out_reply.is_null() {
            return PB_SYNC_ERROR;
        }
        let reply = crate::node::send_command(node, slice_from_raw(cmd_cbor, cmd_len));
        *out_reply = into_sync_bytes(reply);
        PB_SYNC_OK
    }));
    result.unwrap_or(PB_SYNC_ERROR)
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pb_sync_poll_event(node: u64, timeout_ms: i64, out_event: *mut PbSyncBytes) -> i32 {
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| unsafe {
        if out_event.is_null() {
            return PB_SYNC_ERROR;
        }
        *out_event = PbSyncBytes { data: null_mut(), length: 0 };
        match crate::node::poll_event(node, timeout_ms) {
            crate::node::PollResult::Event(bytes) => {
                *out_event = into_sync_bytes(bytes);
                PB_SYNC_EVENT
            }
            crate::node::PollResult::Timeout => PB_SYNC_TIMEOUT,
            crate::node::PollResult::Closed => PB_SYNC_CLOSED,
        }
    }));
    result.unwrap_or(PB_SYNC_ERROR)
}

#[unsafe(no_mangle)]
pub extern "C" fn pb_sync_node_destroy(node: u64) {
    let _ = std::panic::catch_unwind(|| {
        crate::node::destroy(node);
    });
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn pb_sync_bytes_free(bytes: PbSyncBytes) {
    if !bytes.data.is_null() {
        drop(unsafe { Box::from_raw(std::ptr::slice_from_raw_parts_mut(bytes.data, bytes.length)) });
    }
}
