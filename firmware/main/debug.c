/* The debug link over USB: a status line a second and the day's history out, text commands in.
   tools/pipdebug.py talks to it. Lines out start with '@' so they stand out of the log:
     @S {json}          now: mood, why, needs, valence, features, the worst frame of the last 5 s (fw)...
     @H t mood f e fu l w day v asleep why   one history row (a minute each, the last 24 h; kept in flash)
     @N a,b,c           mood names, in order
     @K name value min max   one knob of the mood tree (pet_knobs[]), a line each, then
     @T {json}          the urges [need, line, mood, other face]
   why = [kind, which, value]: the branch of the tree that picked the mood (ui/pet.h pet_mood_why).
   Commands in: mood <i> | auto | react <i> <s> | need <0-4> <v> | day <v> | annoy <v> | urge <i> <line>
                pool <great> <good> <meh> | set <knob> <v> | feat <f> <0|1> | eco <0|1> | bat [clear] | demo <s> [i ...] | hist | names | tune
                open <app> | home | btn <0|1> | meet | feed | play | sleep | wake | rare [mood] | game <0 won|1 lost|2 record> */
#include "board.h"
#include "android_link.h"
#include "fast_ota.h"
#include <stdatomic.h>
#include "journal.h"
#include "esp_log.h"
#include "esp_pm.h"
#include "driver/usb_serial_jtag.h"
#include "driver/usb_serial_jtag_vfs.h"
#include "esp_app_desc.h"
#include "esp_heap_caps.h"
#include "esp_partition.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/task.h"
#include "mic.h"
#include "pet.h"
#include "pip.h"
#include "profile.h"
#include "phone.h"
#include "shell.h"
#include "theme.h"
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define HIST_N (24 * 60)
typedef struct { int32_t t; uint8_t mood, need[5], why; int8_t day, v; uint8_t asleep, tag[2]; } hist_t; /* 16 bytes */
#define HIST_TAG(h) ((h).tag[0] == 'P' && (h).tag[1] == 'h') /* ours: the partition may hold another firmware's bytes */
_Static_assert(sizeof(hist_t) == 16, "a flash slot");
static hist_t *hist;
static int hist_n, hist_at;

/* In flash: a ring of 16-byte slots at the start of the "storage" partition, a 4 KB sector erased as the ring
   enters it (once every ~4 h: no wear to speak of). After a restart the newest 24 h come back in order. */
#define RING_SECTORS 6
#define RING_SLOTS (RING_SECTORS * 4096 / 16)
static journal_t history = {.base = 128 * 1024, .sectors = 12};

static void hist_push(const void *row, void *arg)
{
    (void)arg;
    memcpy(&hist[hist_at], row, sizeof *hist);
    hist_at = (hist_at + 1) % HIST_N;
    if (hist_n < HIST_N) hist_n++;
}

static void hist_load(void)
{
    history.part = esp_partition_find_first(ESP_PARTITION_TYPE_DATA, ESP_PARTITION_SUBTYPE_ANY, "storage");
    hist = heap_caps_calloc(HIST_N, sizeof *hist, MALLOC_CAP_SPIRAM);
    if (!hist || !history.part) return;
    hist_t *all = heap_caps_malloc(RING_SLOTS * sizeof *all, MALLOC_CAP_SPIRAM);
    if (all && esp_partition_read(history.part, 0, all, RING_SLOTS * sizeof *all) == ESP_OK) {
        int newest = -1;
        for (int i = 0; i < RING_SLOTS; i++)
            if (HIST_TAG(all[i]) && all[i].t > 1735689600 && (newest < 0 || all[i].t > all[newest].t)) newest = i;
        if (newest >= 0) {
            for (int k = 1; k <= RING_SLOTS; k++) {
                const hist_t *row = &all[(newest + k) % RING_SLOTS];
                if (HIST_TAG(*row) && row->t > 1735689600) hist_push(row, NULL);
            }
        }
    }
    free(all);
    esp_err_t err = journal_load(&history, hist_push, NULL);
    if (err != ESP_OK) ESP_LOGW("debug", "history load: %s", esp_err_to_name(err));
}

