/*
 * LabGuard v2.0 ESP32 Wi-Fi / MQTT <-> STM32 UART 网关主程序
 *
 * 相比初版的关键工程优化：
 * 1. 事件驱动智能遥测节流：常态按 CONFIG_LABGUARD_TELEMETRY_INTERVAL_MS(5s) 节流，
 *    但遇到 MQTT 初连、op=get、收到 STM32 ACK、安全状态切换、烟雾>=50% 或执行器变更时立即上报；
 * 2. 高优先级 STOP 急停抢占：op="stop" 不被挂起中的普通 set 指令阻塞；
 * 3. MQTT 分片重组：正确处理跨包 MQTT_EVENT_DATA（total_data_len / current_data_offset）；
 * 4. 串口离线快速失败 & UART 写入失败立即回执，消除无效 5 秒干等；
 * 5. Wi-Fi 指数退避重连（1s -> 2s -> 4s -> 8s -> 15s），避免热点抖动风暴；
 * 6. OLED 实时显示温湿度、光照、烟雾与三路执行器百分比。
 */

#include <ctype.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "cJSON.h"
#include "driver/gpio.h"
#include "driver/uart.h"
#include "esp_event.h"
#include "esp_log.h"
#include "esp_mac.h"
#include "esp_netif.h"
#include "esp_timer.h"
#include "esp_wifi.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "mqtt_client.h"
#include "nvs_flash.h"
#include "oled_display.h"
#include "sdkconfig.h"

#define CMD_TOPIC "labguard/esp32/command"
#define ACK_TOPIC "labguard/esp32/ack"
#define TELEMETRY_TOPIC "labguard/stm32/telemetry"
#define EVENT_TOPIC "labguard/stm32/event"
#define ESP32_STATUS_TOPIC "labguard/esp32/status"
#define STM32_STATUS_TOPIC "labguard/stm32/status"
#define REPLY_TOPIC "labguard/esp32/reply"

#define UART_LINE_MAX 768
#define MQTT_RX_BUF_MAX 2048
#define ID_MAX 33
#define SMOKE_URGENT_PCT 50
#define WIFI_BACKOFF_MIN_MS 1500
#define WIFI_BACKOFF_MAX_MS 3000
#define WIFI_SCAN_MAX_APS 24
#define WIFI_PROFILE_COUNT 5

typedef struct {
    const char *name;
    uint8_t protocol;
    wifi_bandwidth_t bandwidth;
    int8_t tx_power; /* 单位 0.25 dBm: 44=11dBm, 60=15dBm, 72=18dBm, 80=20dBm */
    bool disable_11b;
    bool pmf_capable;
    bool use_bssid;
} wifi_compat_profile_t;

/* 针对 phy=gn（禁用 802.11b 的 Windows/手机热点）优先禁用 11b 速率，再按带宽/功率/协议自动回退 */
static const wifi_compat_profile_t s_wifi_profiles[WIFI_PROFILE_COUNT] = {
    {"No11B-GN-HT20-20dBm", WIFI_PROTOCOL_11B | WIFI_PROTOCOL_11G | WIFI_PROTOCOL_11N, WIFI_BW_HT20, 80, true,  false, false},
    {"No11B-GN-HT40-20dBm", WIFI_PROTOCOL_11B | WIFI_PROTOCOL_11G | WIFI_PROTOCOL_11N, WIFI_BW_HT40, 80, true,  false, false},
    {"No11B-GN-HT20-15dBm", WIFI_PROTOCOL_11B | WIFI_PROTOCOL_11G | WIFI_PROTOCOL_11N, WIFI_BW_HT20, 60, true,  true,  true},
    {"No11B-G-HT20-18dBm",  WIFI_PROTOCOL_11B | WIFI_PROTOCOL_11G,                     WIFI_BW_HT20, 72, true,  false, true},
    {"BGN-Def-HT20-20dBm",  WIFI_PROTOCOL_11B | WIFI_PROTOCOL_11G | WIFI_PROTOCOL_11N, WIFI_BW_HT20, 80, false, false, false},
};

static const char *TAG = "labguard_gw";

static esp_mqtt_client_handle_t s_mqtt;
static SemaphoreHandle_t s_state_lock;
static SemaphoreHandle_t s_uart_tx_lock;
static esp_timer_handle_t s_wifi_reconnect_timer;
static TaskHandle_t s_wifi_mgr_task;

static volatile bool s_mqtt_connected;
static volatile bool s_stm32_online;
static volatile bool s_stm32_online_known;
static volatile int64_t s_last_uart_ms;
static volatile int64_t s_last_telemetry_pub_ms;
static volatile bool s_force_telemetry_pub = true;
static uint32_t s_wifi_backoff_ms = WIFI_BACKOFF_MIN_MS;
static int s_wifi_profile_idx;
static int s_wifi_active_profile = -1;
static int s_wifi_profile_attempts;
static int s_wifi_total_fails;
static bool s_target_ap_found;
static uint8_t s_target_bssid[6];
static uint8_t s_target_channel;
static volatile bool s_wifi_need_rescan = true;
static volatile bool s_wifi_restarting;
static wifi_ap_record_t s_scan_records[WIFI_SCAN_MAX_APS];

#define WIFI_ACT_CONNECT   (1U << 0)
#define WIFI_ACT_SCAN_DONE (1U << 1)
#define WIFI_ACT_STA_READY (1U << 2)

static char s_pending_id[ID_MAX];
static int64_t s_pending_since_ms;
static bool s_pending_active;

/* 上一次已上报的关键状态，用于事件驱动突破节流 */
static bool s_last_tel_valid;
static bool s_last_estop;
static int s_last_window_pct = -1;
static int s_last_fan_pct = -1;
static int s_last_light_pct = -1;

/* MQTT 分片重组缓存 */
static char s_mqtt_rx_buf[MQTT_RX_BUF_MAX];
static int s_mqtt_rx_expected_len;
static bool s_mqtt_rx_is_cmd;

static bool id_is_valid(const char *id)
{
    size_t length = id == NULL ? 0 : strlen(id);
    if (length == 0 || length >= ID_MAX) {
        return false;
    }
    for (size_t i = 0; i < length; ++i) {
        unsigned char c = (unsigned char)id[i];
        if (!isalnum(c) && c != '_' && c != '-') {
            return false;
        }
    }
    return true;
}

