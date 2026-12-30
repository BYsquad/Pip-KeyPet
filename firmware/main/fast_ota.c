/* NimBLE owns the receiver until APPLY. The worker exclusively owns the
 * staging buffer and inactive partition from APPLY through verification. */
#include "fast_ota.h"
#include "board.h"
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>
#include "esp_delta_ota.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_ota_ops.h"
#include "esp_rom_crc.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "psa/crypto.h"

enum { IDLE, RECEIVING, WRITING, READY, FAILED, STOP, COMMITTED };
enum { BLOCK = 4096, HEADER = 64, MAX_PATCH = 1024 * 1024 };
static atomic_int state, percent, erase;
static atomic_uint session;
static const esp_partition_t *running, *slot;
static char base_hex[65];
static uint8_t base[32], wire_hash[32], image_hash[32];
static uint8_t *wire;
static unsigned size, output, accepted, received, touched;
static int64_t started;
static unsigned retries;

static uint32_t get32(const uint8_t *p)
{
    uint32_t x;
    memcpy(&x, p, sizeof x); /* ESP32-S3 is little endian */
    return x;
}

void fast_ota_init(void)
{
    running = esp_ota_get_running_partition();
    if (!running || esp_partition_get_sha256(running, base) != ESP_OK) return;
    const char hex[] = "0123456789abcdef";
    for (unsigned i = 0; i < sizeof base; i++) {
        base_hex[2*i] = hex[base[i] >> 4];
        base_hex[2*i+1] = hex[base[i] & 15];
    }
}

const char *fast_ota_base(void) { return base_hex; }
bool fast_ota_active(void) { return state != IDLE; }
int fast_ota_progress(void)
{
    switch (atomic_load(&state)) {
    case READY: return 100;
    case FAILED: return -1;
    case WRITING: return percent;
    default: return 0;
    }
}
unsigned fast_ota_id(void) { return session; }
int fast_ota_erase(void) { return erase; }

typedef struct {
    const uint8_t *source;
    unsigned source_len, used, written;
    esp_ota_handle_t handle;
    uint8_t *block;
} writer_t;

static esp_err_t read_source(uint8_t *buf, size_t n, int pos, void *ctx)
{
    writer_t *w = ctx;
    if (state != WRITING || pos < 0 || (unsigned)pos > w->source_len || n > w->source_len - pos)
        return ESP_FAIL;
    memcpy(buf, w->source + pos, n);
    return ESP_OK;
}

static esp_err_t write_image(const uint8_t *buf, size_t n, void *ctx)
{
    writer_t *w = ctx;
    if (n > output - w->written - w->used) return ESP_FAIL;
    while (n) {
        if (state != WRITING) return ESP_FAIL;
        size_t k = BLOCK - w->used;
        if (k > n) k = n;
        memcpy(w->block + w->used, buf, k);
        w->used += k;
        buf += k;
        n -= k;
        if (w->used == BLOCK || w->written + w->used == output) {
            touched = w->written + w->used;
            if (esp_ota_write(w->handle, w->block, w->used) != ESP_OK) return ESP_FAIL;
            w->written = touched;
            w->used = 0;
            percent = w->written * 99U / output;
            if (!(w->written % 65536)) vTaskDelay(1);
        }
    }
    return ESP_OK;
}

static bool decode(writer_t *w)
{
    if (size == output) return write_image(wire, size, w) == ESP_OK;
    w->source_len = get32(wire + 40);
    if (get32(wire) != 0xfccdde10 || memcmp(wire + 4, base, 32) ||
        get32(wire + 36) != output || w->source_len < 1024 || w->source_len > running->size)
        return false;
    esp_partition_mmap_handle_t map;
    const void *ptr;
    if (esp_partition_mmap(running, 0, w->source_len, ESP_PARTITION_MMAP_DATA, &ptr, &map) != ESP_OK)
        return false;
    w->source = ptr;
    esp_delta_ota_cfg_t cfg = {.user_data = w, .read_cb_with_user_data = read_source,
                               .write_cb_with_user_data = write_image};
    esp_delta_ota_handle_t patch = esp_delta_ota_init(&cfg);
    bool ok = patch != NULL;
    for (unsigned pos = HEADER; ok && pos < size; pos += BLOCK) {
        unsigned n = size - pos;
        ok = state == WRITING &&
             esp_delta_ota_feed_patch(patch, wire + pos, n > BLOCK ? BLOCK : n) == ESP_OK;
    }
    if (patch) {
        if (esp_delta_ota_finalize(patch) != ESP_OK) ok = false;
        esp_delta_ota_deinit(patch);
    }
    esp_partition_munmap(map);
    return ok;
}