static int demo_s, demo_list[PIP_MOOD_COUNT], demo_n, demo_k;
static int64_t demo_next;

static profile_t *profile_buf;
static QueueHandle_t ble_lines; /* commands from the BLE link, run here rather than in the BLE host task */

/* Session zero is USB. Only periodic status is broadcast. */
static unsigned destination;
static bool put(const char *s)
{
    if (destination) return ble_debug_send(destination, s, strlen(s));
    if (!usb_serial_jtag_is_connected()) return false;
    flockfile(stdout);
    clearerr(stdout);
    bool ok = fputs(s, stdout) >= 0 && fflush(stdout) == 0;
    funlockfile(stdout);
    return ok;
}

bool debug_line(const debug_line_t *line)
{
    return ble_lines && xQueueSend(ble_lines, line, 0) == pdTRUE;
}

bool debug_line_byte(debug_line_t *line, uint8_t c)
{
    if (c == '\n') {
        if (line->len && line->text[line->len - 1] == '\r') line->len--;
        line->text[line->len] = 0;
        line->len = 0;
        return true;
    }
    if (!c || line->len == sizeof line->text - 1) line->overflow = true;
    if (!line->overflow) line->text[line->len++] = (char)c;
    return false;
}

static atomic_uint paused_session;
bool debug_streaming(void)
{
    return ble_debug_on() && atomic_load(&paused_session) != ble_debug_session();
}

static void status(void)
{
    ui_lock();
    pip_info_t in;
    pip_get_info(&in);
    static pet_t snapshot;
    snapshot = *(pet_t *)pip_pet();
    pet_t *p = &snapshot;
    pet_why_t w;
    pet_mood_why(p, tz_min, &w);
    bool ch;
    int bat = shell_battery_level(&ch);
    unsigned feat = 0;
    for (int f = 0; f < PIP_F_COUNT; f++) feat |= pip_feature_on(f) << f;
    const char *fw_mood, *fw_react;
    float fw = pip_frame_worst(5, &fw_mood, &fw_react); /* the slowest of Pip's frames lately */
    const char *screen = shell_where();
    int level = pip_display_level(), maximum = pip_maxsave_on();
    ui_unlock();
    static char b[820]; /* static: the task's stack had ~0.5 KB to spare with it there */
    snprintf(b, sizeof b,
             "@S {\"m\":\"%s\",\"mi\":%d,\"r\":\"%s\",\"auto\":%d,\"sl\":%d,\"n\":[%.3f,%.3f,%.3f,%.3f,%.3f],\"day\":%.3f,"
             "\"an\":%.2f,\"v\":%.3f,\"h\":%d,\"why\":[%d,%d,%.3f],\"st\":%d,\"bat\":%d,\"ch\":%d,\"db\":%.0f,\"fms\":%.1f,"
             "\"feat\":%u,\"scr\":\"%s\",\"t\":%lld,\"demo\":%d,\"af\":[%d,%d,%lld],\"rare\":[%d,%lld],\"un\":%.2f,\"wk\":%.1f,"
             "\"wake\":%lld,\"pool\":%d,\"hold\":[%d,%lld],\"fw\":[%.0f,\"%s\",\"%s\"],\"level\":%d,\"max\":%d}\n",
             in.mood, pip_find_mood(in.mood), in.reaction, in.auto_mood, in.asleep, p->food, p->energy, p->fun, p->love, p->walk,
             p->day_mood, p->annoy, pet_valence(p), in.hour, w.kind, w.which, w.value, in.steps, bat, ch, mic_on() ? mic_db() : -1,
             in.frame_ms, feat, screen, (long long)time(NULL), demo_s,
             p->after_mood, p->after_why, (long long)(p->after_until - p->last), p->rare_mood, (long long)(p->rare_at - p->last),
             p->unseen, p->stride, (long long)(p->woke_at ? p->last - p->woke_at : -1), p->pool, p->hold,
             (long long)(p->hold >= 0 ? p->last - p->hold_since : 0), fw, fw_mood, fw_react, level, maximum);
    destination = 0;
    put(b);
    if (debug_streaming()) ble_debug_send(ble_debug_session(), b, strlen(b));
}