static int64_t now_ms(void)
{
    return esp_timer_get_time() / 1000;
}

static void publish_payload(const char *topic, const char *payload, int qos, bool retain)
{
    if (s_mqtt == NULL || !s_mqtt_connected || payload == NULL) {
        return;
    }
    int message_id = esp_mqtt_client_publish(
        s_mqtt, topic, payload, 0, qos, retain ? 1 : 0);
    if (message_id < 0) {
        ESP_LOGW(TAG, "MQTT publish failed: %s", topic);
    }
}

static void publish_json_and_free(const char *topic, cJSON *root, bool retain)
{
    if (root == NULL) {
        return;
    }
    char *payload = cJSON_PrintUnformatted(root);
    if (payload != NULL) {
        publish_payload(topic, payload, 1, retain);
        cJSON_free(payload);
    }
    cJSON_Delete(root);
}

static bool uart_send_line(const char *format, ...)
{
    char line[256];
    va_list args;
    va_start(args, format);
    int written = vsnprintf(line, sizeof(line) - 2, format, args);
    va_end(args);
    if (written < 0 || written >= (int)sizeof(line) - 2) {
        return false;
    }
    line[written++] = '\r';
    line[written++] = '\n';
    xSemaphoreTake(s_uart_tx_lock, portMAX_DELAY);
    int sent = uart_write_bytes(CONFIG_LABGUARD_UART_PORT, line, written);
    if (sent == written) {
        uart_wait_tx_done(CONFIG_LABGUARD_UART_PORT, pdMS_TO_TICKS(200));
    }
    xSemaphoreGive(s_uart_tx_lock);
    if (sent != written) {
        ESP_LOGW(TAG, "UART write returned %d of %d", sent, written);
        return false;
    }
    ESP_LOGI(TAG, "ESP32 -> STM32: %.*s", written - 2, line);
    return true;
}

static void record_stm32_seen(void)
{
    s_last_uart_ms = now_ms();
    if (!s_stm32_online) {
        s_stm32_online = true;
        oled_display_set_stm32(true);
        ESP_LOGI(TAG, "STM32 UART online");
        publish_payload(STM32_STATUS_TOPIC, "online", 1, true);
    }
    s_stm32_online_known = true;
}

static void publish_rejected(const char *id, const char *reason)
{
    cJSON *root = cJSON_CreateObject();
    if (root == NULL) {
        return;
    }
    cJSON_AddNumberToObject(root, "v", 1);
    cJSON_AddStringToObject(root, "id", id == NULL ? "" : id);
    cJSON_AddStringToObject(root, "status", "rejected");
    cJSON_AddStringToObject(root, "error", reason);
    cJSON_AddStringToObject(root, "source", "esp32");
    publish_json_and_free(ACK_TOPIC, root, false);
}

static bool reserve_pending_command(const char *id, bool preempt)
{
    bool accepted = false;
    xSemaphoreTake(s_state_lock, portMAX_DELAY);
    int64_t current = now_ms();
    bool expired = s_pending_active &&
                   (current - s_pending_since_ms > CONFIG_LABGUARD_COMMAND_TIMEOUT_MS);
    if (preempt || !s_pending_active || expired || strcmp(s_pending_id, id) == 0) {
        snprintf(s_pending_id, sizeof(s_pending_id), "%s", id);
        s_pending_since_ms = current;
        s_pending_active = true;
        accepted = true;
    }
    xSemaphoreGive(s_state_lock);
    return accepted;
}

static void clear_pending_command(const char *id)
{
    xSemaphoreTake(s_state_lock, portMAX_DELAY);
    if (s_pending_active && (id == NULL || strcmp(s_pending_id, id) == 0)) {
        s_pending_active = false;
        s_pending_id[0] = '\0';
    }
    xSemaphoreGive(s_state_lock);
}

static bool handle_uart_telemetry(char *line)
{
    int seq = 0;
    int temp_tenths = 0;
    int humidity_tenths = 0;
    int lux = 0;
    int smoke = 0;
    int window_pct = 0;
    int fan_pct = 0;
    int light_pct = 0;
    char safety[24] = "ok";

    int parsed = sscanf(line, "TEL %d %d %d %d %d %d %d %d %23s",
                        &seq, &temp_tenths, &humidity_tenths, &lux, &smoke,
                        &window_pct, &fan_pct, &light_pct, safety);
    if (parsed < 8) {
        ESP_LOGW(TAG, "invalid STM32 telemetry: %s", line);
        return false;
    }

    bool estop_now = (strcmp(safety, "estop") == 0);
    oled_display_set_telemetry(seq, temp_tenths, humidity_tenths,
                               lux, smoke, window_pct, fan_pct, light_pct,
                               estop_now);

    if (!s_mqtt_connected) {
        return true;
    }

    int64_t current = now_ms();
    bool state_changed = !s_last_tel_valid ||
                         (estop_now != s_last_estop) ||
                         (window_pct != s_last_window_pct) ||
                         (fan_pct != s_last_fan_pct) ||
                         (light_pct != s_last_light_pct);
    bool urgent_smoke = (smoke >= SMOKE_URGENT_PCT);
    bool interval_due =
        (current - s_last_telemetry_pub_ms) >= CONFIG_LABGUARD_TELEMETRY_INTERVAL_MS;

    if (!s_force_telemetry_pub && !state_changed && !urgent_smoke && !interval_due) {
        return true;
    }

    s_force_telemetry_pub = false;
    s_last_telemetry_pub_ms = current;
    s_last_tel_valid = true;
    s_last_estop = estop_now;
    s_last_window_pct = window_pct;
    s_last_fan_pct = fan_pct;
    s_last_light_pct = light_pct;

    cJSON *root = cJSON_CreateObject();
    if (root == NULL) {
        return true;
    }
    cJSON_AddNumberToObject(root, "v", 1);
    cJSON_AddNumberToObject(root, "seq", seq);
    cJSON *sensors = cJSON_AddObjectToObject(root, "sensors");
    cJSON_AddNumberToObject(sensors, "temp_c", temp_tenths / 10.0);
    cJSON_AddNumberToObject(sensors, "humidity_pct", humidity_tenths / 10.0);
    cJSON_AddNumberToObject(sensors, "light_lux", lux);
    cJSON_AddNumberToObject(sensors, "smoke_pct", smoke);
    cJSON *actuators = cJSON_AddObjectToObject(root, "actuators");
    cJSON_AddNumberToObject(actuators, "window_pct", window_pct);
    cJSON_AddNumberToObject(actuators, "fan_pct", fan_pct);
    cJSON_AddNumberToObject(actuators, "light_pct", light_pct);
    cJSON_AddStringToObject(root, "safety", safety);
    cJSON_AddStringToObject(root, "source", "stm32");
    publish_json_and_free(TELEMETRY_TOPIC, root, false);
    return true;
}

