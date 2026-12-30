#include "android_link.h"
#include "fast_ota.h"

#include <stdatomic.h>
#include <string.h>
#include <sys/time.h>
#include "board.h"
#include "phone.h"
#include "esp_ota_ops.h"
#include "esp_partition.h"
#include "freertos/task.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "host/ble_hs.h"
#include "nvs.h"
#include "os/os_mbuf.h"

enum { LINK = 1, NOTE, GONE, TRACK, CALL, CALL_END, CLOCK, VOLUME, UNLINK, RECORDING,
       OTA_BEGIN = 32, OTA_DATA, OTA_FINISH, OTA_ABORT };
enum { PACKET_LIMIT = 512, EVENT_LIMIT = 182 };
static _Atomic uint16_t peer = BLE_HS_CONN_HANDLE_NONE;
static atomic_uint generation;
static atomic_bool background;
static atomic_int reboot_pending;
static atomic_bool ota_busy;
static atomic_int erase_status;
static atomic_bool last_fast;
int android_link_erase_status(void) { return last_fast ? fast_ota_erase() : atomic_load(&erase_status); }
bool android_link_updating(void) { return fast_ota_active() || android_link_erase_status() == 1 || atomic_load(&ota_busy) || atomic_load(&reboot_pending); }
static QueueHandle_t events, clock_event;
static uint16_t shown_peer = BLE_HS_CONN_HANDLE_NONE;
static unsigned shown_generation;
static esp_ota_handle_t ota;
static const esp_partition_t *target;
static uint32_t expected, written;
uint16_t android_link_tx;

typedef struct {
    unsigned generation;
    uint16_t size;
    uint8_t bytes[EVENT_LIMIT + 1];
} phone_event_t;

static uint32_t le32(const uint8_t *p)
{
    return (uint32_t)p[0] | (uint32_t)p[1] << 8 | (uint32_t)p[2] << 16 | (uint32_t)p[3] << 24;
}

void android_link_init(void)
{
    fast_ota_init();
    events = xQueueCreate(24, sizeof(phone_event_t));
    clock_event = xQueueCreate(1, sizeof(phone_event_t));
    // Background reconnect is a lease, never a permanent override of eco mode.
}

static atomic_uint reconnect_until;
static void keep_radio(bool enabled)
{
    atomic_store(&background, enabled);
    atomic_store(&reconnect_until, enabled ? (unsigned)(esp_timer_get_time() / 1000000) + 120 : 0);
}

bool android_link_keep_radio(void)
{
    return android_link_active() || (atomic_load(&background) &&
        (int32_t)(atomic_load(&reconnect_until) - (unsigned)(esp_timer_get_time() / 1000000)) > 0);
}
void android_link_forget(void) { keep_radio(false); }
uint16_t android_link_peer(void) { return atomic_load(&peer); }
bool android_link_active(void) { return android_link_peer() != BLE_HS_CONN_HANDLE_NONE; }

// The host serializes OTA writes. While erasing, no new OTA may reuse this slot.
static void erase_partial(void *arg)
{
    const esp_partition_t *part = arg;
    size_t sector = part->erase_size;
    size_t end = (written + sector - 1) / sector * sector;
    esp_err_t rc = ESP_OK;
    for (size_t pos = 0; pos < end && rc == ESP_OK; pos += 65536) {
        size_t left = end - pos;
        rc = esp_partition_erase_range(part, pos, left < 65536 ? left : 65536);
        vTaskDelay(1);
    }
    atomic_store(&erase_status, rc == ESP_OK ? 0 : -1);
    vTaskDelete(NULL);
}

static void abort_update(void)
{
    fast_ota_abort();
    if (!target) return;
    const esp_partition_t *part = target;
    esp_ota_abort(ota);
    target = NULL;
    if (!written) return;
    atomic_store(&erase_status, 1);
    if (part == esp_ota_get_running_partition() || part == esp_ota_get_boot_partition() ||
        xTaskCreate(erase_partial, "ota_clean", 4096, (void *)part, 3, NULL) != pdPASS)
        atomic_store(&erase_status, -1);
}

void android_link_disconnected(uint16_t conn)
{
    if (conn != android_link_peer()) return;
    if (atomic_load(&background)) keep_radio(true);
    atomic_store(&peer, BLE_HS_CONN_HANDLE_NONE);
    atomic_fetch_add(&generation, 1);
    abort_update();
    atomic_store(&ota_busy, false);
}