static void hist_add(void)
{
    if (!hist) return;
    ui_lock();
    pip_info_t in;
    pip_get_info(&in);
    pet_t *p = pip_pet();
    pet_why_t w;
    pet_mood_why(p, tz_min, &w);
    hist_t row = (hist_t){(int32_t)time(NULL), (uint8_t)pip_find_mood(in.mood), {0}, (uint8_t)(w.kind * 16 + w.which),
                  (int8_t)(p->day_mood * 100), (int8_t)(pet_valence(p) * 100), p->asleep, {'P', 'h'}};
    const float n[5] = {p->food, p->energy, p->fun, p->love, p->walk};
    for (int i = 0; i < 5; i++) row.need[i] = (uint8_t)(n[i] * 255);
    ui_unlock();
    hist_push(&row, NULL);
    if (history.ready) {
        esp_err_t err = journal_append(&history, &row);
        if (err != ESP_OK) ESP_LOGW("debug", "history write: %s", esp_err_to_name(err));
    }
}

/* One immutable snapshot, drained in short batches between commands. */
static struct {
    void *rows;
    unsigned session, id, hash;
    int count, index;
    char kind;
} dump;

static void dump_stop(void)
{
    free(dump.rows);
    dump.rows = NULL;
}

static void dump_start(char kind, unsigned id)
{
    if (dump.rows) { put("@E journal-busy\n"); return; }
    dump.kind = kind;
    dump.session = destination;
    dump.id = id;
    dump.hash = 2166136261u;
    dump.index = 0;
    if (kind == 'B') dump.count = batlog_snapshot(&dump.rows);
    else {
        dump.count = hist_n;
        dump.rows = heap_caps_malloc((hist_n + 1) * sizeof(hist_t), MALLOC_CAP_SPIRAM);
        if (dump.rows) for (int k = 0; k < hist_n; k++)
            ((hist_t *)dump.rows)[k] = hist[(hist_at - hist_n + k + HIST_N) % HIST_N];
    }
    if (!dump.rows) { put("@E journal-memory\n"); return; }
    if (id) {
        char header[64];
        snprintf(header, sizeof header, "@J %c %u %d\n", kind, id, dump.count);
        if (!put(header)) dump_stop();
    }
}

static void dump_step(void)
{
    if (!dump.rows) return;
    destination = dump.session;
    char b[96];
    for (int i = 0; i < 4 && dump.index < dump.count; i++, dump.index++) {
        if (dump.kind == 'B') batlog_format(dump.rows, dump.index, b, sizeof b);
        else {
            const hist_t *h = (const hist_t *)dump.rows + dump.index;
            snprintf(b, sizeof b, "@H %ld %d %d %d %d %d %d %d %d %d %d\n", (long)h->t, h->mood, h->need[0],
                     h->need[1], h->need[2], h->need[3], h->need[4], h->day, h->v, h->asleep, h->why);
        }
        if (!put(b)) { dump_stop(); put("\n@E journal-send\n"); return; }
        if (dump.id) for (const char *p = b; *p; ++p) dump.hash = (dump.hash ^ (unsigned char)*p) * 16777619u;
    }
    if (dump.index == dump.count) {
        if (dump.id) snprintf(b, sizeof b, "@J %c %u end %u\n", dump.kind, dump.id, dump.hash);
        else snprintf(b, sizeof b, "@%c end\n", dump.kind);
        put(b);
        dump_stop();
    }
    vTaskDelay(1);
}