static bool handle_uart_ack(char *line)
{
    char id[ID_MAX];
    char status[16];
    int consumed = 0;
    if (sscanf(line, "ACK %32s %15s %n", id, status, &consumed) < 2 ||
        !id_is_valid(id)) {
        ESP_LOGW(TAG, "invalid STM32 ACK: %s", line);
        return false;
    }

    cJSON *root = cJSON_CreateObject();
    if (root == NULL) {
        return true;
    }
    cJSON_AddNumberToObject(root, "v", 1);
    cJSON_AddStringToObject(root, "id", id);
    cJSON_AddStringToObject(root, "source", "stm32");

    if (strcmp(status, "APPLIED") == 0) {
        int window_pct = 0;
        int fan_pct = 0;
        int light_pct = 0;
        if (sscanf(line + consumed, "%d %d %d",
                   &window_pct, &fan_pct, &light_pct) == 3) {
            cJSON_AddStringToObject(root, "status", "applied");
            cJSON *actuators = cJSON_AddObjectToObject(root, "actuators");
            cJSON_AddNumberToObject(actuators, "window_pct", window_pct);
            cJSON_AddNumberToObject(actuators, "fan_pct", fan_pct);
            cJSON_AddNumberToObject(actuators, "light_pct", light_pct);
        } else {
            cJSON_AddStringToObject(root, "status", "rejected");
            cJSON_AddStringToObject(root, "error", "invalid_ack_payload");
        }
    } else if (strcmp(status, "REJECT") == 0) {
        char reason[48] = "rejected";
        sscanf(line + consumed, "%47s", reason);
        cJSON_AddStringToObject(root, "status", "rejected");
        cJSON_AddStringToObject(root, "error", reason);
    } else {
        cJSON_AddStringToObject(root, "status", "rejected");
        cJSON_AddStringToObject(root, "error", "unknown_ack_status");
    }

    clear_pending_command(id);
    /* 命令回执后强制放行下一帧遥测，缩短闭环复测延迟 */
    s_force_telemetry_pub = true;
    publish_json_and_free(ACK_TOPIC, root, false);
    return true;
}

static bool handle_uart_event(char *line)
{
    char code[48] = {0};
    char message[96] = {0};
    if (sscanf(line, "EVT %47s %95s", code, message) < 1) {
        return false;
    }
    cJSON *root = cJSON_CreateObject();
    if (root == NULL) {
        return true;
    }
    cJSON_AddNumberToObject(root, "v", 1);
    cJSON_AddStringToObject(root, "code", code);
    cJSON_AddStringToObject(root, "message", message);
    cJSON_AddNumberToObject(root, "ts_ms", (double)now_ms());
    cJSON_AddStringToObject(root, "source", "stm32");
    s_force_telemetry_pub = true;
    publish_json_and_free(EVENT_TOPIC, root, false);
    return true;
}

static void handle_uart_line(char *line)
{
    while (*line == ' ' || *line == '\t') {
        ++line;
    }
    size_t length = strlen(line);
    while (length > 0 && (line[length - 1] == '\r' || line[length - 1] == ' ')) {
        line[--length] = '\0';
    }
    if (length == 0) {
        return;
    }

    ESP_LOGI(TAG, "STM32 -> ESP32: %s", line);
    bool valid = false;
    if (strncmp(line, "TEL ", 4) == 0) {
        valid = handle_uart_telemetry(line);
    } else if (strncmp(line, "ACK ", 4) == 0) {
        valid = handle_uart_ack(line);
    } else if (strncmp(line, "EVT ", 4) == 0) {
        valid = handle_uart_event(line);
    } else if (strcmp(line, "PONG") == 0) {
        publish_payload(REPLY_TOPIC, "PONG", 0, false);
        valid = true;
    } else if (strcmp(line, "PING") == 0) {
        valid = uart_send_line("PONG");
    } else {
        ESP_LOGW(TAG, "unsupported STM32 UART line: %s", line);
    }
    if (valid) {
        record_stm32_seen();
    }
}

static void uart_bridge_task(void *arg)
{
    (void)arg;
    char line[UART_LINE_MAX];
    size_t position = 0;
    uint8_t chunk[64];

    while (true) {
        int received = uart_read_bytes(
            CONFIG_LABGUARD_UART_PORT, chunk, sizeof(chunk), pdMS_TO_TICKS(100));
        if (received <= 0) {
            continue;
        }
        for (int i = 0; i < received; ++i) {
            uint8_t byte = chunk[i];
            if (byte == '\n') {
                line[position] = '\0';
                if (position > 0) {
                    handle_uart_line(line);
                }
                position = 0;
                continue;
            }
            /* 过滤杜邦线抖动产生的不可见噪声字节（如 0x00/0xFF），避免污染整帧 */
            if (byte != '\r' && byte != '\t' && (byte < 0x20 || byte > 0x7E)) {
                continue;
            }
            if (position + 1 < sizeof(line)) {
                line[position++] = (char)byte;
            } else {
                ESP_LOGW(TAG, "UART line overflow; resetting line buffer");
                position = 0;
            }
        }
    }
}

