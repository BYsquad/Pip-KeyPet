/* KeyPet firmware for the Waveshare ESP32-S3-Touch-AMOLED-1.75C.
   The UI (ui/) is the same code as the simulator; this file only wires the board to it. */
#include "bsp/esp-bsp.h"
#include "bsp/touch.h"
#include "driver/spi_master.h"
#include "esp_lcd_co5300.h"
#include "esp_lcd_panel_ops.h"
#include "driver/gpio.h"
#include "driver/usb_serial_jtag.h"
#include "driver/i2c_master.h"
#include "driver/i2s_common.h"
#include "esp_log.h"
#include "esp_partition.h"
#include "esp_random.h"
#include "esp_system.h"
#include "esp_sleep.h"
#include "esp_timer.h"
#include "esp_pm.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "freertos/semphr.h"
#include "nvs.h"
#include "nvs_flash.h"
#include <string.h>
#include <stdatomic.h>
#include <inttypes.h>
#include <stdlib.h>
#include <time.h>
#include "board.h"
#include "android_link.h"
#include "journal.h"
#include "pet.h"
#include "face.h"
#include "pip.h"
#include "shell.h"
#include "theme.h"
#include "phone.h"
#include "profile.h"
#include "mic.h"
#include "voice.h"

static const char *TAG = "keypet";

#define BOOT_GPIO GPIO_NUM_0
int tz_min = 180; /* UTC+3 until the iPhone tells the real zone (ble.c, Current Time Service) */
#define SAVE_EVERY_S 300

/* Wall clock for the pet. Until the RTC is wired or the phone sets the time, the system clock starts in 1970:
   then Pip simply continues from his last save, without catching up the time he was off. */
static int64_t clock_base;
static int64_t pet_clock(void)
{
    int64_t t = time(NULL);
    return t > 1735689600 ? t : clock_base + esp_timer_get_time() / 1000000; /* after 2025-01-01 = real time */
}

static void pet_load(void)
{
    nvs_handle_t h;
    uint8_t buf[256] __attribute__((aligned(8))); /* read as pet_t below: Xtensa faults on misaligned loads */
    size_t n = sizeof buf;
    if (nvs_open("keypet", NVS_READONLY, &h) != ESP_OK) return;
    if (nvs_get_blob(h, "pet", buf, &n) == ESP_OK && pip_pet_restore(buf, n)) {
        clock_base = ((const pet_t *)buf)->last;
        ESP_LOGI(TAG, "pet restored (%u bytes)", (unsigned)n);
    }
    nvs_close(h);
}

/* the style picked in the Style app, kept across restarts */
#define DEV_MODE 0 /* temporary, for the making-of video: the developer overlay over Pip from boot (debug page: dev 0/1) */
/* A single record keeps the panel settings consistent across a power loss. */
typedef struct {
    int32_t power;
    uint8_t features, brightness, eco, theme, privacy, timer, camera;
    uint8_t tap_wake; /* formerly reserved and zeroed */
} settings_t;
_Static_assert(sizeof(settings_t) == 12, "settings_v1 layout");
enum { SET_ECO = 1, SET_MAXSAVE = 2, SET_LOCK_SOUND = 4 }; /* flags in the existing eco byte */

static SemaphoreHandle_t settings_mutex;
static settings_t settings_saved;
static atomic_int bright = 80;
static TaskHandle_t panel_handle;
enum { PANEL_STATE = 1u << 0, PANEL_FRAME = 1u << 1 };
int settings_brightness(void) { return bright; }
void settings_bright(int pct)
{
    bright = pct < 10 ? 10 : pct > 100 ? 100 : pct;
    if (panel_handle) xTaskNotify(panel_handle, PANEL_STATE, eSetBits);
}

static settings_t settings_snapshot(void)
{
    settings_t s = {
        .power = pip_power_after(), .brightness = bright,
        .eco = (pip_eco_setting() ? SET_ECO : 0) | (pip_maxsave_on() ? SET_MAXSAVE : 0) |
               (pip_lock_sound() ? SET_LOCK_SOUND : 0),
        .theme = theme_index(), .privacy = phone_privacy(),
        .timer = apps_timer_minutes(), .camera = phone_camera_preset(), .tap_wake = pip_tap_wake(),
    };
    for (int f = 0; f < PIP_F_COUNT && f < 8; f++) s.features |= (uint8_t)(pip_feature_on(f) << f);
    return s;
}

static bool storage_write(const char *key, const void *value, size_t size)
{
    nvs_handle_t h;
    esp_err_t err = nvs_open("keypet", NVS_READWRITE, &h);
    if (err == ESP_OK) {
        err = nvs_set_blob(h, key, value, size);
        if (err == ESP_OK) err = nvs_commit(h);
        nvs_close(h);
    }
    if (err != ESP_OK) ESP_LOGW(TAG, "save %s: %s", key, esp_err_to_name(err));
    return err == ESP_OK;
}

bool settings_save(void)
{
    xSemaphoreTake(settings_mutex, portMAX_DELAY);
    ui_lock();
    settings_t s = settings_snapshot();
    ui_unlock();
    bool ok = !memcmp(&s, &settings_saved, sizeof s) || storage_write("settings_v1", &s, sizeof s);
    if (ok) settings_saved = s;
    xSemaphoreGive(settings_mutex);
    return ok;
}

bool settings_tuning_save(void)
{
    ui_lock();
    pet_tune_t s = pet_tune;
    ui_unlock();
    return storage_write("tuning_v1", &s, sizeof s);
}

bool settings_profile_save(const profile_t *snapshot)
{
    return storage_write("profile", snapshot, sizeof *snapshot);
}

static void settings_load(void)
{
    settings_t s = settings_snapshot();
    nvs_handle_t h;
    if (nvs_open("keypet", NVS_READONLY, &h) == ESP_OK) {
        size_t n = sizeof s;
        if (nvs_get_blob(h, "settings_v1", &s, &n) != ESP_OK || n != sizeof s) {
            /* Keep values written by firmware that stored each preference separately. */
            s = settings_snapshot();
            int16_t power;
            int8_t v;
            if (nvs_get_i16(h, "power", &power) == ESP_OK) s.power = power;
            nvs_get_u8(h, "feat", &s.features);
            nvs_get_u8(h, "bright", &s.brightness);
            nvs_get_u8(h, "eco", &s.eco);
            if (nvs_get_i8(h, "theme", &v) == ESP_OK) s.theme = v;
            if (nvs_get_i8(h, "privacy", &v) == ESP_OK) s.privacy = v;
        }
        pet_tune_t tuning;
        n = sizeof tuning;
        if (nvs_get_blob(h, "tuning_v1", &tuning, &n) == ESP_OK && n == sizeof tuning)
            pet_tune = tuning;
        profile_t saved_profile;
        n = sizeof saved_profile;
        if (nvs_get_blob(h, "profile", &saved_profile, &n) == ESP_OK && n == sizeof saved_profile) {
            saved_profile.first[sizeof saved_profile.first - 1] = 0;
            saved_profile.last[sizeof saved_profile.last - 1] = 0;
            saved_profile.org[sizeof saved_profile.org - 1] = 0;
            for (int i = 0; i < PROFILE_LINKS; i++) {
                profile_link_t *l = &saved_profile.link[i];
                l->service[sizeof l->service - 1] = 0;
                l->handle[sizeof l->handle - 1] = 0;
                l->url[sizeof l->url - 1] = 0;
            }
            /* Retire only the unchanged factory placeholder from older profiles. */
            profile_link_t *first = &saved_profile.link[0];
            if (!strcmp(first->service, "GitHub") && !strcmp(first->handle, "Pip-KeyPet") &&
                !strcmp(first->url, "https://github.com/NovikovVisuals/Pip-KeyPet"))
                *first = (profile_link_t){0};
            profile = saved_profile;
        }
        nvs_close(h);
    }

    if (s.theme < TH_COUNT && !themes[s.theme].hidden) theme_select(s.theme);
    pip_power(s.power);
    for (int f = 0; f < PIP_F_COUNT && f < 8; f++) pip_feature(f, (s.features >> f) & 1);
    settings_bright(s.brightness);
    pip_eco(s.eco & SET_ECO);
    pip_maxsave(s.eco & SET_MAXSAVE);
    pip_set_lock_sound(s.eco & SET_LOCK_SOUND);
    pip_set_tap_wake(s.tap_wake == 1);
    phone_set_privacy(s.privacy);
    apps_timer_preset(s.timer);
    phone_camera_restore(s.camera);
    settings_saved = settings_snapshot();
}

bool pet_checkpoint(void)
{
    xSemaphoreTake(settings_mutex, portMAX_DELAY);
    ui_lock();
    size_t size;
    pet_t state = *(const pet_t *)pip_pet_state(&size);
    ui_unlock();
    bool ok = storage_write("pet", &state, sizeof state);
    xSemaphoreGive(settings_mutex);
    return ok;
}