static int update(const uint8_t *p, uint16_t n)
{
    if (atomic_load(&reboot_pending) || android_link_erase_status() == 1) return BLE_ATT_ERR_UNLIKELY;
    if (p[0] >= FAST_BEGIN) {
        if (target || !fast_ota_receive(p, n)) return BLE_ATT_ERR_UNLIKELY;
        last_fast = true;
        return 0;
    }
    if (fast_ota_active() && p[0] != OTA_ABORT) {
        if (p[0] != OTA_FINISH || n != 1) return BLE_ATT_ERR_UNLIKELY;
        if (!fast_ota_finish()) {
            fast_ota_abort();
            return BLE_ATT_ERR_UNLIKELY;
        }
        atomic_store(&reboot_pending, 1);
        return 0;
    }
    switch (p[0]) {
    case OTA_BEGIN:
        if (n != 5 || target) break;
        last_fast = false;
        atomic_store(&erase_status, 0);
        expected = le32(p + 1);
        written = 0;
        target = esp_ota_get_next_update_partition(NULL);
        if (target && expected >= 1024 && expected <= target->size
            && esp_ota_begin(target, OTA_WITH_SEQUENTIAL_WRITES, &ota) == ESP_OK) return 0;
        target = NULL;
        break;
    case OTA_DATA:
        if (!target || n <= 5 || le32(p + 1) != written || n - 5U > expected - written) break;
        if (esp_ota_write(ota, p + 5, n - 5U) != ESP_OK) {
            abort_update();
            break;
        }
        written += n - 5U;
        return 0;
    case OTA_FINISH:
        if (!target || n != 1 || written != expected) break;
        const esp_partition_t *image = target;
        target = NULL;
        esp_app_desc_t desc;
        if (esp_ota_end(ota) != ESP_OK || esp_ota_get_partition_description(image, &desc) != ESP_OK
            || strncmp(desc.project_name, "keypet", sizeof(desc.project_name)) != 0
            || !pet_checkpoint() || esp_ota_set_boot_partition(image) != ESP_OK) break;
        atomic_store(&reboot_pending, 1);
        return 0;
    case OTA_ABORT:
        abort_update();
        return 0;
    }
    return BLE_ATT_ERR_UNLIKELY;
}

int android_link_write(uint16_t conn, uint16_t attr, struct ble_gatt_access_ctxt *ctx, void *arg)
{
    (void)attr;
    if (ctx->op != BLE_GATT_ACCESS_OP_WRITE_CHR) return BLE_ATT_ERR_WRITE_NOT_PERMITTED;
    struct ble_gap_conn_desc remote;
    if (ble_gap_conn_find(conn, &remote) || !remote.sec_state.encrypted || !remote.sec_state.authenticated
        || !remote.sec_state.bonded) return BLE_ATT_ERR_INSUFFICIENT_AUTHEN;

    uint8_t bytes[PACKET_LIMIT];
    uint16_t size = 0;
    if (ble_hs_mbuf_to_flat(ctx->om, bytes, sizeof(bytes), &size) || size == 0) return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;
    /* Only block fragments may bypass ATT responses. */
    if (arg && bytes[0] != FAST_DATA) return BLE_ATT_ERR_WRITE_NOT_PERMITTED;
    if (bytes[0] == LINK && size == 1) {
        if (android_link_active() && conn != android_link_peer()) return BLE_ATT_ERR_INSUFFICIENT_RES;
        atomic_store(&peer, conn);
        keep_radio(true);
        /* Initiate DLE early, before the phone requests high priority and 2M PHY.
         * The central may keep shorter packets. Never reject LINK on refusal. */
        ble_gap_set_data_len(conn, 251, 2120);
        return 0;
    }
    if (conn != android_link_peer()) return BLE_ATT_ERR_INSUFFICIENT_AUTHOR;
    if (bytes[0] == UNLINK && size == 1) {
        keep_radio(false);
        android_link_disconnected(conn);
        return 0;
    }
    if (bytes[0] >= OTA_BEGIN) {
        atomic_store(&ota_busy, true);
        int rc = update(bytes, size);
        atomic_store(&ota_busy, target != NULL);
        return rc;
    }
    if (!events || size > EVENT_LIMIT) return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;
    phone_event_t event = {.generation = atomic_load(&generation), .size = size};
    memcpy(event.bytes, bytes, size);
    if (bytes[0] == CLOCK) {
        if (size != 7) return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;
        /* Latest correction wins even when notification traffic fills the queue. */
        return clock_event && xQueueOverwrite(clock_event, &event) == pdTRUE ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
    }
    return xQueueSend(events, &event, 0) == pdTRUE ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
}