static void health_task(void *arg)
{
    (void)arg;
    int64_t last_ping_ms = 0;

    while (true) {
        int64_t current = now_ms();

        xSemaphoreTake(s_state_lock, portMAX_DELAY);
        bool timed_out = s_pending_active &&
                         (current - s_pending_since_ms > CONFIG_LABGUARD_COMMAND_TIMEOUT_MS);
        char timed_out_id[ID_MAX] = {0};
        if (timed_out) {
            snprintf(timed_out_id, sizeof(timed_out_id), "%s", s_pending_id);
            s_pending_active = false;
            s_pending_id[0] = '\0';
        }
        xSemaphoreGive(s_state_lock);

        if (timed_out) {
            publish_rejected(timed_out_id, "command_timeout");
        }

        if (s_stm32_online_known && s_stm32_online &&
            (current - s_last_uart_ms > CONFIG_LABGUARD_STM32_OFFLINE_MS)) {
            s_stm32_online = false;
            oled_display_set_stm32(false);
            ESP_LOGW(TAG, "STM32 UART offline: no valid data for %d ms",
                     CONFIG_LABGUARD_STM32_OFFLINE_MS);
            publish_payload(STM32_STATUS_TOPIC, "offline", 1, true);
        }

        if (current - last_ping_ms >= CONFIG_LABGUARD_PING_INTERVAL_MS) {
            uart_send_line("PING");
            last_ping_ms = current;
        }
        vTaskDelay(pdMS_TO_TICKS(200));
    }
}

static void handle_agent_command(const char *payload)
{
    if (strcmp(payload, "PING") == 0) {
        uart_send_line("PING");
        publish_payload(REPLY_TOPIC, "PONG", 0, false);
        return;
    }

    cJSON *root = cJSON_Parse(payload);
    if (root == NULL) {
        publish_rejected("", "invalid_json");
        return;
    }

    const cJSON *id_item = cJSON_GetObjectItemCaseSensitive(root, "id");
    const cJSON *op_item = cJSON_GetObjectItemCaseSensitive(root, "op");
    const char *id = cJSON_IsString(id_item) ? id_item->valuestring : "";
    const char *op = cJSON_IsString(op_item) ? op_item->valuestring : "";

    if (!id_is_valid(id)) {
        publish_rejected(id, "invalid_id");
        cJSON_Delete(root);
        return;
    }

    if (strcmp(op, "get") == 0) {
        s_force_telemetry_pub = true;
        uart_send_line("GET");
        cJSON_Delete(root);
        return;
    }

    if (strcmp(op, "stop") == 0) {
        /* 紧急停止允许抢占任何挂起中的普通指令 */
        reserve_pending_command(id, true);
        if (!uart_send_line("STOP %s", id)) {
            clear_pending_command(id);
            publish_rejected(id, "uart_tx_failed");
        }
        cJSON_Delete(root);
        return;
    }

    if (strcmp(op, "set") != 0) {
        publish_rejected(id, "unsupported_operation");
        cJSON_Delete(root);
        return;
    }

    if (s_stm32_online_known && !s_stm32_online) {
        publish_rejected(id, "stm32_offline");
        cJSON_Delete(root);
        return;
    }

    const cJSON *window_item = cJSON_GetObjectItemCaseSensitive(root, "window_pct");
    const cJSON *fan_item = cJSON_GetObjectItemCaseSensitive(root, "fan_pct");
    const cJSON *light_item = cJSON_GetObjectItemCaseSensitive(root, "light_pct");
    if (!cJSON_IsNumber(window_item) || !cJSON_IsNumber(fan_item) ||
        !cJSON_IsNumber(light_item)) {
        publish_rejected(id, "missing_or_invalid_targets");
        cJSON_Delete(root);
        return;
    }

    int window_pct = window_item->valueint;
    int fan_pct = fan_item->valueint;
    int light_pct = light_item->valueint;
    if (window_pct < 0 || window_pct > 100 || fan_pct < 0 || fan_pct > 100 ||
        light_pct < 0 || light_pct > 100) {
        publish_rejected(id, "target_out_of_range");
        cJSON_Delete(root);
        return;
    }

    if (!reserve_pending_command(id, false)) {
        publish_rejected(id, "busy");
        cJSON_Delete(root);
        return;
    }
    if (!uart_send_line("CMD %s %d %d %d", id, window_pct, fan_pct, light_pct)) {
        clear_pending_command(id);
        publish_rejected(id, "uart_tx_failed");
    }
    cJSON_Delete(root);
}

static void mqtt_event_handler(void *handler_args, esp_event_base_t base,
                               int32_t event_id, void *event_data)
{
    (void)handler_args;
    (void)base;
    esp_mqtt_event_handle_t event = (esp_mqtt_event_handle_t)event_data;

    switch ((esp_mqtt_event_id_t)event_id) {
    case MQTT_EVENT_CONNECTED:
        s_mqtt_connected = true;
        s_force_telemetry_pub = true;
        oled_display_set_mqtt(true);
        ESP_LOGI(TAG, "MQTT connected");
        esp_mqtt_client_subscribe(s_mqtt, CMD_TOPIC, 1);
        publish_payload(ESP32_STATUS_TOPIC, "online", 1, true);
        publish_payload(STM32_STATUS_TOPIC,
                        s_stm32_online ? "online" : "offline", 1, true);
        break;
    case MQTT_EVENT_DISCONNECTED:
        s_mqtt_connected = false;
        oled_display_set_mqtt(false);
        ESP_LOGW(TAG, "MQTT disconnected");
        break;
    case MQTT_EVENT_DATA:
        /* 支持单包与多包分片重组 */
        if (event->current_data_offset == 0) {
            s_mqtt_rx_is_cmd =
                (event->topic != NULL &&
                 event->topic_len == (int)strlen(CMD_TOPIC) &&
                 memcmp(event->topic, CMD_TOPIC, event->topic_len) == 0 &&
                 event->total_data_len > 0 &&
                 event->total_data_len < MQTT_RX_BUF_MAX);
            s_mqtt_rx_expected_len = event->total_data_len;
        }
        if (s_mqtt_rx_is_cmd && event->data != NULL && event->data_len > 0 &&
            (event->current_data_offset + event->data_len) <= s_mqtt_rx_expected_len &&
            (event->current_data_offset + event->data_len) < MQTT_RX_BUF_MAX) {
            memcpy(s_mqtt_rx_buf + event->current_data_offset,
                   event->data, event->data_len);
            if (event->current_data_offset + event->data_len == s_mqtt_rx_expected_len) {
                s_mqtt_rx_buf[s_mqtt_rx_expected_len] = '\0';
                s_mqtt_rx_is_cmd = false;
                handle_agent_command(s_mqtt_rx_buf);
            }
        }
        break;
    case MQTT_EVENT_ERROR: {
        char err_text[22] = "ERR:MQTT";
        if (event->error_handle != NULL) {
            esp_mqtt_error_codes_t *err = event->error_handle;
            ESP_LOGW(TAG, "MQTT error: type=%d sock_errno=%d conn_rc=%d tls_err=0x%x stack_err=0x%x",
                     err->error_type, err->esp_transport_sock_errno,
                     err->connect_return_code,
                     (unsigned int)err->esp_tls_last_esp_err,
                     (unsigned int)err->esp_tls_stack_err);
            if (err->error_type == MQTT_ERROR_TYPE_CONNECTION_REFUSED) {
                if (err->connect_return_code == MQTT_CONNECTION_REFUSE_BAD_USERNAME) {
                    snprintf(err_text, sizeof(err_text), "ERR:BAD USER");
                } else if (err->connect_return_code == MQTT_CONNECTION_REFUSE_NOT_AUTHORIZED) {
                    snprintf(err_text, sizeof(err_text), "ERR:NO AUTH");
                } else {
                    snprintf(err_text, sizeof(err_text), "ERR:REFUSED %d",
                             err->connect_return_code);
                }
            } else if (err->esp_transport_sock_errno != 0) {
                snprintf(err_text, sizeof(err_text), "ERR:SOCK %d",
                         err->esp_transport_sock_errno);
            }
        }
        oled_display_set_mqtt_error(err_text);
        break;
    }
    default:
        break;
    }
}