static bool restore(void)
{
    if (state != WRITING || psa_crypto_init() != PSA_SUCCESS ||
        psa_hash_compare(PSA_ALG_SHA_256, wire, size, wire_hash, 32) != PSA_SUCCESS) return false;
    writer_t w = {.block = heap_caps_malloc(BLOCK, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT)};
    if (!w.block) return false;
    bool ok = esp_ota_begin(slot, OTA_WITH_SEQUENTIAL_WRITES, &w.handle) == ESP_OK;
    if (ok) {
        ok = decode(&w) && w.written == output && state == WRITING;
        if (ok) ok = esp_ota_end(w.handle) == ESP_OK;
        else esp_ota_abort(w.handle);
    }
    free(w.block);
    esp_app_desc_t desc;
    if (!ok || esp_ota_get_partition_description(slot, &desc) != ESP_OK ||
        strncmp(desc.project_name, "keypet", sizeof desc.project_name)) return false;
    esp_partition_mmap_handle_t map;
    const void *ptr;
    if (esp_partition_mmap(slot, 0, output, ESP_PARTITION_MMAP_DATA, &ptr, &map) != ESP_OK) return false;
    ok = psa_hash_compare(PSA_ALG_SHA_256, ptr, output, image_hash, 32) == PSA_SUCCESS;
    esp_partition_munmap(map);
    return ok;
}

static void worker(void *arg)
{
    int64_t begin = esp_timer_get_time();
    bool ok = restore();
    ESP_LOGI("ota", "bytes=%u image=%u retries=%u transfer_ms=%u apply_ms=%u ok=%d",
             size, output, retries, (unsigned)((begin - started) / 1000),
             (unsigned)((esp_timer_get_time() - begin) / 1000), ok);
    free(wire);
    wire = NULL;
    int writing = WRITING;
    atomic_compare_exchange_strong(&state, &writing, ok ? READY : FAILED);
    /* Only the authenticated host can commit. A disconnect requests STOP. */
    while (state == READY || state == FAILED) vTaskDelay(pdMS_TO_TICKS(40));
    if (state == STOP) {
        bool clean = slot != esp_ota_get_running_partition() && slot != esp_ota_get_boot_partition();
        unsigned end = (touched + BLOCK - 1) / BLOCK * BLOCK;
        for (unsigned pos = 0; clean && pos < end; pos += 65536) {
            unsigned n = end - pos;
            clean = esp_partition_erase_range(slot, pos, n > 65536 ? 65536 : n) == ESP_OK;
            vTaskDelay(1);
        }
        session = 0;
        erase = clean ? 0 : -1;
        state = IDLE;
    }
    vTaskDelete(NULL);
}

void fast_ota_abort(void)
{
    int phase = state;
    if (phase == RECEIVING) {
        free(wire);
        wire = NULL;
        session = 0;
        state = IDLE;
    } else if (phase == WRITING || phase == READY || phase == FAILED) {
        erase = 1;
        state = STOP;
    }
}

bool fast_ota_finish(void)
{
    if (state != READY || !pet_checkpoint() || esp_ota_set_boot_partition(slot) != ESP_OK)
        return false;
    state = COMMITTED;
    return true;
}

bool fast_ota_receive(const uint8_t *p, unsigned n)
{
    if (n < 5 || !get32(p+1)) return false;
    if (p[0] == FAST_BEGIN) {
        if (n != 77 || state != IDLE || !base_hex[0]) return false;
        slot = esp_ota_get_next_update_partition(NULL);
        size = get32(p+5);
        output = get32(p+9);
        if (!slot || slot == running || slot == esp_ota_get_boot_partition() ||
            output < 1024 || output > slot->size || size <= HEADER || size > output ||
            (size != output && size > MAX_PATCH)) return false;
        wire = heap_caps_malloc(size, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT);
        if (!wire) return false;
        memcpy(wire_hash, p+13, 32);
        memcpy(image_hash, p+45, 32);
        session = get32(p+1);
        accepted = received = touched = retries = 0;
        started = esp_timer_get_time();
        percent = erase = 0;
        state = RECEIVING;
        return true;
    }
    if (state != RECEIVING || get32(p+1) != session) return false;
    unsigned end = size - accepted > BLOCK ? accepted + BLOCK : size;
    if (p[0] == FAST_DATA && n > 9) {
        if (get32(p+5) != received || n - 9 > end - received) return false;
        memcpy(wire + received, p+9, n-9);
        received += n-9;
        return true;
    }
    if (p[0] == FAST_BLOCK && n == 13) {
        if (end == accepted || received != end || get32(p+5) != end ||
            get32(p+9) != esp_rom_crc32_le(0, wire+accepted, end-accepted)) {
            received = accepted; /* retry entire unconfirmed block */
            retries++;
            return false;
        }
        accepted = end;
        return true;
    }
    if (p[0] == FAST_APPLY && n == 5 && accepted == size) {
        state = WRITING;
        if (xTaskCreate(worker, "ota_apply", 8192, NULL, 3, NULL) == pdPASS) return true;
        state = RECEIVING;
    }
    return false;
}