/* QMI8658 accelerometer. ponytail: register setup from the datasheet, untested until the board arrives */
#define QMI_WHO_AM_I 0x00 /* reads 0x05 */
#define QMI_CTRL1 0x02    /* 0x40: register auto-increment, little endian */
#define QMI_CTRL2 0x03    /* accel: bits 6..4 range (001 = ±4 g), bits 3..0 rate (0110 = ~117 Hz) */
#define QMI_CTRL3 0x04    /* gyro: bits 6..4 range (101 = ±512 deg/s), bits 3..0 rate, as the accel's */
#define QMI_CTRL7 0x08    /* bit 0: accel enable, bit 1: gyro enable */
#define QMI_ACCEL_EN 0x01
#define QMI_GYRO_EN 0x02
#define QMI_AX_L 0x35     /* accel x, y, z, then gyro x, y, z (0x3B): 12 bytes, little endian */
#define QMI_LSB_PER_G 8192.0f
#define QMI_LSB_PER_DPS 64.0f /* at ±512 deg/s */
/* Calibration knob: board axes -> device axes (x right, y toward the top of the screen, z out of the glass).
   Check on the real board: hold it upright facing you, the log must show about (0, +1, 0). */
static const struct { int src; float sign; } AXIS[3] = {{1, -1}, {0, 1}, {2, 1}}; /* sensor turned 90 deg on the board */

static i2c_master_dev_handle_t qmi;
static float stream_rows_per_ms, te_wait_ms, stream_mb_s;
static atomic_uint frames_sent;
static atomic_uint touch_reads;
static int64_t render_start;
static float render_ms; /* LVGL's own drawing, without waiting for the panel */ /* frames that reached the panel, for the status line */
static float refr_ms; /* LVGL refresh time, see refr_cb */
static atomic_int panel_want = 100, panel_lit = 100; /* the screen: 0 off (asleep), 25 dimmed, 100; the panel task applies it */
static float face_ms[3]; /* face draw: whole, this core's band, the worker's band (ms, smoothed) */
static float refr_worst, face_worst; /* the slowest refresh and face draw since the last status line, ms */
static const char *refr_worst_on = ""; /* the screen it was on */
static volatile float face_last_worker_us;
static TaskHandle_t audio_handle, mic_handle, lvgl_handle, sensors_handle;
enum { UI_TOUCH = 1, UI_FRAME = 2, UI_PANEL = 4, SENSOR_BOOT = 1, SENSOR_UI = 2 };
static atomic_bool max_saving;
static atomic_bool mic_requested = true, mic_active = true;
static void perf_log(const char *screen, int64_t interval, UBaseType_t ui, UBaseType_t audio, UBaseType_t ble);

static esp_err_t qmi_write(uint8_t reg, uint8_t val)
{
    uint8_t buf[2] = {reg, val};
    return i2c_master_transmit(qmi, buf, 2, 50);
}

/* Bring-up helper: list every chip on the shared bus (touch, codec, PMIC, IMU, RTC) */
static void i2c_scan(i2c_master_bus_handle_t bus)
{
    for (uint8_t a = 0x08; a < 0x78; a++)
        if (i2c_master_probe(bus, a, 20) == ESP_OK) ESP_LOGI(TAG, "i2c device at 0x%02X", a);
}

static bool qmi_init(i2c_master_bus_handle_t bus)
{
    for (uint8_t addr = 0x6B; addr >= 0x6A; addr--) {
        if (i2c_master_probe(bus, addr, 20) != ESP_OK) continue;
        i2c_device_config_t cfg = {.dev_addr_length = I2C_ADDR_BIT_LEN_7, .device_address = addr, .scl_speed_hz = 400000};
        ESP_ERROR_CHECK(i2c_master_bus_add_device(bus, &cfg, &qmi));
        uint8_t reg = QMI_WHO_AM_I, id = 0;
        i2c_master_transmit_receive(qmi, &reg, 1, &id, 1, 50);
        ESP_LOGI(TAG, "QMI8658 at 0x%02X, WHO_AM_I=0x%02X (expect 0x05)", addr, id);
        return qmi_write(QMI_CTRL1, 0x40) == ESP_OK && qmi_write(QMI_CTRL2, 0x16) == ESP_OK &&
               qmi_write(QMI_CTRL3, 0x56) == ESP_OK && qmi_write(QMI_CTRL7, QMI_ACCEL_EN) == ESP_OK;
    }
    ESP_LOGW(TAG, "QMI8658 not found at 0x6A/0x6B, running without motion");
    return false;
}

static bool qmi_read(float a[3], float *g) /* accel in g, optional gyro in deg/s, both in device axes */
{
    uint8_t reg = QMI_AX_L, raw[12];
    if (i2c_master_transmit_receive(qmi, &reg, 1, raw, g ? sizeof raw : 6, 50) != ESP_OK) return false;
    for (int i = 0; i < 3; i++) {
        int j = 2 * AXIS[i].src;
        a[i] = AXIS[i].sign * (int16_t)(raw[j] | raw[j + 1] << 8) / QMI_LSB_PER_G;
        if (g) g[i] = AXIS[i].sign * (int16_t)(raw[j + 6] | raw[j + 7] << 8) / QMI_LSB_PER_DPS;
    }
    return true;
}

/* ---------- AXP2101 power manager (0x34): battery gauge and the PWR key ---------- */
#define AXP_STATUS1 0x00      /* bit 5 VBUS good, bit 3 battery present */
#define AXP_STATUS2 0x01      /* bits 6..5: 01 charging */
#define AXP_GAUGE_CTRL 0x18   /* bit 3: fuel gauge on */
#define AXP_ADC_CTRL 0x30     /* bit 0: battery voltage ADC on */
#define AXP_IRQ_EN2 0x41      /* bit 3: PWR key short press */
#define AXP_IRQ_STATUS2 0x49  /* same bit, write 1 to clear */
#define AXP_BAT_PERCENT 0xA4
#define AXP_VBAT_H 0x34       /* battery voltage, mV: 6 bits here, 8 in the next register */
static i2c_master_dev_handle_t pmu;

static int pmu_get(uint8_t reg)
{
    uint8_t v;
    return i2c_master_transmit_receive(pmu, &reg, 1, &v, 1, 50) == ESP_OK ? v : -1;
}

static void pmu_set(uint8_t reg, uint8_t v)
{
    uint8_t buf[2] = {reg, v};
    i2c_master_transmit(pmu, buf, 2, 50);
}

static bool pmu_init(i2c_master_bus_handle_t bus)
{
    i2c_device_config_t cfg = {.dev_addr_length = I2C_ADDR_BIT_LEN_7, .device_address = 0x34, .scl_speed_hz = 400000};
    if (i2c_master_bus_add_device(bus, &cfg, &pmu) != ESP_OK) return false;
    int g = pmu_get(AXP_GAUGE_CTRL), adc = pmu_get(AXP_ADC_CTRL), irq = pmu_get(AXP_IRQ_EN2);
    if (g < 0) return false;
    pmu_set(AXP_GAUGE_CTRL, (uint8_t)(g | 0x08));
    pmu_set(AXP_ADC_CTRL, (uint8_t)(adc | 0x01));
    pmu_set(AXP_IRQ_EN2, (uint8_t)(irq | 0x08));
    pmu_set(AXP_IRQ_STATUS2, 0xFF); /* forget presses from before we started */
    return true;
}

static struct { int mv, pct; bool charging, usb; } bat = {.pct = -1};

static bool pmu_battery(void)
{
    uint8_t reg = AXP_STATUS1, status[2], voltage[2];
    if (i2c_master_transmit_receive(pmu, &reg, 1, status, 2, 50) != ESP_OK) return false;
    int s1 = status[0], s2 = status[1], pct = pmu_get(AXP_BAT_PERCENT);
    reg = AXP_VBAT_H;
    if (i2c_master_transmit_receive(pmu, &reg, 1, voltage, 2, 50) != ESP_OK) return false;
    int vh = voltage[0], vl = voltage[1];
    bool present = s1 & 0x08, charging = s2 >= 0 && ((s2 >> 5) & 0x03) == 0x01;
    bat.pct = present && pct >= 0 && pct <= 100 ? pct : -1, bat.charging = charging, bat.usb = s1 & 0x20;
    bat.mv = present && vh >= 0 && vl >= 0 ? (vh & 0x3F) << 8 | vl : 0;
    return true;
}

/* ---------- the battery log: a row a minute in flash, to measure what a charge lasts ----------
   Charge him full, unplug, let him run down, plug in and read it with "bat" (the panel saves it as CSV). A ring of
   16-byte rows behind the mood history in the "storage" partition: ~17 h, kept across restarts; the uptime starts
   again at 0 on every boot, so each run is easy to tell apart. */
#define BATLOG_AT (64 * 1024) /* the mood history (debug.c) has the first 24 KB */
#define BATLOG_SECTORS 4
#define BATLOG_SLOTS (BATLOG_SECTORS * 4096 / 16)
typedef struct { uint32_t seq, up_s; uint16_t mv; uint8_t pct, flags, lit, tag[3]; } batrow_t; /* flags: 1 charging, 2 USB, 4 eco */
_Static_assert(sizeof(batrow_t) == 16, "a flash slot");
#define BATROW_OK(r) ((r).tag[0] == 'P' && (r).tag[1] == 'b' && (r).tag[2] == '1')
static journal_t batlog = {.base = 192 * 1024, .sectors = 8};
static SemaphoreHandle_t batlog_mutex;
static batrow_t *bat_rows;
static int bat_at, bat_n;
static uint32_t batlog_seq;

static void bat_push(const void *data, void *arg)
{
    (void)arg;
    batrow_t row;
    memcpy(&row, data, sizeof row);
    /* The legacy area survives after the journal wraps. Never prepend its
       stale records to a later, non-contiguous sequence in the live view. */
    if (bat_n && row.seq != batlog_seq) {
        ESP_LOGW(TAG, "battery journal gap at %lu, keeping latest run", (unsigned long)row.seq);
        bat_n = 0;
    }
    bat_rows[bat_at] = row;
    bat_at = (bat_at + 1) % BATLOG_SLOTS;
    if (bat_n < BATLOG_SLOTS) bat_n++;
    batlog_seq = row.seq + 1;
}

