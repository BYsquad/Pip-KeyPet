#pragma once
#include <stdbool.h>
#include <stdint.h>
#include "host/ble_gatt.h"

void android_link_init(void);
void android_link_poll(bool apple_ready); /* with the UI lock held */
bool android_link_active(void);
bool android_link_keep_radio(void);
bool android_link_updating(void);
int android_link_erase_status(void); /* 1 busy, 0 clean, -1 erase failed */
void android_link_forget(void);
uint16_t android_link_peer(void);
void android_link_disconnected(uint16_t conn);
typedef enum { ANDROID_ABSENT, ANDROID_SENT, ANDROID_FAILED } android_delivery_t;
android_delivery_t android_link_command(int command, uint32_t uid);
extern uint16_t android_link_tx;
int android_link_write(uint16_t conn, uint16_t attr, struct ble_gatt_access_ctxt *ctx, void *arg);