static void start_mqtt(void)
{
    if (s_mqtt != NULL) {
        esp_mqtt_client_reconnect(s_mqtt);
        return;
    }
    esp_mqtt_client_config_t config = {0};
    config.broker.address.uri = CONFIG_LABGUARD_MQTT_URI;
    config.credentials.client_id = CONFIG_LABGUARD_MQTT_CLIENT_ID;
    if (strlen(CONFIG_LABGUARD_MQTT_USERNAME) > 0) {
        config.credentials.username = CONFIG_LABGUARD_MQTT_USERNAME;
    }
    if (strlen(CONFIG_LABGUARD_MQTT_PASSWORD) > 0) {
        config.credentials.authentication.password = CONFIG_LABGUARD_MQTT_PASSWORD;
    }
    config.session.keepalive = 30;
    config.session.last_will.topic = ESP32_STATUS_TOPIC;
    config.session.last_will.msg = "offline";
    config.session.last_will.qos = 1;
    config.session.last_will.retain = 1;
    config.network.reconnect_timeout_ms = 3000;
    config.network.timeout_ms = 5000;

    ESP_LOGI(TAG, "Starting MQTT: uri=%s client_id=%s user=%s",
             CONFIG_LABGUARD_MQTT_URI,
             CONFIG_LABGUARD_MQTT_CLIENT_ID,
             strlen(CONFIG_LABGUARD_MQTT_USERNAME) > 0
                 ? CONFIG_LABGUARD_MQTT_USERNAME
                 : "(anonymous)");

    s_mqtt = esp_mqtt_client_init(&config);
    ESP_ERROR_CHECK(esp_mqtt_client_register_event(
        s_mqtt, ESP_EVENT_ANY_ID, mqtt_event_handler, NULL));
    ESP_ERROR_CHECK(esp_mqtt_client_start(s_mqtt));
}

static const char *authmode_name(wifi_auth_mode_t mode)
{
    switch (mode) {
    case WIFI_AUTH_OPEN: return "OPEN";
    case WIFI_AUTH_WEP: return "WEP";
    case WIFI_AUTH_WPA_PSK: return "WPA";
    case WIFI_AUTH_WPA2_PSK: return "WPA2";
    case WIFI_AUTH_WPA_WPA2_PSK: return "WPA/WPA2";
    case WIFI_AUTH_ENTERPRISE: return "EAP";
    case WIFI_AUTH_WPA3_PSK: return "WPA3";
    case WIFI_AUTH_WPA2_WPA3_PSK: return "WPA2/WPA3";
    case WIFI_AUTH_WAPI_PSK: return "WAPI";
    case WIFI_AUTH_OWE: return "OWE";
    default: return "OTHER";
    }
}

static bool ssid_iequals(const char *a, const char *b)
{
    while (*a != '\0' && *b != '\0') {
        if (tolower((unsigned char)*a) != tolower((unsigned char)*b)) {
            return false;
        }
        ++a;
        ++b;
    }
    return *a == '\0' && *b == '\0';
}

