//! JNI bindings for `io.github.valerioisufi.pageboard.sync.iroh.SyncNativeJni` (Android and desktop JVM).

use std::ptr::null_mut;

use jni_sys::{JNIEnv, jbyteArray, jlong, jobject};

fn caught<T>(fallback: T, body: impl FnOnce() -> T) -> T {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(body)).unwrap_or(fallback)
}

unsafe fn bytes(env: *mut JNIEnv, array: jbyteArray) -> Vec<u8> {
    if array.is_null() {
        return Vec::new();
    }
    unsafe {
        let length = ((**env).v1_1.GetArrayLength)(env, array).max(0) as usize;
        let mut bytes = vec![0u8; length];
        ((**env).v1_1.GetByteArrayRegion)(env, array, 0, length as i32, bytes.as_mut_ptr().cast());
        bytes
    }
}

unsafe fn new_bytes(env: *mut JNIEnv, value: &[u8]) -> jbyteArray {
    unsafe {
        let array = ((**env).v1_1.NewByteArray)(env, value.len() as i32);
        if !array.is_null() {
            ((**env).v1_1.SetByteArrayRegion)(env, array, 0, value.len() as i32, value.as_ptr().cast());
        }
        array
    }
}

#[cfg(target_os = "android")]
static ANDROID_INIT: std::sync::Once = std::sync::Once::new();

#[cfg(target_os = "android")]
unsafe fn init_android_once(env: *mut JNIEnv, context: jobject) {
    ANDROID_INIT.call_once(|| unsafe {
        let mut vm: *mut jni_sys::JavaVM = null_mut();
        if ((**env).v1_1.GetJavaVM)(env, &mut vm) != 0 {
            return;
        }
        // Kept for the life of the process
        let context = ((**env).v1_1.NewGlobalRef)(env, context);
        iroh::dns::install_android_jni_context(vm.cast(), context.cast());
    });
}

#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_io_github_valerioisufi_pageboard_sync_iroh_SyncNativeJni_initAndroid(
    env: *mut JNIEnv,
    _this: jobject,
    context: jobject,
) {
    caught((), || unsafe { init_android_once(env, context) })
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_io_github_valerioisufi_pageboard_sync_iroh_SyncNativeJni_nodeCreate(
    env: *mut JNIEnv,
    _this: jobject,
    config_cbor: jbyteArray,
) -> jbyteArray {
    let config = unsafe { bytes(env, config_cbor) };
    caught(null_mut(), || {
        let reply = crate::node::create(&config);
        unsafe { new_bytes(env, &reply) }
    })
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_io_github_valerioisufi_pageboard_sync_iroh_SyncNativeJni_sendCommand(
    env: *mut JNIEnv,
    _this: jobject,
    node: jlong,
    cmd_cbor: jbyteArray,
) -> jbyteArray {
    let cmd = unsafe { bytes(env, cmd_cbor) };
    caught(null_mut(), || {
        let reply = crate::node::send_command(node as u64, &cmd);
        unsafe { new_bytes(env, &reply) }
    })
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_io_github_valerioisufi_pageboard_sync_iroh_SyncNativeJni_pollEvent(
    env: *mut JNIEnv,
    _this: jobject,
    node: jlong,
    timeout_ms: jlong,
) -> jbyteArray {
    caught(null_mut(), || match crate::node::poll_event(node as u64, timeout_ms) {
        crate::node::PollResult::Event(ev) => unsafe { new_bytes(env, &ev) },
        crate::node::PollResult::Timeout => null_mut(),
        crate::node::PollResult::Closed => {
            let closed = crate::cbor::encode(&crate::node::protocol::NodeEventRaw::node_closed()).unwrap_or_default();
            unsafe { new_bytes(env, &closed) }
        }
    })
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_io_github_valerioisufi_pageboard_sync_iroh_SyncNativeJni_nodeDestroy(
    _env: *mut JNIEnv,
    _this: jobject,
    node: jlong,
) {
    caught((), || crate::node::destroy(node as u64))
}