static void names(void)
{
    static char b[1200];
    int n = snprintf(b, sizeof b, "@N ");
    for (int i = 0; i < PIP_MOOD_COUNT && n < (int)sizeof b - 32; i++) n += snprintf(b + n, sizeof b - n, "%s%s", i ? "," : "", pip_mood_name(i));
    snprintf(b + n, sizeof b - n, "\n");
    put(b);
}

static void tune(void)
{
    char b[400];
    for (int i = 0; i < pet_knob_count; i++) {
        const pet_knob_t *k = &pet_knobs[i];
        snprintf(b, sizeof b, "@K %s %.4g %.4g %.4g\n", k->name, *k->v, k->min, k->max);
        put(b);
    }
    int n = snprintf(b, sizeof b, "@T {\"urges\":[");
    for (int i = 0; i < PET_URGES; i++) {
        const pet_urge_t *u = &pet_tune.urges[i];
        n += snprintf(b + n, sizeof b - n, "%s[%d,%.3f,%d,%d]", i ? "," : "", u->need, u->line, u->mood, u->alt);
    }
    snprintf(b + n, sizeof b - n, "]}\n");
    put(b);
}

static float clamp01(float v) { return v < 0 ? 0 : v > 1 ? 1 : v; }

typedef struct { char *buf; size_t len, cap; bool failed; } json_buf_t;

static void append(json_buf_t *b, const char *fmt, ...)
{
    if (b->failed) return;
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(b->buf + b->len, b->cap - b->len, fmt, ap);
    va_end(ap);
    if (n < 0 || (size_t)n >= b->cap - b->len) b->failed = true;
    else b->len += (size_t)n;
}

static void json_str(json_buf_t *b, const char *s, size_t max)
{
    append(b, "\"");
    for (size_t i = 0; i < max && s[i] && !b->failed; i++) {
        unsigned char c = (unsigned char)s[i];
        if (c < 0x20) append(b, "\\u%04x", c);
        else if (c == '"' || c == '\\') append(b, "\\%c", c);
        else append(b, "%c", c);
    }
    append(b, "\"");
}

#define JSON_FIELD(b, field) json_str(b, field, sizeof(field))

static void config(void)
{
    const size_t cap = 512 + 6 * sizeof(profile_t);
    char *buf = heap_caps_malloc(cap, MALLOC_CAP_SPIRAM);
    if (!buf || !profile_buf) { free(buf); put("@E config-memory\n"); return; }
    json_buf_t b = {buf, 0, cap, false};
    ui_lock();
    profile_t *snapshot = profile_buf;
    *snapshot = profile;
    append(&b, "@C {\"journal\":1,\"stream\":1,\"otaErase\":%d,\"maxsave\":%d,\"ver\":\"%s\",\"power\":%d,\"bright\":%d,\"eco\":%d,\"tapwake\":%d,\"locksound\":%d,\"theme\":%d,\"privacy\":%d,\"sleep\":%d,\"feat\":[",
           android_link_erase_status(), pip_maxsave_on(), esp_app_get_description()->version, pip_power_after(), settings_brightness(), pip_eco_setting(),
           pip_tap_wake(), pip_lock_sound(), theme_index(), phone_privacy(), pip_manual_sleeping());
    for (int f = 0; f < PIP_F_COUNT; f++) append(&b, "%s%d", f ? "," : "", pip_feature_on(f));
    ui_unlock();
    append(&b, "],\"otaFast\":1,\"otaBase\":\"%s\",\"otaSid\":%u,\"otaPct\":%d,\"first\":",
           fast_ota_base(), fast_ota_id(), fast_ota_progress());
    JSON_FIELD(&b, snapshot->first);
    append(&b, ",\"last\":"); JSON_FIELD(&b, snapshot->last);
    append(&b, ",\"org\":"); JSON_FIELD(&b, snapshot->org);
    append(&b, ",\"links\":[");
    for (int i = 0; i < PROFILE_LINKS; i++) {
        const profile_link_t *l = &snapshot->link[i];
        append(&b, "%s[", i ? "," : ""); JSON_FIELD(&b, l->service);
        append(&b, ","); JSON_FIELD(&b, l->handle);
        append(&b, ","); JSON_FIELD(&b, l->url);
        append(&b, "]");
    }
    append(&b, "]}\n");
    put(b.failed ? "@E config-size\n" : buf);
    free(buf);
}