static void configure_sta_and_connect(int idx)
{
    if (idx < 0 || idx >= WIFI_PROFILE_COUNT) {
        idx = 0;
    }
    const wifi_compat_profile_t *p = &s_wifi_profiles[idx];

    esp_wifi_set_ps(WIFI_PS_NONE);
    esp_wifi_set_max_tx_power(p->tx_power);
    esp_wifi_set_inactive_time(WIFI_IF_STA, 15);

    int8_t actual_tx = 0;
    esp_wifi_get_max_tx_power(&actual_tx);

    wifi_config_t wifi_config = {0};
    snprintf((char *)wifi_config.sta.ssid, sizeof(wifi_config.sta.ssid),
             "%s", CONFIG_LABGUARD_WIFI_SSID);
    snprintf((char *)wifi_config.sta.password, sizeof(wifi_config.sta.password),
             "%s", CONFIG_LABGUARD_WIFI_PASSWORD);
    wifi_config.sta.scan_method = WIFI_ALL_CHANNEL_SCAN;
    wifi_config.sta.sort_method = WIFI_CONNECT_AP_BY_SIGNAL;
    wifi_config.sta.threshold.authmode =
        strlen(CONFIG_LABGUARD_WIFI_PASSWORD) > 0 ? WIFI_AUTH_WPA_PSK : WIFI_AUTH_OPEN;
    wifi_config.sta.pmf_cfg.capable = p->pmf_capable;
    wifi_config.sta.pmf_cfg.required = false;
    wifi_config.sta.sae_pwe_h2e = WPA3_SAE_PWE_BOTH;
    wifi_config.sta.failure_retry_cnt = 1;

    if (p->use_bssid && s_target_ap_found) {
        wifi_config.sta.bssid_set = true;
        memcpy(wifi_config.sta.bssid, s_target_bssid, sizeof(s_target_bssid));
        wifi_config.sta.channel = s_target_channel;
    } else if (s_target_ap_found && s_target_channel >= 1 && s_target_channel <= 13) {
        wifi_config.sta.channel = s_target_channel;
    }

    ESP_LOGI(TAG,
             "Wi-Fi connect [P%d:%s] ssid=\"%s\" ch=%u bssid_lock=%d tx=%d(%.2fdBm) no11b=%d pmf=%d",
             idx, p->name, CONFIG_LABGUARD_WIFI_SSID,
             (unsigned)wifi_config.sta.channel,
             wifi_config.sta.bssid_set ? 1 : 0,
             (int)actual_tx, actual_tx * 0.25f,
             p->disable_11b ? 1 : 0,
             p->pmf_capable ? 1 : 0);

    esp_err_t cfg_err = esp_wifi_set_config(WIFI_IF_STA, &wifi_config);
    if (cfg_err != ESP_OK) {
        ESP_LOGW(TAG, "esp_wifi_set_config failed: %s", esp_err_to_name(cfg_err));
    }
    esp_err_t conn_err = esp_wifi_connect();
    if (conn_err != ESP_OK) {
        ESP_LOGW(TAG, "esp_wifi_connect failed: %s", esp_err_to_name(conn_err));
    }
}

static void apply_wifi_profile_and_connect(int idx)
{
    if (idx < 0 || idx >= WIFI_PROFILE_COUNT) {
        idx = 0;
    }
    const wifi_compat_profile_t *p = &s_wifi_profiles[idx];

    /* 若带宽、协议或 11b 开关变更，则严格在 stop->config->start 期间重配（满足 esp_wifi_config_11b_rate 时序要求） */
    if (s_wifi_active_profile != idx) {
        s_wifi_restarting = true;
        esp_wifi_stop();
        esp_wifi_set_mode(WIFI_MODE_STA);
        esp_wifi_set_protocol(WIFI_IF_STA, p->protocol);
        esp_wifi_set_bandwidth(WIFI_IF_STA, p->bandwidth);
        esp_err_t b_err = esp_wifi_config_11b_rate(WIFI_IF_STA, p->disable_11b);
        ESP_LOGI(TAG, "Wi-Fi radio reconfig [P%d:%s] bw=%s no11b=%d (err=%s)",
                 idx, p->name,
                 p->bandwidth == WIFI_BW_HT40 ? "HT40" : "HT20",
                 p->disable_11b ? 1 : 0,
                 esp_err_to_name(b_err));
        s_wifi_active_profile = idx;
        ESP_ERROR_CHECK(esp_wifi_start());
        /* 等 WIFI_EVENT_STA_START 投递 WIFI_ACT_STA_READY 后统一发起连接 */
        return;
    }

    configure_sta_and_connect(idx);
}

static void start_wifi_scan_diagnostic(void)
{
    esp_wifi_set_ps(WIFI_PS_NONE);
    esp_wifi_set_max_tx_power(80);

    wifi_scan_config_t scan_cfg = {0};
    scan_cfg.show_hidden = true;
    scan_cfg.scan_type = WIFI_SCAN_TYPE_ACTIVE;
    scan_cfg.scan_time.active.min = 120;
    scan_cfg.scan_time.active.max = 300;

    ESP_LOGI(TAG, "Scanning 2.4GHz Wi-Fi APs for target \"%s\"...",
             CONFIG_LABGUARD_WIFI_SSID);
    oled_display_set_mqtt_error("WF:SCANNING...");
    esp_err_t err = esp_wifi_scan_start(&scan_cfg, false);
    if (err != ESP_OK) {
        ESP_LOGW(TAG, "Wi-Fi scan start failed (%s); connecting directly",
                 esp_err_to_name(err));
        s_wifi_need_rescan = false;
        apply_wifi_profile_and_connect(s_wifi_profile_idx);
    }
}

static void handle_wifi_scan_done(void)
{
    uint16_t ap_num = 0;
    esp_wifi_scan_get_ap_num(&ap_num);
    uint16_t fetch_num = ap_num > WIFI_SCAN_MAX_APS ? WIFI_SCAN_MAX_APS : ap_num;
    if (fetch_num > 0) {
        if (esp_wifi_scan_get_ap_records(&fetch_num, s_scan_records) != ESP_OK) {
            fetch_num = 0;
        }
    } else {
        esp_wifi_clear_ap_list();
    }

    ESP_LOGI(TAG, "Wi-Fi scan done: total=%u (showing up to %u)",
             (unsigned)ap_num, (unsigned)fetch_num);

    s_target_ap_found = false;
    int8_t best_rssi = -127;
    for (uint16_t i = 0; i < fetch_num; ++i) {
        const wifi_ap_record_t *ap = &s_scan_records[i];
        const char *ssid_str = (const char *)ap->ssid;
        bool exact = (strcmp(ssid_str, CONFIG_LABGUARD_WIFI_SSID) == 0);
        bool similar = (!exact && ssid_iequals(ssid_str, CONFIG_LABGUARD_WIFI_SSID));
        if (exact || similar || i < 8) {
            ESP_LOGI(TAG,
                     "  AP[%02u] %s ssid=\"%s\" rssi=%d ch=%u(sec=%d) auth=%s(%d) cipher=%d/%d phy=%s%s%s bssid=%02x:%02x:%02x:%02x:%02x:%02x",
                     (unsigned)i,
                     exact ? "*MATCH*" : (similar ? "!CASE!" : "       "),
                     ssid_str,
                     (int)ap->rssi,
                     (unsigned)ap->primary,
                     (int)ap->second,
                     authmode_name(ap->authmode),
                     (int)ap->authmode,
                     (int)ap->pairwise_cipher,
                     (int)ap->group_cipher,
                     ap->phy_11b ? "b" : "",
                     ap->phy_11g ? "g" : "",
                     ap->phy_11n ? "n" : "",
                     ap->bssid[0], ap->bssid[1], ap->bssid[2],
                     ap->bssid[3], ap->bssid[4], ap->bssid[5]);
        }
        if (exact && ap->rssi > best_rssi) {
            best_rssi = ap->rssi;
            s_target_ap_found = true;
            s_target_channel = ap->primary;
            memcpy(s_target_bssid, ap->bssid, sizeof(s_target_bssid));
        }
    }

    if (!s_target_ap_found) {
        ESP_LOGW(TAG, "Target SSID \"%s\" NOT found in 2.4GHz scan (check 2.4GHz band / hotspot on)",
                 CONFIG_LABGUARD_WIFI_SSID);
        oled_display_set_mqtt_error("WF:NO AP 2.4G");
    }

    s_wifi_need_rescan = false;
    apply_wifi_profile_and_connect(s_wifi_profile_idx);
}