static void batlog_load(void)
{
    batlog.part = esp_partition_find_first(ESP_PARTITION_TYPE_DATA, ESP_PARTITION_SUBTYPE_ANY, "storage");
    if (!batlog.part) return;
    bat_rows = heap_caps_malloc(BATLOG_SLOTS * sizeof *bat_rows, MALLOC_CAP_SPIRAM);
    if (!bat_rows) return;
    batrow_t *all = heap_caps_malloc(BATLOG_SLOTS * sizeof *all, MALLOC_CAP_SPIRAM);
    xSemaphoreTake(batlog_mutex, portMAX_DELAY);
    if (all && esp_partition_read(batlog.part, BATLOG_AT, all, BATLOG_SLOTS * sizeof *all) == ESP_OK) {
        int newest = -1;
        for (int i = 0; i < BATLOG_SLOTS; i++)
            if (BATROW_OK(all[i]) && (newest < 0 || (int32_t)(all[i].seq - all[newest].seq) > 0)) newest = i;
        if (newest >= 0) {
            for (int k = 1; k <= BATLOG_SLOTS; k++) {
                const batrow_t *row = &all[(newest + k) % BATLOG_SLOTS];
                if (BATROW_OK(*row)) bat_push(row, NULL);
            }
        }
    }
    free(all);
    esp_err_t err = journal_load(&batlog, bat_push, NULL);
    xSemaphoreGive(batlog_mutex);
    if (err != ESP_OK) ESP_LOGW(TAG, "battery log load: %s", esp_err_to_name(err));
}

static void batlog_put(int lit_pct, bool eco)
{
    if (!batlog.ready || bat.pct < 0) return;
    xSemaphoreTake(batlog_mutex, portMAX_DELAY);
    batrow_t r = {batlog_seq, (uint32_t)(esp_timer_get_time() / 1000000), (uint16_t)bat.mv, (uint8_t)bat.pct,
                  (uint8_t)(bat.charging | bat.usb << 1 | eco << 2), (uint8_t)lit_pct, {'P', 'b', '1'}};
    esp_err_t err = journal_append(&batlog, &r);
    if (err == ESP_OK) bat_push(&r, NULL);
    xSemaphoreGive(batlog_mutex);
    if (err != ESP_OK) ESP_LOGW(TAG, "battery log write: %s", esp_err_to_name(err));
}

int batlog_snapshot(void **rows)
{
    batrow_t *snapshot = heap_caps_malloc(BATLOG_SLOTS * sizeof *snapshot, MALLOC_CAP_SPIRAM);
    if (!snapshot) return -1;
    xSemaphoreTake(batlog_mutex, portMAX_DELAY);
    int n = bat_n;
    for (int k = 0; k < n; k++) snapshot[k] = bat_rows[(bat_at - n + k + BATLOG_SLOTS) % BATLOG_SLOTS];
    xSemaphoreGive(batlog_mutex);
    *rows = snapshot;
    return n;
}

void batlog_format(const void *rows, int index, char *line, size_t cap)
{
    const batrow_t *r = (const batrow_t *)rows + index;
    snprintf(line, cap, "@B %lu %lu %u %u %u %u\n", (unsigned long)r->seq, (unsigned long)r->up_s,
             r->mv, r->pct, r->flags, r->lit);
}

bool batlog_clear(void)
{
    xSemaphoreTake(batlog_mutex, portMAX_DELAY);
    esp_err_t err = batlog.ready ? esp_partition_erase_range(batlog.part, BATLOG_AT, BATLOG_SECTORS * 4096) : ESP_ERR_INVALID_STATE;
    if (err == ESP_OK) err = journal_clear(&batlog);
    if (err == ESP_OK) bat_at = bat_n = 0;
    xSemaphoreGive(batlog_mutex);
    return err == ESP_OK;
}

static bool pmu_pwr_pressed(void)
{
    int st = pmu_get(AXP_IRQ_STATUS2);
    if (st < 0 || !(st & 0x08)) return false;
    pmu_set(AXP_IRQ_STATUS2, 0x08);
    return true;
}

/* Keep the panel awake independently of CPU speed. Static screens can run
   at 80 MHz. Boost for input, rendering and DMA, then let DFS take over. */
static esp_pm_lock_handle_t lit_cpu, face_cpu, transfer_cpu, lit_awake, usb_awake;
static void pm_start(void)
{
    esp_pm_config_t pm = {.max_freq_mhz = 240, .min_freq_mhz = 80, .light_sleep_enable = true};
    esp_err_t e = esp_pm_configure(&pm);
    if (e != ESP_OK) ESP_LOGW(TAG, "power management off: %s", esp_err_to_name(e));
    ESP_ERROR_CHECK(esp_pm_lock_create(ESP_PM_CPU_FREQ_MAX, 0, "render", &lit_cpu));
    ESP_ERROR_CHECK(esp_pm_lock_create(ESP_PM_CPU_FREQ_MAX, 0, "face", &face_cpu));
    ESP_ERROR_CHECK(esp_pm_lock_create(ESP_PM_CPU_FREQ_MAX, 0, "transfer", &transfer_cpu));
    ESP_ERROR_CHECK(esp_pm_lock_create(ESP_PM_NO_LIGHT_SLEEP, 0, "lit", &lit_awake));
    ESP_ERROR_CHECK(esp_pm_lock_create(ESP_PM_NO_LIGHT_SLEEP, 0, "usb_host", &usb_awake));
    esp_pm_lock_acquire(lit_cpu), esp_pm_lock_acquire(lit_awake);
}

/* light sleep isolates every pin (an S3 workaround, not optional); these must hold through it: the panel's and the
   touch's resets (floating, they reset the chips), the panel's select, the amplifier, I2C and the wake inputs */
static void pm_keep_pins(void)
{
    const gpio_num_t keep[] = {BSP_LCD_RST, BSP_LCD_TOUCH_RST, BSP_LCD_CS, BSP_POWER_AMP_IO,
                              BSP_I2C_SCL, BSP_I2C_SDA, BOOT_GPIO, BSP_LCD_TOUCH_INT};
    for (int k = 0; k < sizeof keep / sizeof keep[0]; k++) gpio_sleep_sel_dis(keep[k]);
}

static void pm_lit(bool lit)
{
    if (lit) esp_pm_lock_acquire(lit_awake);
    else esp_pm_lock_release(lit_awake);
    ESP_LOGI(TAG, "chip %s", lit ? "awake" : "sleeping between wakeups");
}

static void IRAM_ATTR boot_press_isr(void *arg)
{
    /* GPIO wake and the CPU interrupt share a level trigger. Re-arm on release. */
    gpio_intr_disable(BOOT_GPIO);
    BaseType_t woken = pdFALSE;
    xTaskNotifyFromISR((TaskHandle_t)arg, SENSOR_BOOT, eSetBits, &woken);
    if (woken) portYIELD_FROM_ISR();
}

static void wake_audio(void)
{
    if (audio_handle) xTaskNotifyGive(audio_handle);
}

