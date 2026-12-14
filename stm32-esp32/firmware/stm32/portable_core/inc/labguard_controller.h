#ifndef LABGUARD_CONTROLLER_H
#define LABGUARD_CONTROLLER_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define LABGUARD_ID_MAX 32
#define LABGUARD_ID_CACHE 8
#define LABGUARD_LINE_MAX 192

typedef struct {
    char id[LABGUARD_ID_MAX + 1];
    uint8_t window_pct;
    uint8_t fan_pct;
    uint8_t light_pct;
    bool valid;
} labguard_seen_cmd_t;

typedef struct {
    void *context;
    void (*uart_write)(void *context, const char *data, size_t length);
    void (*set_window_pct)(void *context, uint8_t percent);
    void (*set_fan_pct)(void *context, uint8_t percent);
    void (*set_light_pct)(void *context, uint8_t percent);
    bool (*emergency_stop_active)(void *context);
    float (*read_temp_c)(void *context);
    float (*read_humidity_pct)(void *context);
    int32_t (*read_light_lux)(void *context);
    uint8_t (*read_smoke_pct)(void *context);
} labguard_platform_t;

typedef struct {
    labguard_platform_t platform;
    char rx_line[LABGUARD_LINE_MAX];
    size_t rx_length;
    uint32_t now_ms;
    uint32_t last_telemetry_ms;
    uint32_t seq;
    uint8_t window_pct;
    uint8_t fan_pct;
    uint8_t light_pct;
    labguard_seen_cmd_t seen_cmds[LABGUARD_ID_CACHE];
    uint8_t seen_position;
    bool safety_stop_latched;
} labguard_controller_t;

void labguard_controller_init(labguard_controller_t *controller,
                              const labguard_platform_t *platform,
                              uint32_t now_ms);

void labguard_controller_receive_byte(labguard_controller_t *controller,
                                      uint8_t byte);

void labguard_controller_poll(labguard_controller_t *controller,
                              uint32_t now_ms);

void labguard_controller_request_telemetry(labguard_controller_t *controller,
                                           uint32_t now_ms);

bool labguard_controller_clear_safety_stop(labguard_controller_t *controller,
                                           uint32_t now_ms);

#ifdef __cplusplus
}
#endif

#endif