static void wifi_mgr_task(void *arg)
{
    (void)arg;
    while (true) {
        uint32_t bits = 0;
        xTaskNotifyWait(0, 0xFFFFFFFFU, &bits, portMAX_DELAY);
        if (bits & WIFI_ACT_SCAN_DONE) {
            handle_wifi_scan_done();
        }
        if (bits & WIFI_ACT_STA_READY) {
            s_wifi_restarting = false;
            if (s_wifi_need_rescan) {
                start_wifi_scan_diagnostic();
            } else {
                configure_sta_and_connect(s_wifi_profile_idx);
            }
        }
        if (bits & WIFI_ACT_CONNECT) {
            if (s_wifi_need_rescan) {
                start_wifi_scan_diagnostic();
            } else {
                apply_wifi_profile_and_connect(s_wifi_profile_idx);
            }
        }
    }
}

static void wifi_reconnect_timer_cb(void *arg)
{
    (void)arg;
    if (s_wifi_mgr_task != NULL) {
        xTaskNotify(s_wifi_mgr_task, WIFI_ACT_CONNECT, eSetBits);
    }
}

static void wifi_event_handler(void *arg, esp_event_base_t event_base,
                               int32_t event_id, void *event_data)
{
    (void)arg;
    if (event_base == WIFI_EVENT && event_id == WIFI_EVENT_STA_START) {
        if (s_wifi_mgr_task != NULL) {
            xTaskNotify(s_wifi_mgr_task, WIFI_ACT_STA_READY, eSetBits);
        }
    } else if (event_base == WIFI_EVENT && event_id == WIFI_EVENT_SCAN_DONE) {
        if (s_wifi_mgr_task != NULL) {
            xTaskNotify(s_wifi_mgr_task, WIFI_ACT_SCAN_DONE, eSetBits);
        }
    } else if (event_base == WIFI_EVENT && event_id == WIFI_EVENT_STA_CONNECTED) {
        wifi_event_sta_connected_t *conn = (wifi_event_sta_connected_t *)event_data;
        if (conn != NULL) {
            ESP_LOGI(TAG,
                     "Wi-Fi L2 associated [P%d:%s]: ch=%u auth=%s bssid=%02x:%02x:%02x:%02x:%02x:%02x (waiting DHCP...)",
                     s_wifi_profile_idx, s_wifi_profiles[s_wifi_profile_idx].name,
                     (unsigned)conn->channel, authmode_name(conn->authmode),
                     conn->bssid[0], conn->bssid[1], conn->bssid[2],
                     conn->bssid[3], conn->bssid[4], conn->bssid[5]);
        }
        oled_display_set_mqtt_error("WF:DHCP WAIT");
    } else if (event_base == WIFI_EVENT &&
               event_id == WIFI_EVENT_STA_DISCONNECTED) {
        if (s_wifi_restarting) {
            return;
        }
        wifi_event_sta_disconnected_t *disc =
            (wifi_event_sta_disconnected_t *)event_data;
        int reason = disc != NULL ? (int)disc->reason : -1;
        oled_display_set_wifi(false);
        oled_display_set_mqtt(false);

        char wf_err[22];
        snprintf(wf_err, sizeof(wf_err), "WF:R%d P%d", reason, s_wifi_profile_idx);
        oled_display_set_mqtt_error(wf_err);

        ++s_wifi_profile_attempts;
        ++s_wifi_total_fails;
        ESP_LOGW(TAG,
                 "Wi-Fi disconnected [P%d:%s] reason=%d fail=%d; retrying in %lu ms",
                 s_wifi_profile_idx, s_wifi_profiles[s_wifi_profile_idx].name,
                 reason, s_wifi_total_fails, (unsigned long)s_wifi_backoff_ms);

        /* 每个兼容档位失败 2 次自动切换下一档位，完整轮询一圈后重扫 */
        if (s_wifi_profile_attempts >= 2) {
            s_wifi_profile_attempts = 0;
            s_wifi_profile_idx = (s_wifi_profile_idx + 1) % WIFI_PROFILE_COUNT;
            if (s_wifi_profile_idx == 0) {
                s_wifi_need_rescan = true;
            }
        }

        if (s_wifi_reconnect_timer != NULL) {
            esp_timer_stop(s_wifi_reconnect_timer);
            esp_timer_start_once(s_wifi_reconnect_timer,
                                 (uint64_t)s_wifi_backoff_ms * 1000ULL);
        }
        if (s_wifi_backoff_ms < WIFI_BACKOFF_MAX_MS) {
            s_wifi_backoff_ms += 500U;
            if (s_wifi_backoff_ms > WIFI_BACKOFF_MAX_MS) {
                s_wifi_backoff_ms = WIFI_BACKOFF_MAX_MS;
            }
        }
    } else if (event_base == IP_EVENT &&
               event_id == IP_EVENT_STA_GOT_IP) {
        ip_event_got_ip_t *event = (ip_event_got_ip_t *)event_data;
        char ip_text[16];
        char gw_text[16];
        char mask_text[16];
        snprintf(ip_text, sizeof(ip_text), IPSTR, IP2STR(&event->ip_info.ip));
        snprintf(gw_text, sizeof(gw_text), IPSTR, IP2STR(&event->ip_info.gw));
        snprintf(mask_text, sizeof(mask_text), IPSTR, IP2STR(&event->ip_info.netmask));
        s_wifi_backoff_ms = WIFI_BACKOFF_MIN_MS;
        s_wifi_profile_attempts = 0;
        s_wifi_total_fails = 0;
        if (s_wifi_reconnect_timer != NULL) {
            esp_timer_stop(s_wifi_reconnect_timer);
        }
        wifi_ap_record_t ap_info = {0};
        int rssi = 0;
        if (esp_wifi_sta_get_ap_info(&ap_info) == ESP_OK) {
            rssi = ap_info.rssi;
        }
        ESP_LOGI(TAG,
                 "Wi-Fi connected [P%d:%s]: ip=%s mask=%s gw=%s rssi=%d",
                 s_wifi_profile_idx, s_wifi_profiles[s_wifi_profile_idx].name,
                 ip_text, mask_text, gw_text, rssi);
        oled_display_set_ip(ip_text);
        oled_display_set_wifi(true);
        oled_display_set_mqtt_error(NULL);
        start_mqtt();
    } else if (event_base == IP_EVENT &&
               event_id == IP_EVENT_STA_LOST_IP) {
        ESP_LOGW(TAG, "Wi-Fi lost IP address");
        oled_display_set_wifi(false);
        oled_display_set_mqtt(false);
        oled_display_set_mqtt_error("WF:LOST IP");
    }
}

