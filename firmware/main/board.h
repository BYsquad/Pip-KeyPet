/* What the board glue in main.c shares with ble.c. */
#pragma once
#include <stdbool.h>
#include "profile.h"

void ui_lock(void);   /* LVGL is not thread-safe: every touch of the UI from another task goes inside */
void ui_unlock(void);
void ble_phone_poll(void);
extern int tz_min;    /* local time zone, minutes east of UTC; the iPhone sets it */

unsigned ble_stack_min(void);
void ble_start(void); /* the iPhone link: ANCS notifications and calls, AMS music, CTS time */
bool debug_streaming(void);
void ble_quiet(bool quiet); /* every link down and no advertising (saving energy while asleep); false: back on air */
bool pet_checkpoint(void);
int batlog_snapshot(void **rows);
void batlog_format(const void *rows, int index, char *line, size_t cap); /* the battery log as "@B seq uptime_s mV % flags lit%" rows, then "@B end" */
bool batlog_clear(void);

void debug_usb_init(void);
void debug_start(void);
bool settings_profile_save(const profile_t *snapshot);
bool settings_save(void);
bool settings_tuning_save(void);
void settings_bright(int pct);  /* the panel's full brightness, 10..100 */
int settings_brightness(void);
#define DEBUG_LINE_CAP 280
typedef struct { char text[DEBUG_LINE_CAP]; unsigned len, session; bool overflow; } debug_line_t;
bool debug_line_byte(debug_line_t *line, uint8_t byte);
bool debug_line(const debug_line_t *line);
bool ble_debug_on(void);
unsigned ble_debug_session(void);
bool ble_debug_send(unsigned session, const char *s, int n); /* to the BLE debug page */
 /* the USB debug link: status out, commands in (tools/pipdebug.py) */
