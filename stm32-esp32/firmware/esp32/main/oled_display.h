#pragma once

#include <stdbool.h>
#include <stdint.h>

void oled_display_init(void);
void oled_display_set_wifi(bool connected);
void oled_display_set_ip(const char *ip);
void oled_display_set_mqtt(bool connected);
void oled_display_set_mqtt_error(const char *error);
void oled_display_set_stm32(bool online);
void oled_display_set_telemetry(int seq, int temp_tenths, int humidity_tenths,
                                int light_lux, int smoke_pct,
                                int window_pct, int fan_pct, int light_pct,
                                bool estop_active);