static bool field(char *dst, size_t cap, char **s, bool last)
{
    char *end = strchr(*s, '|');
    if (last == (end != NULL)) return false;
    size_t n = end ? (size_t)(end - *s) : strlen(*s);
    if (n >= cap) return false;
    memcpy(dst, *s, n);
    dst[n] = 0;
    *s += n + !last;
    return true;
}

static void profile_command(char *line)
{
    profile_t *next = profile_buf;
    if (!next) { put("@E config-memory\n"); return; }
    ui_lock();
    *next = profile;
    ui_unlock();
    char *s = line + 5;
    bool ok;
    if (line[0] == 'n') {
        ok = field(next->first, sizeof next->first, &s, false) &&
             field(next->last, sizeof next->last, &s, false) &&
             field(next->org, sizeof next->org, &s, true);
    } else {
        if (s[0] < '0' || s[0] >= '0' + PROFILE_LINKS || s[1] != ' ') {
            put("@E profile-index\n");
            return;
        }
        profile_link_t *l = &next->link[s[0] - '0'];
        s += 2;
        ok = field(l->service, sizeof l->service, &s, false) &&
             field(l->handle, sizeof l->handle, &s, false) &&
             field(l->url, sizeof l->url, &s, true);
    }
    if (!ok) { put("@E profile-fields\n"); return; }
    if (!settings_profile_save(next)) { put("@E profile-storage\n"); return; }
    ui_lock();
    profile = *next;
    profile_changed();
    apps_profile_changed();
    ui_unlock();
    config();
}