static void sensors_task(void *arg)
{
    bool imu = qmi_init(bsp_i2c_get_handle());
    bool power = pmu_init(bsp_i2c_get_handle());
    if (!power) ESP_LOGW(TAG, "AXP2101 not answering: no battery level, no PWR key");
    int64_t last_bat = 0, last_batlog = esp_timer_get_time();
    int64_t lit_us = 0;
    bool ble_off = false, touch_wake_only = false, eco = false;
    bool usb_guard = false;
    uint8_t imu_mode = QMI_ACCEL_EN;
    gpio_config_t io = {.pin_bit_mask = 1ULL << BOOT_GPIO, .mode = GPIO_MODE_INPUT, .pull_up_en = GPIO_PULLUP_ENABLE,
                        .intr_type = GPIO_INTR_LOW_LEVEL};
    ESP_ERROR_CHECK(gpio_config(&io));
    ESP_ERROR_CHECK(gpio_wakeup_enable(BOOT_GPIO, GPIO_INTR_LOW_LEVEL));
    ESP_ERROR_CHECK(gpio_isr_handler_add(BOOT_GPIO, boot_press_isr, xTaskGetCurrentTaskHandle()));
    int64_t last = esp_timer_get_time(), last_log = last, last_save = last;
    int64_t last_boot_press = 0, retry_save = 0;
    int boot_prev = 1;
    float mic_peak = 0;
    for (;;) {
        int level = panel_want;
        int poll_ms = level ? 20 : touch_wake_only && ble_off ? 500 : touch_wake_only ? 200 : eco ? 100 : 50;
        uint32_t events = 0;
        xTaskNotifyWait(0, UINT32_MAX, &events, pdMS_TO_TICKS(poll_ms));
        bool boot_irq = events & SENSOR_BOOT;
        int64_t now = esp_timer_get_time();
        float dt = (now - last) / 1e6f, a[3], g[3];
        if (level) lit_us += now - last;
        last = now;
        bool boot = gpio_get_level(BOOT_GPIO);
        bool boot_pressed = boot_prev && (boot_irq || !boot) && now - last_boot_press >= 30000;
        if (boot_pressed) {
            last_boot_press = now;
            ESP_LOGI(TAG, "BOOT pressed");
        }
        bool have_gyro = level && (imu_mode & QMI_GYRO_EN);
        bool have_a = imu && !touch_wake_only && (imu_mode & QMI_ACCEL_EN) && qmi_read(a, have_gyro ? g : NULL);
        bool pwr = power && !touch_wake_only && pmu_pwr_pressed();
        bool battery = false;
        if (power && (now - last_bat >= (level || bat.charging ? 2000000 : 10000000) ||
                      (!level && (events & SENSOR_UI) && !bat.charging))) {
            last_bat = now;
            battery = pmu_battery();
        }
        /* Don't let a gap in USB frames put the PHY to sleep in the
           middle of a console session. Drop the guard on physical unplug.
           A charger alone never starts a session. */
        if (!usb_guard && bat.usb && usb_serial_jtag_is_connected()) {
            esp_pm_lock_acquire(usb_awake);
            usb_guard = true;
        } else if (usb_guard && battery && !bat.usb) {
            esp_pm_lock_release(usb_awake);
            usb_guard = false;
        }
        ui_lock();
        ble_phone_poll();
        static bool real_time;
        if (!real_time && time(NULL) > 1735689600) { /* the phone just set the real clock */
            real_time = true;
            size_t n;
            const pet_t *pet = pip_pet_state(&n);
            if (pet->last < 1735689600) pip_pet_rebase(time(NULL)); /* he lived on a made-up clock: no jump in age */
        }
        if (have_a) {
            shell_imu(a[0], a[1], a[2], dt);
            if (have_gyro) shell_gyro(g[0], g[1], g[2], dt);
        }
        if (mic_db() > mic_peak) mic_peak = mic_db();
        shell_time(pet_clock(), tz_min);
        /* the bottom key is GPIO 0; the top one reaches us as the AXP2101's short-press interrupt
           (a long press is the PMU's own power off) */
        if (boot_pressed) shell_button(PIP_BTN_BOOT);
        if (boot && (!boot_prev || boot_pressed)) shell_button_up(PIP_BTN_BOOT);
        if (pwr) shell_button(PIP_BTN_PWR);
        if (battery) shell_battery(bat.pct, bat.charging);
        const char *screen = shell_where();
        pip_info_t in;
        pip_get_info(&in);
        int next_level = pip_display_level();
        bool was_locked = touch_wake_only;
        touch_wake_only = pip_touch_wake_only();
        eco = pip_eco_on();
        bool maximum = pip_maxsave_on();
        bool max_changed = atomic_exchange(&max_saving, maximum) != maximum;
        uint8_t next_imu = touch_wake_only ? 0 : QMI_ACCEL_EN;
        if (next_level && shell_gyro_wanted()) next_imu |= QMI_GYRO_EN;
        bool want_mic = shell_mic_wanted();
        bool quiet = !android_link_updating() && (pip_manual_sleeping() ||
                     (eco && !next_level && (maximum || !android_link_keep_radio())));
        ui_unlock();
        if (was_locked && !touch_wake_only && power) (void)pmu_pwr_pressed();
        if (boot && (!boot_prev || boot_irq)) gpio_intr_enable(BOOT_GPIO);
        if (atomic_exchange(&mic_requested, want_mic) != want_mic) {
            if (mic_handle) xTaskNotifyGive(mic_handle);
            wake_audio();
        }
        boot_prev = boot;
        if (quiet != ble_off) ble_off = quiet, ble_quiet(quiet);
        if (next_level && !level) pm_lit(true);
        if (next_level != level || max_changed) {
            panel_want = next_level;
            xTaskNotify(panel_handle, PANEL_STATE, eSetBits);
        }
        if (!next_level && level) pm_lit(false);
        if (next_level && !level) last_bat = bat.charging ? last_bat : 0;
        if (imu && next_imu != imu_mode && qmi_write(QMI_CTRL7, next_imu) == ESP_OK) imu_mode = next_imu;
        if (now - last_save >= SAVE_EVERY_S * 1000000LL && now >= retry_save) {
            if (pet_checkpoint()) last_save = now;
            else retry_save = now + 15000000;
        }
        /* Local controls can move continuously (the timer arc). Coalesce their writes. */
        static int64_t last_settings;
        if (now - last_settings >= (next_level ? 500000 : 5000000)) {
            last_settings = now;
            settings_save();
        }
        if (now - last_batlog >= 60000000) {
            batlog_put((int)(lit_us * 100 / (now - last_batlog)), eco);
            last_batlog = now;
            lit_us = 0;
        }

        if (now - last_log > 5000000 && !usb_serial_jtag_is_connected() && !debug_streaming()) {
            last_log = now;
            atomic_store(&frames_sent, 0);
            atomic_store(&touch_reads, 0);
        } else if (now - last_log > 5000000) {
            perf_log(screen, now - last_log,
                     lvgl_handle ? uxTaskGetStackHighWaterMark(lvgl_handle) : 0,
                     audio_handle ? uxTaskGetStackHighWaterMark(audio_handle) : 0,
                     ble_stack_min());
            last_log = now;
            char note[96]; /* the developer HUD's last line: what only the board knows */
            snprintf(note, sizeof note, "озу %u К · psram %.1f М · лицо %.0f мс", (unsigned)(heap_caps_get_free_size(MALLOC_CAP_INTERNAL) / 1024),
                     heap_caps_get_free_size(MALLOC_CAP_SPIRAM) / 1048576.0f, face_ms[0]);
            ui_lock();
            pip_dev_note(note);
            ui_unlock();
            ESP_LOGI(TAG, "mood=%s reaction=%s steps=%d face=%.1f ms refresh=%.1f ms accel=(%.2f %.2f %.2f) free psram=%u internal=%u",
                     in.mood, in.reaction, in.steps, in.frame_ms, refr_ms, have_a ? a[0] : 0, have_a ? a[1] : 0,
                     have_a ? a[2] : 0, (unsigned)heap_caps_get_free_size(MALLOC_CAP_SPIRAM), (unsigned)heap_caps_get_free_size(MALLOC_CAP_INTERNAL));
            ESP_LOGI(TAG, "face draw %.1f ms on two cores (bands %.1f / %.1f ms), battery %s %d mV%s%s", face_ms[0], face_ms[1], face_ms[2],
                     shell_battery_text(), bat.mv, bat.usb ? ", USB" : "", pip_eco_on() ? ", eco" : "");
            ESP_LOGI(TAG, "screen %s: %d frames/s to the panel, render %.1f ms", screen, atomic_exchange(&frames_sent, 0) / 5, render_ms);
            ESP_LOGI(TAG, "panel: TE wait %.1f ms (in parallel), stream %.0f rows/ms (%.1f MB/s)", te_wait_ms, stream_rows_per_ms, stream_mb_s);
            /* the averages above hide a single slow frame: the worst of the last 5 s, and what was on */
            const char *wm, *wr;
            ui_lock();
            float wf = pip_frame_worst(5, &wm, &wr);
            ui_unlock();
            ESP_LOGI(TAG, "worst in 5 s: Pip's frame %.0f ms (%s%s%s), refresh %.0f ms (%s), face draw %.0f ms", wf, wm, *wr ? ", " : "", wr,
                     refr_worst, refr_worst_on, face_worst);
            refr_worst = face_worst = 0;
            if (mic_on()) ESP_LOGI(TAG, "mic: %.0f dB, loudest %.0f dB in 5 s%s", mic_db(), mic_peak, mic_blowing() ? ", blowing" : "");
            mic_peak = 0;
            ESP_LOGI(TAG, "pet: %02d h food=%.2f energy=%.2f fun=%.2f love=%.2f walk=%.2f day=%+.2f %s", in.hour, in.food,
                     in.energy, in.fun, in.love, in.walk, in.day_mood, in.asleep ? "asleep" : "awake");
        }
    }
}

/* RX can start the paired TX clock without opening the speaker. Remember
   the board's TX handle so the audio task can also release that PM lock. */
static _Atomic(i2s_chan_handle_t) codec_tx;
esp_err_t keypet_codec_stop(i2s_chan_handle_t channel)
{
    i2s_chan_info_t info;
    esp_err_t err = i2s_channel_get_info(channel, &info);
    if (err != ESP_OK) return err;
    if (info.dir == I2S_DIR_TX) codec_tx = channel;
    return info.is_enabled ? i2s_channel_disable(channel) : ESP_OK;
}

/* Pip's voice through the ES8311 codec. */
#define AUDIO_RATE 16000
#define MIC_GAIN_DB 24 /* ui/mic.c's MIC_SPL_OFFSET assumes this */

/* the ES7210 microphones on the same I2S as the speaker (so the same rate): 20 ms at a time into the meter */
static void mic_task(void *arg)
{
    esp_codec_dev_handle_t mic = bsp_audio_codec_microphone_init();
    esp_codec_dev_sample_info_t fs = {.sample_rate = AUDIO_RATE, .channel = 1, .bits_per_sample = 16};
    if (!mic) {
        ESP_LOGW(TAG, "microphone init failed");
        mic_active = false;
        wake_audio();
        mic_handle = NULL;
        vTaskDelete(NULL);
        return;
    }
    static int16_t buf[AUDIO_RATE / 50];
    /* BSP starts both I2S channels. Even if eco is enabled on boot, open
       the capture path once so the codec can also stop the RX DMA. */
    bool open = esp_codec_dev_open(mic, &fs) == ESP_CODEC_DEV_OK;
    if (open) esp_codec_dev_set_in_gain(mic, MIC_GAIN_DB);
    for (;;) {
        if (!mic_requested) {
            if (open) {
                esp_codec_dev_close(mic);
                mic_stop();
                open = false;
            }
            mic_active = false;
            wake_audio();
            ulTaskNotifyTake(pdTRUE, portMAX_DELAY);
            continue;
        }
        if (!open) {
            mic_active = true;
            open = esp_codec_dev_open(mic, &fs) == ESP_CODEC_DEV_OK;
            if (!open) { ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(500)); continue; }
            esp_codec_dev_set_in_gain(mic, MIC_GAIN_DB);
        }
        if (esp_codec_dev_read(mic, buf, sizeof buf) == ESP_CODEC_DEV_OK) mic_feed(buf, AUDIO_RATE / 50, AUDIO_RATE);
        else ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(20));
    }
}

