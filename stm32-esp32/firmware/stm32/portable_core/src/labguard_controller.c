/*
 * LabGuard v2.0 可移植控制核心（平台无关，可在 STM32 或主机侧单元测试复用）
 *
 * 相比初版的优化：
 * 1. 精确幂等缓存：同时记录命令 ID 及其对应的执行器目标快照，重复命令重发原结果；
 * 2. 安全复位防误解：PB1 急停输入仍处于激活状态时，拒绝清除锁存并上报事件；
 * 3. 命令应用/急停后立即追加一帧新遥测，缩短端云闭环验证延迟；
 * 4. 新增 labguard_controller_request_telemetry() 供烟雾报警与本地按键即时推送状态。
 */

#include "labguard_controller.h"

#include <ctype.h>
#include <stdarg.h>
#include <stdio.h>
#include <string.h>

static bool id_is_valid(const char *id)
{
    size_t length = (id == NULL) ? 0U : strlen(id);
    size_t i;

    if (length == 0U || length > LABGUARD_ID_MAX) {
        return false;
    }
    for (i = 0U; i < length; ++i) {
        unsigned char c = (unsigned char)id[i];
        if (!isalnum(c) && c != '_' && c != '-') {
            return false;
        }
    }
    return true;
}

static void send_text(labguard_controller_t *controller, const char *text)
{
    if (controller->platform.uart_write != NULL) {
        controller->platform.uart_write(
            controller->platform.context, text, strlen(text));
    }
}

static void send_format(labguard_controller_t *controller,
                        const char *format, ...)
{
    char buffer[LABGUARD_LINE_MAX];
    va_list args;
    int written;

    va_start(args, format);
    written = vsnprintf(buffer, sizeof(buffer), format, args);
    va_end(args);
    if (written < 0 || written >= (int)sizeof(buffer)) {
        send_text(controller, "EVT protocol_error message_too_long\r\n");
        return;
    }
    send_text(controller, buffer);
}

static int16_t temp_to_tenths(float value)
{
    float scaled = value * 10.0f;
    if (scaled > 32767.0f) {
        return 32767;
    }
    if (scaled < -32768.0f) {
        return -32768;
    }
    return (int16_t)(scaled >= 0.0f ? scaled + 0.5f : scaled - 0.5f);
}

static uint16_t humidity_to_tenths(float value)
{
    if (value <= 0.0f) {
        return 0U;
    }
    if (value >= 100.0f) {
        return 1000U;
    }
    return (uint16_t)(value * 10.0f + 0.5f);
}

static void apply_outputs(labguard_controller_t *controller,
                          uint8_t window_pct, uint8_t fan_pct,
                          uint8_t light_pct)
{
    controller->window_pct = window_pct;
    controller->fan_pct = fan_pct;
    controller->light_pct = light_pct;
    if (controller->platform.set_window_pct != NULL) {
        controller->platform.set_window_pct(
            controller->platform.context, window_pct);
    }
    if (controller->platform.set_fan_pct != NULL) {
        controller->platform.set_fan_pct(
            controller->platform.context, fan_pct);
    }
    if (controller->platform.set_light_pct != NULL) {
        controller->platform.set_light_pct(
            controller->platform.context, light_pct);
    }
}

static const labguard_seen_cmd_t *find_seen_command(
    const labguard_controller_t *controller, const char *id)
{
    size_t i;
    for (i = 0U; i < LABGUARD_ID_CACHE; ++i) {
        if (controller->seen_cmds[i].valid &&
            strcmp(controller->seen_cmds[i].id, id) == 0) {
            return &controller->seen_cmds[i];
        }
    }
    return NULL;
}

static void remember_command(labguard_controller_t *controller, const char *id,
                             uint8_t window_pct, uint8_t fan_pct,
                             uint8_t light_pct)
{
    labguard_seen_cmd_t *slot = &controller->seen_cmds[controller->seen_position];
    snprintf(slot->id, sizeof(slot->id), "%s", id);
    slot->window_pct = window_pct;
    slot->fan_pct = fan_pct;
    slot->light_pct = light_pct;
    slot->valid = true;
    controller->seen_position =
        (uint8_t)((controller->seen_position + 1U) % LABGUARD_ID_CACHE);
}