static void command(debug_line_t *input)
{
    destination = input->session;
    if (destination && (!ble_debug_on() || destination != ble_debug_session())) return;
    if (input->overflow) { put("@E command-size\n"); return; }
    char *line = input->text;
    if (!strncmp(line, "name ", 5) || !strncmp(line, "link ", 5)) {
        profile_command(line);
        return;
    }
    char *arg[20];
    int n = 0;
    for (char *t = strtok(line, " \t\r"); t && n < 20; t = strtok(NULL, " \t\r")) arg[n++] = t;
    if (!n) return;
    const char *c = arg[0];
    float a1 = n > 1 ? strtof(arg[1], NULL) : 0, a2 = n > 2 ? strtof(arg[2], NULL) : 0;
    pet_t *p = pip_pet();
    if (!strcmp(c, "hist") || !strcmp(c, "bat")) {
        if (c[0] == 'b' && n > 1 && !strcmp(arg[1], "clear")) {
            if (dump.rows) put("@E journal-busy\n");
            else if (!batlog_clear()) put("@E battery-clear\n");
            else put("@B end\n");
        } else dump_start(c[0] == 'b' ? 'B' : 'H', n > 1 ? strtoul(arg[1], NULL, 10) : 0);
        return;
    }
    if (!strcmp(c, "checkpoint")) { put(pet_checkpoint() ? "@P saved\n" : "@E pet-storage\n"); return; }
    if (!strcmp(c, "names")) { names(); return; }
    if (!strcmp(c, "tune")) { tune(); return; }
    if (!strcmp(c, "config")) { config(); return; }
    if (!strcmp(c, "locksound")) {
        if (n != 2 || (strcmp(arg[1], "0") && strcmp(arg[1], "1"))) { put("@E locksound\n"); return; }
        ui_lock();
        pip_set_lock_sound(arg[1][0] == '1');
        ui_unlock();
        if (!settings_save()) put("@E settings-storage\n");
        return;
    }
    if (!strcmp(c, "stream") && destination && n == 2) {
        if (!strcmp(arg[1], "0")) atomic_store(&paused_session, destination);
        else if (!strcmp(arg[1], "1")) { atomic_store(&paused_session, 0); status(); }
        return;
    }
    if (!strcmp(c, "pm")) { esp_pm_dump_locks(stdout); return; } /* who keeps the chip awake */

    bool tuning_changed = false;
    ui_lock();
    if (!strcmp(c, "mood") && n > 1) pip_set_mood((int)a1);
    else if (!strcmp(c, "auto")) pip_auto(true), demo_s = 0;
    else if (!strcmp(c, "react") && n > 1) pip_react((int)a1, n > 2 ? a2 : 3, pip_mood_name((int)a1));
    else if (!strcmp(c, "need") && n > 2) {
        float *v[5] = {&p->food, &p->energy, &p->fun, &p->love, &p->walk};
        if (a1 >= 0 && a1 < 5) *v[(int)a1] = clamp01(a2);
    } else if (!strcmp(c, "day") && n > 1) p->day_mood = a1 < -1 ? -1 : a1 > 1 ? 1 : a1;
    else if (!strcmp(c, "annoy") && n > 1) p->annoy = a1 < 0 ? 0 : a1;
    else if (!strcmp(c, "urge") && n > 2 && a1 >= 0 && a1 < PET_URGES && a2 >= .01f && a2 <= 1) {
        pet_tune.urges[(int)a1].line = a2;
        tuning_changed = true;
    } else if (!strcmp(c, "pool") && n > 3) {
        float meh = strtof(arg[3], NULL);
        if (a1 >= -1 && a1 <= 1 && a2 >= -1 && a2 <= a1 && meh >= -1 && meh <= a2) {
            pet_tune.great = a1, pet_tune.good = a2, pet_tune.meh = meh;
            tuning_changed = true;
        }
    } else if (!strcmp(c, "set") && n > 2) {
        for (int i = 0; i < pet_knob_count; i++) {
            const pet_knob_t *k = &pet_knobs[i];
            if (!strcmp(k->name, arg[1]) && a2 >= k->min && a2 <= k->max) {
                *k->v = a2;
                tuning_changed = true;
                break;
            }
        }
    }
    else if (!strcmp(c, "rare")) pet_rare_now(p, n > 1 ? pip_find_mood(arg[1]) : -1);
    else if (!strcmp(c, "game") && n > 1 && a1 >= 0 && a1 <= 2) pip_game((int)a1);
    else if (!strcmp(c, "feat") && n > 2) pip_feature((int)a1, a2 != 0);
    else if (!strcmp(c, "power") && n > 1) pip_power((int)a1);      /* seconds to sleep, 0 never */
    else if (!strcmp(c, "eco") && n > 1) pip_eco(a1 != 0);              /* energy saving */
    else if (!strcmp(c, "maxsave") && n == 2 && (!strcmp(arg[1], "0") || !strcmp(arg[1], "1")))
        pip_maxsave(a1 == 1);
    else if (!strcmp(c, "tapwake") && n > 1 && (a1 == 0 || a1 == 1)) pip_set_tap_wake(a1 == 1);
    else if (!strcmp(c, "bright") && n > 1) settings_bright((int)a1); /* % */
    else if (!strcmp(c, "privacy") && n > 1) phone_set_privacy((int)a1);
    else if (!strcmp(c, "theme") && n > 1) shell_set_theme((int)a1);
    else if (!strcmp(c, "demo")) {
        demo_s = (int)a1, demo_n = 0, demo_k = 0, demo_next = 0;
        for (int i = 2; i < n && demo_n < PIP_MOOD_COUNT; i++) demo_list[demo_n++] = atoi(arg[i]);
        if (!demo_n) for (int i = 0; i < PIP_MOOD_COUNT; i++) demo_list[demo_n++] = i;
        if (!demo_s) pip_auto(true);
        else shell_home();
    } else if (!strcmp(c, "open") && n > 1) shell_open(arg[1]);
    else if (!strcmp(c, "home")) shell_home();
    else if (!strcmp(c, "btn") && n > 1) shell_button((int)a1), shell_button_up((int)a1); /* a press, let go at once */
    else if (!strcmp(c, "meet")) pip_meet();
    else if (!strcmp(c, "update")) shell_updating(); /* the panel flashes next */
    else if (!strcmp(c, "dev")) pip_dev(n > 1 ? a1 != 0 : !pip_dev_on()); /* the developer overlay */
    else if (!strcmp(c, "feed")) pip_action(PIP_ACT_FEED);
    else if (!strcmp(c, "play")) pip_action(PIP_ACT_PLAY);
    else if (!strcmp(c, "sleep")) pet_event(p, PET_SLEEP);
    else if (!strcmp(c, "wake")) pet_event(p, PET_WAKE);
    ui_unlock();
    if (((!strcmp(c, "feat") && n > 2) ||
        (n > 1 && (!strcmp(c, "power") || !strcmp(c, "eco") || !strcmp(c, "maxsave") || !strcmp(c, "tapwake") || !strcmp(c, "bright") ||
                  !strcmp(c, "theme") || !strcmp(c, "privacy")))) && !settings_save())
        put("@E settings-storage\n");
    if (!strcmp(c, "update") && !pet_checkpoint()) put("@E pet-storage\n");
    if (tuning_changed && !settings_tuning_save()) put("@E tuning-storage\n");
    if (!strcmp(c, "urge") || !strcmp(c, "pool") || !strcmp(c, "set")) tune();
}

