#pragma once
#include <stdbool.h>
#include <stdint.h>

enum { FAST_BEGIN = 36, FAST_DATA, FAST_BLOCK, FAST_APPLY };
void fast_ota_init(void);
const char *fast_ota_base(void);
bool fast_ota_active(void);
int fast_ota_progress(void);
unsigned fast_ota_id(void);
int fast_ota_erase(void);
bool fast_ota_receive(const uint8_t *p, unsigned n);
bool fast_ota_finish(void);
void fast_ota_abort(void);