static void send_ack_applied_values(labguard_controller_t *controller,
                                    const char *id, uint8_t window_pct,
                                    uint8_t fan_pct, uint8_t light_pct)
{
    send_format(controller, "ACK %s APPLIED %u %u %u\r\n", id,
                (unsigned)window_pct,
                (unsigned)fan_pct,
                (unsigned)light_pct);
}

static void send_ack_rejected(labguard_controller_t *controller,
                              const char *id, const char *reason)
{
    send_format(controller, "ACK %s REJECT %s\r\n",
                (id == NULL || id[0] == '\0') ? "invalid" : id, reason);
}

static void send_telemetry(labguard_controller_t *controller, uint32_t now_ms)
{
    float temp_c = (controller->platform.read_temp_c == NULL)
                       ? 0.0f
                       : controller->platform.read_temp_c(
                             controller->platform.context);
    float humidity = (controller->platform.read_humidity_pct == NULL)
                         ? 0.0f
                         : controller->platform.read_humidity_pct(
                               controller->platform.context);
    int32_t lux = (controller->platform.read_light_lux == NULL)
                      ? 0
                      : controller->platform.read_light_lux(
                            controller->platform.context);
    uint8_t smoke = (controller->platform.read_smoke_pct == NULL)
                        ? 0U
                        : controller->platform.read_smoke_pct(
                              controller->platform.context);

    controller->seq++;
    controller->last_telemetry_ms = now_ms;
    send_format(controller,
                "TEL %lu %d %u %ld %u %u %u %u %s\r\n",
                (unsigned long)controller->seq,
                (int)temp_to_tenths(temp_c),
                (unsigned)humidity_to_tenths(humidity),
                (long)lux,
                (unsigned)smoke,
                (unsigned)controller->window_pct,
                (unsigned)controller->fan_pct,
                (unsigned)controller->light_pct,
                controller->safety_stop_latched ? "estop" : "ok");
}

static void handle_set(labguard_controller_t *controller, const char *line)
{
    char id[LABGUARD_ID_MAX + 1] = {0};
    int window_pct = 0;
    int fan_pct = 0;
    int light_pct = 0;
    int consumed = 0;
    const labguard_seen_cmd_t *seen;

    int parsed = sscanf(line, "CMD %32s %d %d %d %n",
                        id, &window_pct, &fan_pct, &light_pct, &consumed);
    if (parsed != 4 || line[consumed] != '\0' || !id_is_valid(id)) {
        send_ack_rejected(controller, id, "invalid_parameters");
        return;
    }
    if (window_pct < 0 || window_pct > 100 ||
        fan_pct < 0 || fan_pct > 100 ||
        light_pct < 0 || light_pct > 100) {
        send_ack_rejected(controller, id, "target_out_of_range");
        return;
    }
    if (controller->safety_stop_latched) {
        send_ack_rejected(controller, id, "safety_stop_active");
        return;
    }
    seen = find_seen_command(controller, id);
    if (seen != NULL) {
        send_ack_applied_values(controller, id,
                                seen->window_pct, seen->fan_pct, seen->light_pct);
        return;
    }

    apply_outputs(controller, (uint8_t)window_pct,
                  (uint8_t)fan_pct, (uint8_t)light_pct);
    remember_command(controller, id,
                     (uint8_t)window_pct, (uint8_t)fan_pct, (uint8_t)light_pct);
    send_ack_applied_values(controller, id,
                            controller->window_pct,
                            controller->fan_pct,
                            controller->light_pct);
    send_telemetry(controller, controller->now_ms);
}

static void handle_stop(labguard_controller_t *controller, const char *line)
{
    char id[LABGUARD_ID_MAX + 1] = {0};
    int consumed = 0;
    const labguard_seen_cmd_t *seen;

    int parsed = sscanf(line, "STOP %32s %n", id, &consumed);
    if (parsed != 1 || line[consumed] != '\0' || !id_is_valid(id)) {
        send_ack_rejected(controller, id, "invalid_parameters");
        return;
    }
    seen = find_seen_command(controller, id);
    if (seen != NULL) {
        send_ack_applied_values(controller, id,
                                seen->window_pct, seen->fan_pct, seen->light_pct);
        return;
    }
    apply_outputs(controller, 0U, 0U, 0U);
    remember_command(controller, id, 0U, 0U, 0U);
    send_ack_applied_values(controller, id, 0U, 0U, 0U);
    send_telemetry(controller, controller->now_ms);
}