static void audio_task(void *arg)
{
    esp_codec_dev_handle_t spk = bsp_audio_codec_speaker_init();
    if (!spk) {
        ESP_LOGW(TAG, "speaker init failed");
        if (xTaskCreate(mic_task, "mic", 3072, NULL, 4, &mic_handle) != pdPASS)
            ESP_LOGW(TAG, "Microphone task unavailable");
        audio_handle = NULL;
        vTaskDelete(NULL);
        return;
    }
    esp_codec_dev_sample_info_t fs = {.sample_rate = AUDIO_RATE, .channel = 1, .bits_per_sample = 16};
    bool open = esp_codec_dev_open(spk, &fs) == ESP_CODEC_DEV_OK;
    if (open) esp_codec_dev_set_out_vol(spk, 70);
    if (xTaskCreate(mic_task, "mic", 3072, NULL, 4, &mic_handle) != pdPASS)
        ESP_LOGW(TAG, "Microphone task unavailable");
    static int16_t buf[256];
    for (;;) {
        if (!voice_busy()) {
            if (!mic_requested && (!mic_handle || !mic_active)) {
                if (open) esp_codec_dev_close(spk), open = false;
                i2s_chan_handle_t tx = codec_tx;
                if (tx) ESP_ERROR_CHECK_WITHOUT_ABORT(keypet_codec_stop(tx));
            }
            ulTaskNotifyTake(pdTRUE, portMAX_DELAY);
            continue;
        }
        if (!open) {
            open = esp_codec_dev_open(spk, &fs) == ESP_CODEC_DEV_OK;
            if (open) esp_codec_dev_set_out_vol(spk, 70);
        }
        voice_render(buf, 256);
        if (open) esp_codec_dev_write(spk, buf, sizeof buf);
        else vTaskDelay(pdMS_TO_TICKS(16));
    }
}

/* ---------- the display: our own LVGL port, synced to the panel's scan ----------
   The panel's TE (tearing effect) pulse is wired to GPIO 13 (found by probing: 60 Hz, high in vertical blanking);
   the BSP does not use it. LVGL draws only what changed into a full frame buffer in PSRAM (direct mode). When a
   frame is done the changed rows wait for TE and then stream to the panel without a pause, byte-swapped through two
   internal DMA bounce buffers at 80 MHz QSPI: faster than the scan, so the scan, starting right behind us, never
   overtakes a half-sent eye. LVGL draws byte-swapped, so the rows go straight from the frame. */
#define LCD_TE_GPIO 13
#define LCD_QSPI_HZ (80 * 1000 * 1000)
#define LCD_W BSP_LCD_H_RES
#define LCD_H BSP_LCD_V_RES
#define LCD_CHUNK 8192 /* rows go out in chunks this big through two internal DMA buffers (12 KB: barely faster) */
#define LCD_QUEUE 3     /* SPI transactions in flight (the two chunks and the window commands) */
static esp_lcd_panel_io_handle_t lcd_io;
static esp_lcd_panel_handle_t lcd_panel;
static esp_lcd_touch_handle_t lcd_touch;
static SemaphoreHandle_t te_sem, chunk_free, ui_mutex, flushed;
static uint8_t *chunk_buf[2]; /* internal DMA buffers the rows go out through, allocated once */
static lv_area_t partial[4];
static unsigned partial_count, windows;
static lv_area_t box, dirty = {LCD_W, LCD_H, -1, -1}; /* the rows to send, the rows changed so far */
static const uint8_t *frame;
static uint32_t frame_stride;
static uint32_t dirty_pixels, frame_pixels;
static const char *frame_screen;
static atomic_bool panel_retry;
static portMUX_TYPE stats_mux = portMUX_INITIALIZER_UNLOCKED;
#define FRAME_BUCKETS 201
static struct {
    uint32_t buckets[FRAME_BUCKETS], count, pixels, sent, errors, early;
    int64_t last_flush, scene_start;
    const char *scene;
    uint32_t mutex_wait, mutex_held;
} perf;
static int64_t mutex_since;
static unsigned mutex_depth;
static atomic_uint ui_waiters;
static lv_display_t *disp_flushing;
/* stream_rows_per_ms must stay well above the scan's ~28 rows/ms */

void ui_lock(void)
{
    int64_t start = esp_timer_get_time();
    ++ui_waiters;
    xSemaphoreTakeRecursive(ui_mutex, portMAX_DELAY);
    --ui_waiters;
    if (mutex_depth++ == 0) {
        mutex_since = esp_timer_get_time();
        uint32_t wait = (uint32_t)(mutex_since - start);
        portENTER_CRITICAL(&stats_mux);
        if (wait > perf.mutex_wait) perf.mutex_wait = wait;
        portEXIT_CRITICAL(&stats_mux);
    }
}

void ui_unlock(void)
{
    if (--mutex_depth == 0) {
        uint32_t held = (uint32_t)(esp_timer_get_time() - mutex_since);
        portENTER_CRITICAL(&stats_mux);
        if (held > perf.mutex_held) perf.mutex_held = held;
        portEXIT_CRITICAL(&stats_mux);
    }
    xSemaphoreGiveRecursive(ui_mutex);
}

static unsigned frame_percentile(const uint32_t *buckets, unsigned pct)
{
    uint32_t samples = 0;
    for (unsigned i = 0; i < FRAME_BUCKETS; i++) samples += buckets[i];
    if (!samples) return 0;
    uint32_t rank = (samples * pct + 99) / 100;
    for (unsigned i = 0; i < FRAME_BUCKETS; i++) {
        if (buckets[i] >= rank) return i;
        rank -= buckets[i];
    }
    return FRAME_BUCKETS - 1;
}

static void perf_log(const char *screen, int64_t interval, UBaseType_t ui, UBaseType_t audio, UBaseType_t ble)
{
    uint32_t buckets[FRAME_BUCKETS], n, pixels, sent, errors, early, wait, held;
    portENTER_CRITICAL(&stats_mux);
    memcpy(buckets, perf.buckets, sizeof buckets);
    memset(perf.buckets, 0, sizeof perf.buckets);
    n = perf.count; pixels = perf.pixels; sent = perf.sent; errors = perf.errors; early = perf.early;
    if (n && perf.scene) screen = perf.scene;
    if (perf.scene_start) interval = esp_timer_get_time() - perf.scene_start;
    perf.scene_start = 0;
    wait = perf.mutex_wait; held = perf.mutex_held;
    perf.count = perf.pixels = perf.sent = perf.errors = perf.early = perf.mutex_wait = perf.mutex_held = 0;
    portEXIT_CRITICAL(&stats_mux);
    ESP_LOGI(TAG, "perf %s fps=%.1f frame p50=%u p95=%u ms pixels=%" PRIu32 "/%" PRIu32 " spi_err=%" PRIu32
             " te_timeout=%" PRIu32 " UI wait/hold max=%.1f/%.1f ms heap_min=%u dma_max=%u stack_min ui/audio/ble=%u/%u/%u touch_reads=%u",
             screen, interval > 0 ? n * 1000000.0f / interval : 0, frame_percentile(buckets, 50),
             frame_percentile(buckets, 95), pixels, sent, errors, early, wait / 1000.0f, held / 1000.0f,
             (unsigned)heap_caps_get_minimum_free_size(MALLOC_CAP_INTERNAL),
             (unsigned)heap_caps_get_largest_free_block(MALLOC_CAP_DMA | MALLOC_CAP_INTERNAL),
             (unsigned)ui, (unsigned)audio, (unsigned)ble, atomic_exchange(&touch_reads, 0));
}

static void brightness(int percent) /* the CO5300's 0x51, as the BSP sends it */
{
    uint8_t v = (uint8_t)(percent * 255 / 100);
    esp_lcd_panel_io_tx_param(lcd_io, 0x02 << 24 | 0x51 << 8, &v, 1);
}

static void IRAM_ATTR te_isr(void *arg)
{
    BaseType_t woken = pdFALSE;
    xSemaphoreGiveFromISR(te_sem, &woken);
    if (woken) portYIELD_FROM_ISR();
}

static bool IRAM_ATTR chunk_sent(esp_lcd_panel_io_handle_t io, esp_lcd_panel_io_event_data_t *ev, void *ctx)
{
    BaseType_t woken = pdFALSE;
    xSemaphoreGiveFromISR(chunk_free, &woken);
    return woken == pdTRUE;
}