static void wifi_init(void)
{
    ESP_ERROR_CHECK(esp_netif_init());
    ESP_ERROR_CHECK(esp_event_loop_create_default());
    esp_netif_create_default_wifi_sta();

    wifi_init_config_t init_config = WIFI_INIT_CONFIG_DEFAULT();
    ESP_ERROR_CHECK(esp_wifi_init(&init_config));
    ESP_ERROR_CHECK(esp_wifi_set_storage(WIFI_STORAGE_RAM));
    ESP_ERROR_CHECK(esp_event_handler_register(
        WIFI_EVENT, ESP_EVENT_ANY_ID, wifi_event_handler, NULL));
    ESP_ERROR_CHECK(esp_event_handler_register(
        IP_EVENT, IP_EVENT_STA_GOT_IP, wifi_event_handler, NULL));
    ESP_ERROR_CHECK(esp_event_handler_register(
        IP_EVENT, IP_EVENT_STA_LOST_IP, wifi_event_handler, NULL));

    const wifi_compat_profile_t *p0 = &s_wifi_profiles[0];
    ESP_ERROR_CHECK(esp_wifi_set_mode(WIFI_MODE_STA));
    esp_wifi_set_country_code("CN", true);
    esp_wifi_set_protocol(WIFI_IF_STA, p0->protocol);
    esp_wifi_set_bandwidth(WIFI_IF_STA, p0->bandwidth);
    esp_err_t b_err = esp_wifi_config_11b_rate(WIFI_IF_STA, p0->disable_11b);
    ESP_LOGI(TAG, "Initial Wi-Fi config [P0:%s] no11b=%d (err=%s)",
             p0->name, p0->disable_11b ? 1 : 0, esp_err_to_name(b_err));
    s_wifi_active_profile = 0;
    s_wifi_need_rescan = true;
    ESP_ERROR_CHECK(esp_wifi_start());
    esp_wifi_set_ps(WIFI_PS_NONE);
    esp_wifi_set_max_tx_power(p0->tx_power);
    esp_wifi_set_inactive_time(WIFI_IF_STA, 15);
}

static void uart_init(void)
{
    uart_config_t config = {
        .baud_rate = 115200,
        .data_bits = UART_DATA_8_BITS,
        .parity = UART_PARITY_DISABLE,
        .stop_bits = UART_STOP_BITS_1,
        .flow_ctrl = UART_HW_FLOWCTRL_DISABLE,
        .source_clk = UART_SCLK_DEFAULT,
    };
    ESP_ERROR_CHECK(uart_driver_install(
        CONFIG_LABGUARD_UART_PORT, 4096, 2048, 0, NULL, 0));
    ESP_ERROR_CHECK(uart_param_config(CONFIG_LABGUARD_UART_PORT, &config));
    ESP_ERROR_CHECK(uart_set_pin(
        CONFIG_LABGUARD_UART_PORT, CONFIG_LABGUARD_UART_TX_GPIO,
        CONFIG_LABGUARD_UART_RX_GPIO, UART_PIN_NO_CHANGE, UART_PIN_NO_CHANGE));
    /* 强制 RX 内部上拉，防止杜邦线轻触抖动时拉低误触发串口帧错误 */
    gpio_set_pull_mode(CONFIG_LABGUARD_UART_RX_GPIO, GPIO_PULLUP_ONLY);
}

void app_main(void)
{
    esp_err_t ret = nvs_flash_init();
    if (ret == ESP_ERR_NVS_NO_FREE_PAGES ||
        ret == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_ERROR_CHECK(nvs_flash_erase());
        ret = nvs_flash_init();
    }
    ESP_ERROR_CHECK(ret);

    s_state_lock = xSemaphoreCreateMutex();
    configASSERT(s_state_lock != NULL);
    s_uart_tx_lock = xSemaphoreCreateMutex();
    configASSERT(s_uart_tx_lock != NULL);

    const esp_timer_create_args_t reconnect_timer_args = {
        .callback = wifi_reconnect_timer_cb,
        .name = "wifi_reconn",
    };
    ESP_ERROR_CHECK(esp_timer_create(&reconnect_timer_args, &s_wifi_reconnect_timer));

    oled_display_init();
    uart_init();
    xTaskCreate(uart_bridge_task, "uart_bridge", 6144, NULL, 7, NULL);
    xTaskCreate(health_task, "health", 4096, NULL, 4, NULL);
    xTaskCreate(wifi_mgr_task, "wifi_mgr", 4096, NULL, 5, &s_wifi_mgr_task);
    wifi_init();

    ESP_LOGI(TAG, "LabGuard v2.0 gateway started (telemetry interval=%d ms)",
             CONFIG_LABGUARD_TELEMETRY_INTERVAL_MS);
}