static void debug_task(void *arg)
{
    (void)arg;
    ble_lines = xQueueCreateWithCaps(8, sizeof(debug_line_t), MALLOC_CAP_SPIRAM);
    configASSERT(ble_lines);
    profile_buf = heap_caps_malloc(sizeof *profile_buf, MALLOC_CAP_SPIRAM);
    hist_load();
    static debug_line_t usb, ble;
    int64_t next_status = 0, next_hist = 0;
    for (;;) {
        uint8_t buf[64];
        bool usb_connected = usb_serial_jtag_is_connected();
        if (!usb_connected) {
            usb = (debug_line_t){0};
            if (dump.rows && !dump.session) dump_stop();
        }
        int r = usb_serial_jtag_read_bytes(buf, sizeof buf,
                                         dump.rows ? 0 : pdMS_TO_TICKS(usb_connected || debug_streaming() ? 50 : 500));
        for (int i = 0; i < r; i++) {
            if (debug_line_byte(&usb, buf[i])) {
                command(&usb);
                usb.overflow = false;
            }
        }
        for (int i = 0; i < 8 && xQueueReceive(ble_lines, &ble, 0); ++i) command(&ble);
        dump_step();
        int64_t now = esp_timer_get_time();
        if ((usb_connected || debug_streaming()) && now >= next_status) next_status = now + 1000000, status();
        if (now >= next_hist && time(NULL) > 1735689600) { next_hist = now + 60000000; hist_add(); }
        if (demo_s && now >= demo_next) { /* the show: one mood after another */
            demo_next = now + (int64_t)demo_s * 1000000;
            ui_lock(), pip_set_mood(demo_list[demo_k++ % demo_n]), ui_unlock();
        }
    }
}

void debug_usb_init(void)
{
    usb_serial_jtag_driver_config_t cfg = {.rx_buffer_size = 512, .tx_buffer_size = 1024};
    ESP_ERROR_CHECK(usb_serial_jtag_driver_install(&cfg));
    usb_serial_jtag_vfs_use_driver();
}

void debug_start(void)
{
    if (xTaskCreate(debug_task, "debug", 4608, NULL, 3, NULL) != pdPASS)
        ESP_LOGE("debug", "No RAM for debug task");
}
