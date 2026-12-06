/*
 * The C API of the unified Pageboard sync + OpenMLS bridge (native/iroh-bridge/src/ffi.rs),
 * consumed via Kotlin/Native cinterop on iOS.
 */
#ifndef IROH_BRIDGE_H
#define IROH_BRIDGE_H

#include <stddef.h>
#include <stdint.h>

#define PB_SYNC_TIMEOUT 0
#define PB_SYNC_EVENT 1
#define PB_SYNC_CLOSED 2
#define PB_SYNC_OK 0
#define PB_SYNC_ERROR (-1)

typedef struct {
    uint8_t *data;
    size_t length;
} PbSyncBytes;

int32_t pb_sync_node_create(const uint8_t *config_cbor, size_t config_len, PbSyncBytes *out_reply);
int32_t pb_sync_send_command(uint64_t node, const uint8_t *cmd_cbor, size_t cmd_len, PbSyncBytes *out_reply);
int32_t pb_sync_poll_event(uint64_t node, int64_t timeout_ms, PbSyncBytes *out_event);
void pb_sync_node_destroy(uint64_t node);
void pb_sync_bytes_free(PbSyncBytes bytes);

#endif