static void flush_cb(lv_display_t *d, const lv_area_t *a, uint8_t *px)
{
    /* direct mode, drawn byte-swapped as the panel wants it: px is the whole frame. Collect the changed rows and,
       when the frame is complete, hand them to the panel task; LVGL may not draw into the frame again until they
       are out (flush_ready comes from there), but the face can render the next frame meanwhile. */
    dirty_pixels += lv_area_get_size(a);
    if (partial_count < 4)
        partial[partial_count] = (lv_area_t){a->x1 & ~1, a->y1 & ~1, a->x2 | 1, a->y2 | 1};
    partial_count++;
    if (a->x1 < dirty.x1) dirty.x1 = a->x1;
    if (a->x2 > dirty.x2) dirty.x2 = a->x2;
    if (a->y1 < dirty.y1) dirty.y1 = a->y1;
    if (a->y2 > dirty.y2) dirty.y2 = a->y2;
    if (!lv_display_flush_is_last(d)) { lv_display_flush_ready(d); return; }
    render_ms += ((esp_timer_get_time() - render_start) / 1000.0f - render_ms) * 0.1f;
    box = (lv_area_t){dirty.x1 & ~1, dirty.y1 & ~1, dirty.x2 | 1, dirty.y2 | 1};
    if (box.x2 >= LCD_W) box.x2 = LCD_W - 1;
    if (box.y2 >= LCD_H) box.y2 = LCD_H - 1;
    dirty = (lv_area_t){LCD_W, LCD_H, -1, -1};
    windows = 0;
    if (partial_count > 1 && partial_count <= 4) {
        uint32_t pixels = 0;
        for (unsigned i = 0; i < partial_count; i++) pixels += lv_area_get_size(&partial[i]);
        if (pixels + 4096 * partial_count < lv_area_get_size(&box)) windows = partial_count;
    }
    partial_count = 0;
    frame = px;
    frame_pixels = dirty_pixels;
    dirty_pixels = 0;
    disp_flushing = d;
    frame_screen = shell_where();
    xSemaphoreTake(flushed, 0); /* a "done" left over from a flush nobody waited for */
    xTaskNotify(panel_handle, PANEL_FRAME, eSetBits);
}

/* One address window for the rows, then the pixels in chunks: copied from the PSRAM frame into one internal
   buffer while the other goes out by DMA (RAMWR, then "memory write continue"). No allocation per frame: the SPI
   driver's own bounce buffers came from the little internal RAM left with BLE on and slowed the stream. */
static esp_err_t rows_out(const lv_area_t *r, const uint8_t *src)
{
    const int x1 = r->x1 + 6, x2 = r->x2 + 6;
    uint8_t ca[4] = {x1 >> 8, x1 & 0xFF, x2 >> 8, x2 & 0xFF};
    uint8_t ra[4] = {r->y1 >> 8, r->y1 & 0xFF, r->y2 >> 8, r->y2 & 0xFF};
    esp_err_t err = esp_lcd_panel_io_tx_param(lcd_io, 0x02 << 24 | 0x2A << 8, ca, 4);
    if (err == ESP_OK) err = esp_lcd_panel_io_tx_param(lcd_io, 0x02 << 24 | 0x2B << 8, ra, 4);
    if (err != ESP_OK) return err;

    size_t row_bytes = (size_t)lv_area_get_width(r) * 2;
    size_t total = row_bytes * lv_area_get_height(r), off = 0;
    src += r->y1 * frame_stride + r->x1 * 2;
    for (int n = 0; off < total; n ^= 1) {
        size_t len = total - off < LCD_CHUNK ? total - off : LCD_CHUNK;
        if (!xSemaphoreTake(chunk_free, pdMS_TO_TICKS(100))) {
            err = ESP_ERR_TIMEOUT;
            break;
        }
        if (row_bytes == frame_stride) memcpy(chunk_buf[n], src + off, len);
        else {
            for (size_t copied = 0; copied < len;) {
                size_t at = off + copied, col = at % row_bytes;
                size_t part = row_bytes - col < len - copied ? row_bytes - col : len - copied;
                memcpy(chunk_buf[n] + copied, src + at / row_bytes * frame_stride + col, part);
                copied += part;
            }
        }
        err = esp_lcd_panel_io_tx_color(lcd_io, 0x32 << 24 | (off ? 0x3C : 0x2C) << 8, chunk_buf[n], len);
        if (err != ESP_OK) {
            xSemaphoreGive(chunk_free);
            break;
        }
        off += len;
    }
    /* Each queued DMA transaction owns its permit until its completion callback. */
    for (int k = 0; k < 2; k++) {
        if (!xSemaphoreTake(chunk_free, pdMS_TO_TICKS(200))) {
            ESP_LOGE(TAG, "panel DMA stopped completing; resetting SPI via restart");
            esp_restart();
        }
    }
    for (int k = 0; k < 2; k++) xSemaphoreGive(chunk_free);
    return err;
}

/* sends the changed rows: on the next blanking, in one go (one address window, the SPI driver streams the rest).
   Above LVGL's priority so it starts the moment the pulse comes. (Pausing the face meanwhile was tried: the stream
   got no faster, the face 8 ms slower.) */
static void panel_task(void *arg)
{
    for (;;) {
        uint32_t events;
        if (xTaskNotifyWait(0, UINT32_MAX, &events, portMAX_DELAY) != pdTRUE) continue;
        int level = panel_want, was = panel_lit;
        if (!level && was) {
            panel_lit = 0;
            gpio_intr_disable(LCD_TE_GPIO);
            brightness(0);
            ESP_ERROR_CHECK_WITHOUT_ABORT(esp_lcd_panel_disp_on_off(lcd_panel, false));
            /* CO5300 Sleep In/Out keeps the QSPI setup and avoids a reset and full init on wake. */
            ESP_ERROR_CHECK_WITHOUT_ABORT(esp_lcd_panel_io_tx_param(lcd_io, 0x02 << 24 | 0x10 << 8, NULL, 0));
            vTaskDelay(pdMS_TO_TICKS(120));
        } else if (level) {
            if (!was) {
                ESP_ERROR_CHECK_WITHOUT_ABORT(esp_lcd_panel_io_tx_param(lcd_io, 0x02 << 24 | 0x11 << 8, NULL, 0));
                vTaskDelay(pdMS_TO_TICKS(120));
                ESP_ERROR_CHECK_WITHOUT_ABORT(esp_lcd_panel_disp_on_off(lcd_panel, true));
                gpio_intr_enable(LCD_TE_GPIO);
                atomic_store(&panel_retry, true); /* redraw anything that changed while asleep */
            }
            int pct = bright;
            if (max_saving && pct > 25) pct = 25;
            if (level != was || (events & PANEL_STATE)) brightness(pct * level / 100);
            panel_lit = level;
            if (!was && lvgl_handle) xTaskNotify(lvgl_handle, UI_PANEL, eSetBits);
        }
        if (level != was) ESP_LOGI(TAG, "screen %s", !level ? "off" : level < 100 ? "dimmed" : "on");
        if (!(events & PANEL_FRAME)) continue;
        if (!level) {
            lv_display_flush_ready(disp_flushing);
            xSemaphoreGive(flushed);
            continue;
        }
        int64_t t0 = esp_timer_get_time();
        xSemaphoreTake(te_sem, 0);                 /* an old pulse does not count */
        bool te = xSemaphoreTake(te_sem, pdMS_TO_TICKS(25)) == pdTRUE;
        esp_pm_lock_acquire(transfer_cpu);
        int64_t t1 = esp_timer_get_time();
        lv_area_t r = box;
        esp_err_t err = ESP_OK;
        uint32_t pixels = 0;
        for (unsigned i = 0; i < (windows ? windows : 1); i++) {
            const lv_area_t *area = windows ? &partial[i] : &r;
            err = rows_out(area, frame);
            if (err != ESP_OK) break;
            pixels += lv_area_get_size(area);
        }
        int64_t t2 = esp_timer_get_time();
        esp_pm_lock_release(transfer_cpu);
        portENTER_CRITICAL(&stats_mux);
        if (!perf.scene || strcmp(perf.scene, frame_screen)) {
            perf.scene = frame_screen;
            perf.scene_start = t2;
            perf.last_flush = 0;
            perf.count = perf.sent = perf.pixels = perf.early = perf.errors = 0;
            memset(perf.buckets, 0, sizeof perf.buckets);
        }
        perf.early += !te;
        if (err == ESP_OK) {
            int64_t elapsed = perf.last_flush ? (t2 - perf.last_flush) / 1000 : 0;
            if (elapsed && elapsed < 1000) perf.buckets[elapsed < FRAME_BUCKETS ? elapsed : FRAME_BUCKETS - 1]++;
            perf.last_flush = t2;
            perf.count++;
            perf.sent += pixels;
            perf.pixels += frame_pixels;
        } else perf.errors++;
        portEXIT_CRITICAL(&stats_mux);
        if (err == ESP_OK) frames_sent++;
        else {
            ESP_LOGW(TAG, "panel flush: %s", esp_err_to_name(err));
            atomic_store(&panel_retry, true);
        }
        lv_display_flush_ready(disp_flushing);
        xSemaphoreGive(flushed);
        te_wait_ms += ((t1 - t0) / 1000.0f - te_wait_ms) * 0.1f;
        if (t2 > t1) stream_rows_per_ms += (lv_area_get_height(&r) * 1000.0f / (t2 - t1) - stream_rows_per_ms) * 0.1f;
        if (t2 > t1) stream_mb_s += (pixels * 2.0f / (t2 - t1) - stream_mb_s) * 0.1f;
    }
}

/* LVGL waits for a flush by spinning unless given this: block instead, and leave core 0 to the face and BLE */
static void flush_wait(lv_display_t *d)
{
    (void)d;
    xSemaphoreTake(flushed, portMAX_DELAY); /* given by the panel task right after flush_ready */
}