static void handle_line(labguard_controller_t *controller, uint32_t now_ms)
{
    size_t length;

    while (controller->rx_line[0] == ' ' || controller->rx_line[0] == '\t') {
        memmove(controller->rx_line, controller->rx_line + 1,
                strlen(controller->rx_line));
    }
    length = strlen(controller->rx_line);
    while (length > 0U && controller->rx_line[length - 1U] == ' ') {
        controller->rx_line[--length] = '\0';
    }

    if (strncmp(controller->rx_line, "CMD ", 4) == 0) {
        handle_set(controller, controller->rx_line);
    } else if (strncmp(controller->rx_line, "STOP ", 5) == 0) {
        handle_stop(controller, controller->rx_line);
    } else if (strcmp(controller->rx_line, "GET") == 0) {
        send_telemetry(controller, now_ms);
    } else if (strcmp(controller->rx_line, "PING") == 0) {
        send_text(controller, "PONG\r\n");
    } else if (strcmp(controller->rx_line, "PONG") == 0) {
        /* 合法心跳应答，无需额外动作 */
    } else if (strncmp(controller->rx_line, "EVT ", 4) == 0 ||
               strncmp(controller->rx_line, "TEL ", 4) == 0 ||
               strncmp(controller->rx_line, "ACK ", 4) == 0) {
        /* 忽略环回帧，防止协议错误风暴 */
    } else if (controller->rx_line[0] != '\0') {
        send_text(controller, "EVT protocol_error unsupported_command\r\n");
    }
}

void labguard_controller_init(labguard_controller_t *controller,
                              const labguard_platform_t *platform,
                              uint32_t now_ms)
{
    memset(controller, 0, sizeof(*controller));
    controller->platform = *platform;
    controller->now_ms = now_ms;
    controller->last_telemetry_ms = now_ms;
}

void labguard_controller_receive_byte(labguard_controller_t *controller,
                                      uint8_t byte)
{
    if (byte == '\r') {
        return;
    }
    if (byte == '\n') {
        controller->rx_line[controller->rx_length] = '\0';
        handle_line(controller, controller->now_ms);
        controller->rx_length = 0U;
        controller->rx_line[0] = '\0';
        return;
    }
    if (controller->rx_length + 1U < sizeof(controller->rx_line)) {
        controller->rx_line[controller->rx_length++] = (char)byte;
    } else {
        controller->rx_length = 0U;
        controller->rx_line[0] = '\0';
        send_text(controller, "EVT protocol_error line_too_long\r\n");
    }
}

void labguard_controller_request_telemetry(labguard_controller_t *controller,
                                           uint32_t now_ms)
{
    controller->now_ms = now_ms;
    send_telemetry(controller, now_ms);
}

void labguard_controller_poll(labguard_controller_t *controller,
                              uint32_t now_ms)
{
    bool emergency;

    controller->now_ms = now_ms;
    emergency =
        (controller->platform.emergency_stop_active != NULL) &&
        controller->platform.emergency_stop_active(controller->platform.context);

    if (emergency && !controller->safety_stop_latched) {
        controller->safety_stop_latched = true;
        apply_outputs(controller, 0U, 0U, 0U);
        send_text(controller, "EVT safety_stop local_emergency_input\r\n");
        send_telemetry(controller, now_ms);
    }

    if ((uint32_t)(now_ms - controller->last_telemetry_ms) >= 1000U) {
        send_telemetry(controller, now_ms);
    }
}

bool labguard_controller_clear_safety_stop(labguard_controller_t *controller,
                                           uint32_t now_ms)
{
    bool emergency =
        (controller->platform.emergency_stop_active != NULL) &&
        controller->platform.emergency_stop_active(controller->platform.context);

    if (!controller->safety_stop_latched) {
        return true;
    }
    if (emergency) {
        send_text(controller,
                  "EVT safety_stop_clear_blocked emergency_input_still_active\r\n");
        return false;
    }
    controller->safety_stop_latched = false;
    send_text(controller, "EVT safety_stop_cleared operator_reset\r\n");
    send_telemetry(controller, now_ms);
    return true;
}