android_delivery_t android_link_command(int command, uint32_t uid)
{
    uint16_t conn = android_link_peer();
    if (conn == BLE_HS_CONN_HANDLE_NONE ||
        (command > PHONE_SHUTTER && command != PHONE_CAMERA_LENS && command != PHONE_RECORDER)) return ANDROID_ABSENT;
    uint8_t result[] = {command, uid, uid >> 8, uid >> 16, uid >> 24};
    struct os_mbuf *packet = ble_hs_mbuf_from_flat(result, sizeof result);
    return packet && ble_gatts_notify_custom(conn, android_link_tx, packet) == 0 ? ANDROID_SENT : ANDROID_FAILED;
}

/* Phone packets use bounded, zero-terminated UTF-8 fields. */
static bool fields(const uint8_t *start, const uint8_t *end, const char **out, int count)
{
    for (int i = 0; i < count; ++i) {
        const uint8_t *stop = memchr(start, 0, end - start);
        if (!stop) return false;
        out[i] = (const char *)start;
        start = stop + 1;
    }
    return start == end;
}

static void show_event(const uint8_t *p, uint16_t size)
{
    const char *s[3];
    switch (p[0]) {
    case NOTE:
        if (size >= 11 && p[5] < 24 && p[6] < 60 && fields(p + 8, p + size, s, 3))
            phone_note(le32(p + 1), s[0], s[1], s[2], p[5], p[6], p[7] != 0);
        break;
    case GONE:
        if (size == 5) phone_note_gone(le32(p + 1));
        break;
    case TRACK:
        if (size == 1) phone_track(NULL, NULL, 0, 0, false);
        else if (size >= 12 && fields(p + 10, p + size, s, 2))
            phone_track(s[0], s[1], le32(p + 1), le32(p + 5), p[9] != 0);
        break;
    case CALL:
        if (size >= 6 && fields(p + 5, p + size, s, 1)) phone_call(le32(p + 1), s[0], "Android");
        break;
    case CALL_END:
        if (size == 1) phone_call(0, NULL, NULL);
        break;
    case CLOCK:
        if (size == 7) {
            time_t now = le32(p + 1);
            int16_t zone = (uint16_t)p[5] | (uint16_t)p[6] << 8;
            if (now >= 1704067200 && zone >= -720 && zone <= 840) {
                struct timeval tv = {.tv_sec = now};
                if (settimeofday(&tv, NULL) == 0) tz_min = zone;
            }
        }
        break;
    case RECORDING:
        if (size == 6 && p[5] <= 3) phone_recording(p[5], le32(p + 1));
        break;
    case VOLUME:
        if (size == 2 && p[1] <= 100) phone_volume(p[1] / 100.0f);
        break;
    }
}

void android_link_poll(bool apple_ready)
{
    unsigned current_generation = atomic_load(&generation);
    uint16_t current_peer = android_link_peer();
    if (current_peer != shown_peer || current_generation != shown_generation) {
        if (shown_peer != BLE_HS_CONN_HANDLE_NONE || current_peer != BLE_HS_CONN_HANDLE_NONE)
            phone_link(PHONE_OFF, 0); /* clear the previous phone's content */
        phone_link(current_peer != BLE_HS_CONN_HANDLE_NONE || apple_ready ? PHONE_ON : PHONE_OFF, 0);
        phone_android(current_peer != BLE_HS_CONN_HANDLE_NONE);
        shown_peer = current_peer;
        shown_generation = current_generation;
    }
    phone_event_t event;
    if (clock_event && xQueueReceive(clock_event, &event, 0) == pdTRUE &&
        shown_peer != BLE_HS_CONN_HANDLE_NONE && event.generation == shown_generation)
        show_event(event.bytes, event.size);
    for (int i = 0; events && i < 4 && xQueueReceive(events, &event, 0) == pdTRUE; ++i)
        if (shown_peer != BLE_HS_CONN_HANDLE_NONE && event.generation == shown_generation)
            show_event(event.bytes, event.size);
    static int64_t restart_at;
    if (atomic_load(&reboot_pending)) {
        int64_t now = esp_timer_get_time();
        if (!restart_at) restart_at = now + 1500000;
        else if (now >= restart_at) esp_restart();
    }
}