#define MENU_DEMO 0 /* 1: a pretend finger scrolls the menu after boot, to time it (bring-up bench) */
static unsigned touch_failures;
static void touch_read(lv_indev_t *indev, lv_indev_data_t *data)
{
#if MENU_DEMO
    int64_t ms = esp_timer_get_time() / 1000;
    if (ms > 9000) {
        int ph = ms % 1200; /* drag up 300 ms, lift, drag down 300 ms, lift */
        bool down = ph < 300 || (ph >= 600 && ph < 900);
        int t = ph % 600;
        data->point.x = 233;
        data->point.y = ph < 600 ? 380 - t * 260 / 300 : 120 + t * 260 / 300;
        data->state = down ? LV_INDEV_STATE_PRESSED : LV_INDEV_STATE_RELEASED;
        return;
    }
#endif
    esp_lcd_touch_point_data_t p = {0};
    uint8_t n = 0;
    static uint32_t last_ok;
    static lv_indev_data_t previous;
    touch_reads++;
    if (esp_lcd_touch_read_data(lcd_touch) != ESP_OK ||
        esp_lcd_touch_get_data(lcd_touch, &p, &n, 1) != ESP_OK) {
        if (touch_failures < 10) touch_failures++;
        data->point = previous.point;
        bool timed_out = lv_tick_elaps(last_ok) >= 120;
        data->state = timed_out ? LV_INDEV_STATE_RELEASED : previous.state;
        if (timed_out) pip_cancel_taps();
        return;
    }
    touch_failures = 0;
    last_ok = lv_tick_get();
    static bool finger;
    if (finger != (n != 0)) {
        finger = n != 0;
        if (pip_touch_wake_only() && usb_serial_jtag_is_connected())
            ESP_LOGI(TAG, "sleep touch %s", finger ? "down" : "up");
    }
    if (n) data->point.x = p.x, data->point.y = p.y;
    data->state = shell_touch_pressed(n > 0, p.x, p.y)
        ? LV_INDEV_STATE_PRESSED : LV_INDEV_STATE_RELEASED;
    previous = *data;
}

static uint32_t tick_ms(void) { return (uint32_t)(esp_timer_get_time() / 1000); }

static void IRAM_ATTR touch_isr(void *arg)
{
    gpio_intr_disable(BSP_LCD_TOUCH_INT);
    BaseType_t woken = pdFALSE;
    xTaskNotifyFromISR((TaskHandle_t)arg, UI_TOUCH, eSetBits, &woken);
    if (woken) portYIELD_FROM_ISR();
}

static void lvgl_task(void *arg)
{
    lv_display_t *display = lv_display_get_default();
    lv_timer_t *refresh = lv_display_get_refr_timer(display);
    lv_timer_t *touch_timer = lv_indev_get_read_timer(lv_indev_get_next(NULL));
    ESP_ERROR_CHECK(gpio_wakeup_enable(BSP_LCD_TOUCH_INT, GPIO_INTR_LOW_LEVEL));
    ESP_ERROR_CHECK(esp_sleep_enable_gpio_wakeup());
    ESP_ERROR_CHECK(gpio_isr_handler_add(BSP_LCD_TOUCH_INT, touch_isr, xTaskGetCurrentTaskHandle()));
    bool refresh_enabled = true;
    bool touch_irq_masked = false;
    bool touch_paused = false;
    uint32_t events = 0;
    for (;;) {
        bool touch_irq = events & UI_TOUCH;
        if (touch_irq) {
            esp_pm_lock_acquire(lit_cpu);
            touch_failures = 0;
        }
        ui_lock();
        if (events & UI_FRAME) pip_frame_ready();
        bool lit = panel_lit > 0;
        if (lit != refresh_enabled) {
            refresh_enabled = lit;
            /* An LVGL invalidation would otherwise resume its refresh timer during sleep. */
            lv_display_enable_invalidation(display, lit);
            if (lit) lv_timer_resume(refresh);
            else lv_timer_pause(refresh);
        }
        if (lit && atomic_exchange(&panel_retry, false)) lv_obj_invalidate(lv_screen_active());
        /* Manual sleep has no idle I2C reads. Keep LVGL's other timers alive,
           and resume sampling immediately on INT, including short releases. */
        bool retry = touch_failures > 0 && touch_failures < 10;
        bool pause = pip_manual_sleeping() && !touch_irq && !touch_irq_masked &&
                     !pip_touch_tracking() && !retry && gpio_get_level(BSP_LCD_TOUCH_INT);
        if (pause != touch_paused) {
            if (pause) lv_timer_pause(touch_timer);
            else lv_timer_resume(touch_timer);
            touch_paused = pause;
        }
        if (!pause && (touch_irq || !lit)) lv_timer_ready(touch_timer);
        bool dark = !pip_display_on();
        uint32_t wait = lv_timer_handler();
        bool wake = dark && pip_display_on();
        bool locked = pip_touch_wake_only();
        bool manual = pip_manual_sleeping();
        bool tracking = pip_touch_tracking() || touch_failures;
        ui_unlock();
        if (wake && sensors_handle) xTaskNotify(sensors_handle, SENSOR_UI, eSetBits);
        if (touch_irq) esp_pm_lock_release(lit_cpu);
        /* A pending frame notification otherwise lets this high-priority task
           take the mutex back before the sensor or command task can run. */
        if (ui_waiters) vTaskDelay(1);
        touch_irq_masked |= touch_irq;
        if (touch_irq_masked && gpio_get_level(BSP_LCD_TOUCH_INT)) {
            touch_irq_masked = false;
            gpio_intr_enable(BSP_LCD_TOUCH_INT);
        }
        /* In manual sleep the 250 ms tick services the countdown, not touch. */
        uint32_t cap = lit ? 16 : tracking || touch_irq_masked ? 12 : manual ? 250 : locked ? 35 : 40;
        if (!lit && touch_failures >= 10) cap = 250; /* failed bus, avoid an endless 12 ms retry loop */
        if (!lit) wait = cap;
        events = 0;
        xTaskNotifyWait(0, UINT32_MAX, &events, pdMS_TO_TICKS(wait < 1 ? 1 : wait > cap ? cap : wait));
    }
}

static lv_display_t *display_start(void)
{
    /* the panel as bsp_display_new() sets it up, but at 80 MHz instead of 40 */
    const co5300_lcd_init_cmd_t init[] = { /* used during esp_lcd_panel_init only */
        {0xFE, (uint8_t[]){0x20}, 1, 0}, {0x19, (uint8_t[]){0x10}, 1, 0}, {0x1C, (uint8_t[]){0xA0}, 1, 0},
        {0xFE, (uint8_t[]){0x00}, 1, 0}, {0xC4, (uint8_t[]){0x80}, 1, 0}, {0x3A, (uint8_t[]){0x55}, 1, 0},
        {0x35, (uint8_t[]){0x00}, 1, 0}, /* TE on: the pulse on GPIO 13 */
        {0x53, (uint8_t[]){0x20}, 1, 0}, {0x51, (uint8_t[]){0xFF}, 1, 0}, {0x63, (uint8_t[]){0xFF}, 1, 0},
        {0x2A, (uint8_t[]){0x00, 0x06, 0x01, 0xD7}, 4, 0}, {0x2B, (uint8_t[]){0x00, 0x00, 0x01, 0xD1}, 4, 600},
        {0x11, NULL, 0, 600}, {0x29, NULL, 0, 0},
    };
    const spi_bus_config_t bus = CO5300_PANEL_BUS_QSPI_CONFIG(BSP_LCD_PCLK, BSP_LCD_DATA0, BSP_LCD_DATA1, BSP_LCD_DATA2, BSP_LCD_DATA3,
                                                              LCD_CHUNK);
    ESP_ERROR_CHECK(spi_bus_initialize(BSP_LCD_SPI_NUM, &bus, SPI_DMA_CH_AUTO));
    esp_lcd_panel_io_spi_config_t io_cfg = CO5300_PANEL_IO_QSPI_CONFIG(BSP_LCD_CS, chunk_sent, NULL);
    io_cfg.pclk_hz = LCD_QSPI_HZ;
    io_cfg.trans_queue_depth = LCD_QUEUE;
    ESP_ERROR_CHECK(esp_lcd_new_panel_io_spi((esp_lcd_spi_bus_handle_t)BSP_LCD_SPI_NUM, &io_cfg, &lcd_io));
    co5300_vendor_config_t vendor = {.init_cmds = init, .init_cmds_size = sizeof init / sizeof init[0], .flags = {.use_qspi_interface = 1}};
    const esp_lcd_panel_dev_config_t pcfg = {.reset_gpio_num = BSP_LCD_RST, .rgb_ele_order = LCD_RGB_ELEMENT_ORDER_RGB,
                                             .bits_per_pixel = BSP_LCD_BITS_PER_PIXEL, .vendor_config = &vendor};
    ESP_ERROR_CHECK(esp_lcd_new_panel_co5300(lcd_io, &pcfg, &lcd_panel));
    esp_lcd_panel_set_gap(lcd_panel, 0x06, 0);
    esp_lcd_panel_reset(lcd_panel);
    esp_lcd_panel_init(lcd_panel);
    esp_lcd_panel_disp_on_off(lcd_panel, true);

    te_sem = xSemaphoreCreateBinary();
    chunk_free = xSemaphoreCreateCounting(2, 2);
    for (int k = 0; k < 2; k++) chunk_buf[k] = heap_caps_malloc(LCD_CHUNK, MALLOC_CAP_DMA | MALLOC_CAP_INTERNAL);
    assert(chunk_buf[0] && chunk_buf[1]);
    flushed = xSemaphoreCreateBinary();
    ui_mutex = xSemaphoreCreateRecursiveMutex();
    gpio_config_t te = {.pin_bit_mask = 1ULL << LCD_TE_GPIO, .mode = GPIO_MODE_INPUT, .intr_type = GPIO_INTR_POSEDGE};
    gpio_config(&te);
    gpio_install_isr_service(0);
    gpio_isr_handler_add(LCD_TE_GPIO, te_isr, NULL);

    lv_init();
    lv_tick_set_cb(tick_ms);
    lv_display_t *disp = lv_display_create(LCD_W, LCD_H);
    frame_stride = lv_draw_buf_width_to_stride(LCD_W, LV_COLOR_FORMAT_RGB565_SWAPPED);
    size_t fb_size = frame_stride * LCD_H;
    void *fb = heap_caps_aligned_alloc(64, fb_size, MALLOC_CAP_SPIRAM);
    assert(fb);
    lv_display_set_color_format(disp, LV_COLOR_FORMAT_RGB565_SWAPPED); /* big-endian, as the panel takes it */
    lv_display_set_buffers(disp, fb, NULL, fb_size, LV_DISPLAY_RENDER_MODE_DIRECT);
    lv_display_set_flush_cb(disp, flush_cb);
    lv_display_set_flush_wait_cb(disp, flush_wait);

    bsp_display_cfg_t tcfg = {.touch_flags = {.swap_xy = 0, .mirror_x = 1, .mirror_y = 1}};
    ESP_ERROR_CHECK(bsp_touch_new(&tcfg, &lcd_touch));
    lv_indev_t *indev = lv_indev_create();
    lv_indev_set_type(indev, LV_INDEV_TYPE_POINTER);
    lv_indev_set_read_cb(indev, touch_read);
    BaseType_t panel_created = xTaskCreatePinnedToCore(panel_task, "panel", 4096, NULL, 7, &panel_handle, 0);
    ESP_ERROR_CHECK(panel_created == pdPASS ? ESP_OK : ESP_ERR_NO_MEM);
    return disp;
}

/* Pip's eyes on both cores: the LVGL task renders one band of rows, this worker the other */
static TaskHandle_t face_worker;
static SemaphoreHandle_t face_done;
static struct { void (*job)(void *, int, int); void *ctx; int y0, y1; } face_band;

static void face_worker_task(void *arg)
{
    for (;;) {
        ulTaskNotifyTake(pdTRUE, portMAX_DELAY);
        int64_t t = esp_timer_get_time();
        face_band.job(face_band.ctx, face_band.y0, face_band.y1);
        face_last_worker_us = (float)(esp_timer_get_time() - t);
        face_ms[2] += (face_last_worker_us / 1000.0f - face_ms[2]) * 0.1f;
        xSemaphoreGive(face_done);
    }
}

static float face_split = 0.5f; /* share of the rows for the worker, steered so both bands take as long */
static void face_two_cores(void (*job)(void *, int, int), void *ctx, int y0, int y1)
{
    int mid = y0 + (int)((y1 - y0) * face_split);
    face_band.job = job, face_band.ctx = ctx, face_band.y0 = y0, face_band.y1 = mid;
    int64_t t0 = esp_timer_get_time();
    xTaskNotifyGive(face_worker);
    job(ctx, mid, y1);
    int64_t t1 = esp_timer_get_time();
    xSemaphoreTake(face_done, portMAX_DELAY);
    int64_t t2 = esp_timer_get_time();
    face_ms[0] += ((t2 - t0) / 1000.0f - face_ms[0]) * 0.1f;
    if ((t2 - t0) / 1000.0f > face_worst) face_worst = (t2 - t0) / 1000.0f;
    face_ms[1] += ((t1 - t0) / 1000.0f - face_ms[1]) * 0.1f;
    /* worker band ~ t2 - t0 when it finishes last; move the split toward the slower side's lighter share */
    float mine = (float)(t1 - t0), theirs = face_last_worker_us;
    if (mine + theirs > 0) face_split += 0.15f * (mine - theirs) / (mine + theirs);
    face_split = face_split < 0.15f ? 0.15f : face_split > 0.85f ? 0.85f : face_split;
}

/* The face renders in the background: this task draws the next frame (with the worker, on both cores) while LVGL
   shows the current one. Below LVGL's priority on core 0, so LVGL's own drawing goes first there. */
static TaskHandle_t face_master;
static struct { face_t *f; uint16_t *buf; int w, h; } face_job;

static void face_master_task(void *arg)
{
    for (;;) {
        ulTaskNotifyTake(pdTRUE, portMAX_DELAY);
        esp_pm_lock_acquire(face_cpu);
        face_draw(face_job.f, face_job.buf, face_job.w, face_job.h);
        esp_pm_lock_release(face_cpu);
        face_busy = 0;
        if (lvgl_handle) xTaskNotify(lvgl_handle, UI_FRAME, eSetBits);
    }
}

static void face_start_bg(face_t *f, uint16_t *buf, int w, int h)
{
    face_job.f = f, face_job.buf = buf, face_job.w = w, face_job.h = h;
    face_busy = 1;
    xTaskNotifyGive(face_master);
}

/* how long LVGL spends on a refresh (render + flush to the panel), averaged, for the status line */
static int64_t refr_start;
static void refr_cb(lv_event_t *e)
{
    if (lv_event_get_code(e) == LV_EVENT_RENDER_START) {
        esp_pm_lock_acquire(lit_cpu);
        render_start = esp_timer_get_time();
        return;
    }
    if (lv_event_get_code(e) == LV_EVENT_RENDER_READY) {
        esp_pm_lock_release(lit_cpu);
        return;
    }
    if (lv_event_get_code(e) == LV_EVENT_REFR_START) refr_start = esp_timer_get_time();
    else {
        float ms = (esp_timer_get_time() - refr_start) / 1000.0f;
        refr_ms += (ms - refr_ms) * 0.1f;
        if (ms > refr_worst) refr_worst = ms, refr_worst_on = shell_where();
    }
}

void app_main(void)
{
    debug_usb_init();
    pm_start();
    esp_err_t err = nvs_flash_init();
    if (err != ESP_OK) {
        ESP_LOGE(TAG, "NVS unavailable (%s). Data preserved. Recover with compatible firmware.", esp_err_to_name(err));
        return;
    }

    settings_mutex = xSemaphoreCreateMutex();
    configASSERT(settings_mutex);
    face_done = xSemaphoreCreateBinary();
    /* on the core LVGL is not pinned to; same priority so it gets the CPU as soon as a band is ready */
    if (face_done && xTaskCreatePinnedToCore(face_worker_task, "face", 6144, NULL, 6, &face_worker, 1) == pdPASS) {
        face_parallel = face_two_cores;
        if (xTaskCreatePinnedToCore(face_master_task, "face bg", 6144, NULL, 4, &face_master, 0) == pdPASS)
            face_start = face_start_bg;
    }
    if (!face_start) ESP_LOGW(TAG, "Using synchronous renderer");
    lv_display_t *disp = display_start();
    pm_keep_pins(); /* after the drivers set them up */
    i2c_scan(bsp_i2c_get_handle());

    ui_lock();
    lv_rand_set_seed(esp_random());
    voice_init(AUDIO_RATE);
    settings_load(); /* apply sound, theme and the other preferences before drawing or playing anything */
    lv_display_add_event_cb(disp, refr_cb, LV_EVENT_REFR_START, NULL);
    lv_display_add_event_cb(disp, refr_cb, LV_EVENT_REFR_READY, NULL);
    lv_display_add_event_cb(disp, refr_cb, LV_EVENT_RENDER_START, NULL);
    lv_display_add_event_cb(disp, refr_cb, LV_EVENT_RENDER_READY, NULL);
    shell_create();
    pip_wake_up(); /* out of black, sleepy, a shake */
    if (DEV_MODE) pip_dev(true);
    pet_load();
    shell_time(pet_clock(), tz_min);
    mic_requested = shell_mic_wanted();
#if MENU_DEMO
    shell_button(PIP_BTN_PWR); /* into the menu */
#endif
    ui_unlock();
    esp_pm_lock_release(lit_cpu); /* startup ends here, subsequent boosts are scoped to work */
    ESP_ERROR_CHECK(xTaskCreatePinnedToCore(lvgl_task, "lvgl", 8192, NULL, 6, &lvgl_handle, 0) == pdPASS ? ESP_OK : ESP_ERR_NO_MEM); /* core 0; the face worker has core 1 */

    batlog_mutex = xSemaphoreCreateMutex();
    configASSERT(batlog_mutex);
    voice_on_sound(wake_audio);

    /* The navigation button can open the largest maze from this task. */
    ESP_ERROR_CHECK(xTaskCreate(sensors_task, "sensors", 6144, NULL, 5, &sensors_handle) == pdPASS ? ESP_OK : ESP_ERR_NO_MEM);
    if (xTaskCreate(audio_task, "audio", 4096, NULL, 6, &audio_handle) != pdPASS) {
        ESP_LOGW(TAG, "Speaker task unavailable");
        if (xTaskCreate(mic_task, "mic", 3072, NULL, 4, &mic_handle) != pdPASS)
            ESP_LOGW(TAG, "Microphone task unavailable");
    }
    batlog_load();
    ble_start();
    debug_start();
}
