#include "oled_display.h"

#include <stdio.h>
#include <string.h>

#include "driver/gpio.h"
#include "driver/i2c.h"
#include "esp_log.h"
#include "esp_rom_sys.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "sdkconfig.h"

#if CONFIG_LABGUARD_OLED_ENABLE

#define OLED_WIDTH 128
#define OLED_PAGES 8
#define OLED_I2C_TIMEOUT_MS 150
#define OLED_REFRESH_MS 500
#define OLED_RETRY_MS 2000

static const char *TAG = "oled";

typedef struct {
    bool wifi_connected;
    bool mqtt_connected;
    bool stm32_online;
    bool telemetry_valid;
    bool estop_active;
    int seq;
    int temp_tenths;
    int humidity_tenths;
    int light_lux;
    int smoke_pct;
    int window_pct;
    int fan_pct;
    int light_pct;
    char ip[16];
    char mqtt_error[22];
} display_state_t;

static i2c_port_t s_port = I2C_NUM_0;
static uint8_t s_address;
static bool s_present;
static bool s_probed_once;
static uint32_t s_last_probe_ms;
static SemaphoreHandle_t s_lock;
static display_state_t s_state;
static uint8_t s_framebuffer[OLED_PAGES][OLED_WIDTH];
static char s_broker[24];
static bool s_i2c_installed;

static const uint8_t FONT_UPPER[] = {
    0x7E, 0x11, 0x11, 0x11, 0x7E, /* A */
    0x7F, 0x49, 0x49, 0x49, 0x36, /* B */
    0x3E, 0x41, 0x41, 0x41, 0x22, /* C */
    0x7F, 0x41, 0x41, 0x22, 0x1C, /* D */
    0x7F, 0x49, 0x49, 0x49, 0x41, /* E */
    0x7F, 0x09, 0x09, 0x09, 0x01, /* F */
    0x3E, 0x41, 0x49, 0x49, 0x7A, /* G */
    0x7F, 0x08, 0x08, 0x08, 0x7F, /* H */
    0x00, 0x41, 0x7F, 0x41, 0x00, /* I */
    0x20, 0x40, 0x41, 0x3F, 0x01, /* J */
    0x7F, 0x08, 0x14, 0x22, 0x41, /* K */
    0x7F, 0x40, 0x40, 0x40, 0x40, /* L */
    0x7F, 0x02, 0x0C, 0x02, 0x7F, /* M */
    0x7F, 0x04, 0x08, 0x10, 0x7F, /* N */
    0x3E, 0x41, 0x41, 0x41, 0x3E, /* O */
    0x7F, 0x09, 0x09, 0x09, 0x06, /* P */
    0x3E, 0x41, 0x51, 0x21, 0x5E, /* Q */
    0x7F, 0x09, 0x19, 0x29, 0x46, /* R */
    0x46, 0x49, 0x49, 0x49, 0x31, /* S */
    0x01, 0x01, 0x7F, 0x01, 0x01, /* T */
    0x3F, 0x40, 0x40, 0x40, 0x3F, /* U */
    0x1F, 0x20, 0x40, 0x20, 0x1F, /* V */
    0x3F, 0x40, 0x38, 0x40, 0x3F, /* W */
    0x63, 0x14, 0x08, 0x14, 0x63, /* X */
    0x07, 0x08, 0x70, 0x08, 0x07, /* Y */
    0x61, 0x51, 0x49, 0x45, 0x43, /* Z */
};

static const uint8_t FONT_DIGIT[] = {
    0x3E, 0x51, 0x49, 0x45, 0x3E, /* 0 */
    0x00, 0x42, 0x7F, 0x40, 0x00, /* 1 */
    0x42, 0x61, 0x51, 0x49, 0x46, /* 2 */
    0x21, 0x41, 0x45, 0x4B, 0x31, /* 3 */
    0x18, 0x14, 0x12, 0x7F, 0x10, /* 4 */
    0x27, 0x45, 0x45, 0x45, 0x39, /* 5 */
    0x3C, 0x4A, 0x49, 0x49, 0x30, /* 6 */
    0x01, 0x71, 0x09, 0x05, 0x03, /* 7 */
    0x36, 0x49, 0x49, 0x49, 0x36, /* 8 */
    0x06, 0x49, 0x49, 0x29, 0x1E, /* 9 */
};

static const uint8_t GLYPH_SPACE[] = {0x00, 0x00, 0x00, 0x00, 0x00};
static const uint8_t GLYPH_COLON[] = {0x00, 0x36, 0x36, 0x00, 0x00};
static const uint8_t GLYPH_PERIOD[] = {0x00, 0x00, 0x60, 0x00, 0x00};
static const uint8_t GLYPH_PERCENT[] = {0x63, 0x13, 0x08, 0x64, 0x63};
static const uint8_t GLYPH_DASH[] = {0x08, 0x08, 0x08, 0x08, 0x08};
static const uint8_t GLYPH_PLUS[] = {0x08, 0x08, 0x3E, 0x08, 0x08};
static const uint8_t GLYPH_SLASH[] = {0x20, 0x10, 0x08, 0x04, 0x02};
static const uint8_t GLYPH_EXCL[] = {0x00, 0x00, 0x5F, 0x00, 0x00};
static const uint8_t GLYPH_QUESTION[] = {0x02, 0x01, 0x51, 0x09, 0x06};

static const uint8_t OLED_INIT_COMMANDS[] = {
    0xAE, 0xD5, 0x80, 0xA8, 0x3F, 0xD3, 0x00, 0x40,
    0x8D, 0x14, 0x20, 0x02, 0xA1, 0xC8, 0xDA, 0x12,
    0x81, 0xCF, 0xD9, 0xF1, 0xDB, 0x40, 0xA4, 0xA6,
    0x2E, 0xAF,
}; /* 0x20,0x02 = 页寻址模式，配合 0xB0|page 每帧强对齐，防止干扰后永久花屏错位 */

static void oled_i2c_install(void)
{
    if (s_i2c_installed) {
        return;
    }
    i2c_config_t config = {
        .mode = I2C_MODE_MASTER,
        .sda_io_num = CONFIG_LABGUARD_OLED_SDA_GPIO,
        .scl_io_num = CONFIG_LABGUARD_OLED_SCL_GPIO,
        .sda_pullup_en = GPIO_PULLUP_ENABLE,
        .scl_pullup_en = GPIO_PULLUP_ENABLE,
        .master.clk_speed = 100000, /* 100 kHz 标准模式，杜邦线与 Wi-Fi 射频环境下更稳 */
        .clk_flags = 0,
    };
    if (i2c_param_config(s_port, &config) == ESP_OK &&
        i2c_driver_install(s_port, I2C_MODE_MASTER, 0, 0, 0) == ESP_OK) {
        s_i2c_installed = true;
    }
}

/* I2C 总线死锁自愈：卸载外设 -> 9 个 SCL 脉冲释放被从机拉死的 SDA -> 发送 STOP -> 重装驱动 */
static void oled_i2c_recover(void)
{
    if (s_i2c_installed) {
        i2c_driver_delete(s_port);
        s_i2c_installed = false;
    }

    gpio_config_t io = {
        .pin_bit_mask = (1ULL << CONFIG_LABGUARD_OLED_SCL_GPIO) |
                        (1ULL << CONFIG_LABGUARD_OLED_SDA_GPIO),
        .mode = GPIO_MODE_INPUT_OUTPUT_OD,
        .pull_up_en = GPIO_PULLUP_ENABLE,
        .pull_down_en = GPIO_PULLDOWN_DISABLE,
        .intr_type = GPIO_INTR_DISABLE,
    };
    gpio_config(&io);
    gpio_set_level(CONFIG_LABGUARD_OLED_SDA_GPIO, 1);
    gpio_set_level(CONFIG_LABGUARD_OLED_SCL_GPIO, 1);
    esp_rom_delay_us(10);

    for (int i = 0; i < 9; ++i) {
        gpio_set_level(CONFIG_LABGUARD_OLED_SCL_GPIO, 0);
        esp_rom_delay_us(10);
        gpio_set_level(CONFIG_LABGUARD_OLED_SCL_GPIO, 1);
        esp_rom_delay_us(10);
    }
    /* 发送 I2C STOP 条件释放总线 */
    gpio_set_level(CONFIG_LABGUARD_OLED_SDA_GPIO, 0);
    esp_rom_delay_us(10);
    gpio_set_level(CONFIG_LABGUARD_OLED_SCL_GPIO, 1);
    esp_rom_delay_us(10);
    gpio_set_level(CONFIG_LABGUARD_OLED_SDA_GPIO, 1);
    esp_rom_delay_us(10);

    oled_i2c_install();
}

static esp_err_t oled_write(uint8_t address, uint8_t control,
                            const uint8_t *data, size_t length)
{
    if (length > OLED_WIDTH) {
        return ESP_ERR_INVALID_SIZE;
    }
    uint8_t buffer[OLED_WIDTH + 1];
    buffer[0] = control;
    memcpy(buffer + 1, data, length);
    return i2c_master_write_to_device(
        s_port, address, buffer, length + 1,
        pdMS_TO_TICKS(OLED_I2C_TIMEOUT_MS));
}

static esp_err_t oled_send_commands(uint8_t address,
                                    const uint8_t *commands,
                                    size_t length)
{
    return oled_write(address, 0x00, commands, length);
}

static esp_err_t oled_flush(void)
{
    for (uint8_t page = 0; page < OLED_PAGES; ++page) {
        const uint8_t position[] = {
            (uint8_t)(0xB0 | page),
            0x00,
            0x10,
        };
        esp_err_t ret = oled_send_commands(s_address, position, sizeof(position));
        if (ret != ESP_OK) {
            return ret;
        }
        ret = oled_write(s_address, 0x40, s_framebuffer[page], OLED_WIDTH);
        if (ret != ESP_OK) {
            return ret;
        }
    }
    return ESP_OK;
}

static const uint8_t *glyph_for(char character)
{
    if (character >= 'a' && character <= 'z') {
        character = (char)(character - 'a' + 'A');
    }
    if (character >= 'A' && character <= 'Z') {
        return FONT_UPPER + (size_t)(character - 'A') * 5;
    }
    if (character >= '0' && character <= '9') {
        return FONT_DIGIT + (size_t)(character - '0') * 5;
    }
    switch (character) {
    case ' ': return GLYPH_SPACE;
    case ':': return GLYPH_COLON;
    case '.': return GLYPH_PERIOD;
    case '%': return GLYPH_PERCENT;
    case '-': return GLYPH_DASH;
    case '+': return GLYPH_PLUS;
    case '/': return GLYPH_SLASH;
    case '!': return GLYPH_EXCL;
    default:  return GLYPH_QUESTION;
    }
}

static void draw_line(uint8_t page, const char *text)
{
    memset(s_framebuffer[page], 0, OLED_WIDTH);
    size_t column = 0;
    while (*text != '\0' && column + 5 < OLED_WIDTH) {
        const uint8_t *glyph = glyph_for(*text++);
        memcpy(s_framebuffer[page] + column, glyph, 5);
        column += 6;
    }
}

static void oled_render(void)
{
    display_state_t st;
    xSemaphoreTake(s_lock, portMAX_DELAY);
    st = s_state;
    xSemaphoreGive(s_lock);

    char line[64];
    draw_line(0, st.estop_active ? "LABGUARD GW !ESTOP!" : "LABGUARD GW V2");

    snprintf(line, sizeof(line), "WF:%s MQ:%s",
             st.wifi_connected ? "ON " : "OFF",
             st.mqtt_connected ? "ON" : "OFF");
    draw_line(1, line);

    snprintf(line, sizeof(line), "BK:%.18s", s_broker);
    draw_line(2, line);

    snprintf(line, sizeof(line), "STM32:%s",
             st.stm32_online ? "ONLINE" : "OFFLINE");
    draw_line(3, line);

    if (st.telemetry_valid) {
        int t_abs = st.temp_tenths < 0 ? -st.temp_tenths : st.temp_tenths;
        int h_abs = st.humidity_tenths < 0 ? 0 : st.humidity_tenths;
        snprintf(line, sizeof(line), "T:%c%d.%dC H:%d.%d%%",
                 st.temp_tenths < 0 ? '-' : '+',
                 (t_abs / 10) % 1000, t_abs % 10,
                 (h_abs / 10) % 1000, h_abs % 10);
        draw_line(4, line);

        snprintf(line, sizeof(line), "LIT:%3d%% SM:%3d%%",
                 st.light_lux, st.smoke_pct);
        draw_line(5, line);

        snprintf(line, sizeof(line), "W:%3d F:%3d L:%3d",
                 st.window_pct, st.fan_pct, st.light_pct);
        draw_line(6, line);
    } else {
        draw_line(4, "DATA:WAITING STM32");
        draw_line(5, "LIT:---% SM:---%");
        draw_line(6, "W:--- F:--- L:---");
    }

    if (!st.mqtt_connected && st.mqtt_error[0] != '\0') {
        draw_line(7, st.mqtt_error);
    } else if (st.wifi_connected && st.ip[0] != '\0') {
        snprintf(line, sizeof(line), "IP:%s", st.ip);
        draw_line(7, line);
    } else {
        draw_line(7, "IP:WAIT");
    }

    esp_err_t ret = oled_flush();
    if (ret != ESP_OK) {
        ESP_LOGW(TAG, "SSD1306 write failed (%s); recovering I2C bus",
                 esp_err_to_name(ret));
        s_present = false;
        oled_i2c_recover();
    }
}

static bool oled_probe_address(uint8_t address)
{
    esp_err_t ret = oled_send_commands(
        address, OLED_INIT_COMMANDS, sizeof(OLED_INIT_COMMANDS));
    if (ret != ESP_OK) {
        return false;
    }
    s_address = address;
    s_present = true;
    ESP_LOGI(TAG, "SSD1306 ready at 0x%02X", address);
    return true;
}

static void oled_probe(void)
{
    uint32_t now = (uint32_t)(xTaskGetTickCount() * portTICK_PERIOD_MS);
    if (s_probed_once && now - s_last_probe_ms < OLED_RETRY_MS) {
        return;
    }
    s_probed_once = true;
    s_last_probe_ms = now;
    if (!oled_probe_address(0x3C) && !oled_probe_address(0x3D)) {
        ESP_LOGW(TAG, "SSD1306 not found; recovering I2C (SDA=GPIO%d SCL=GPIO%d)",
                 CONFIG_LABGUARD_OLED_SDA_GPIO,
                 CONFIG_LABGUARD_OLED_SCL_GPIO);
        oled_i2c_recover();
    }
}

static void oled_task(void *argument)
{
    (void)argument;
    while (true) {
        if (!s_present) {
            oled_probe();
        }
        if (s_present) {
            oled_render();
        }
        vTaskDelay(pdMS_TO_TICKS(OLED_REFRESH_MS));
    }
}

void oled_display_init(void)
{
    s_lock = xSemaphoreCreateMutex();
    configASSERT(s_lock != NULL);

    const char *uri = CONFIG_LABGUARD_MQTT_URI;
    const char *host = strstr(uri, "://");
    host = host == NULL ? uri : host + 3;
    size_t host_length = strcspn(host, "/");
    if (host_length >= sizeof(s_broker) - 5) {
        host_length = sizeof(s_broker) - 6;
    }
    memcpy(s_broker, host, host_length);
    s_broker[host_length] = '\0';

    oled_i2c_install();

    xTaskCreate(oled_task, "oled", 4096, NULL, 3, NULL);
}

void oled_display_set_wifi(bool connected)
{
    xSemaphoreTake(s_lock, portMAX_DELAY);
    s_state.wifi_connected = connected;
    if (!connected) {
        s_state.ip[0] = '\0';
    }
    xSemaphoreGive(s_lock);
}

void oled_display_set_ip(const char *ip)
{
    xSemaphoreTake(s_lock, portMAX_DELAY);
    if (ip == NULL) {
        s_state.ip[0] = '\0';
    } else {
        snprintf(s_state.ip, sizeof(s_state.ip), "%s", ip);
    }
    xSemaphoreGive(s_lock);
}

void oled_display_set_mqtt(bool connected)
{
    xSemaphoreTake(s_lock, portMAX_DELAY);
    s_state.mqtt_connected = connected;
    if (connected) {
        s_state.mqtt_error[0] = '\0';
    }
    xSemaphoreGive(s_lock);
}

void oled_display_set_mqtt_error(const char *error)
{
    xSemaphoreTake(s_lock, portMAX_DELAY);
    if (error == NULL) {
        s_state.mqtt_error[0] = '\0';
    } else {
        snprintf(s_state.mqtt_error, sizeof(s_state.mqtt_error), "%s", error);
    }
    xSemaphoreGive(s_lock);
}

void oled_display_set_stm32(bool online)
{
    xSemaphoreTake(s_lock, portMAX_DELAY);
    s_state.stm32_online = online;
    if (!online) {
        s_state.telemetry_valid = false;
    }
    xSemaphoreGive(s_lock);
}

void oled_display_set_telemetry(int seq, int temp_tenths, int humidity_tenths,
                                int light_lux, int smoke_pct,
                                int window_pct, int fan_pct, int light_pct,
                                bool estop_active)
{
    xSemaphoreTake(s_lock, portMAX_DELAY);
    s_state.telemetry_valid = true;
    s_state.seq = seq;
    s_state.temp_tenths = temp_tenths;
    s_state.humidity_tenths = humidity_tenths;
    s_state.light_lux = light_lux;
    s_state.smoke_pct = smoke_pct;
    s_state.window_pct = window_pct;
    s_state.fan_pct = fan_pct;
    s_state.light_pct = light_pct;
    s_state.estop_active = estop_active;
    xSemaphoreGive(s_lock);
}

#else

void oled_display_init(void) {}
void oled_display_set_wifi(bool connected) { (void)connected; }
void oled_display_set_ip(const char *ip) { (void)ip; }
void oled_display_set_mqtt(bool connected) { (void)connected; }
void oled_display_set_mqtt_error(const char *error) { (void)error; }
void oled_display_set_stm32(bool online) { (void)online; }
void oled_display_set_telemetry(int seq, int temp_tenths, int humidity_tenths,
                                int light_lux, int smoke_pct,
                                int window_pct, int fan_pct, int light_pct,
                                bool estop_active)
{
    (void)seq; (void)temp_tenths; (void)humidity_tenths;
    (void)light_lux; (void)smoke_pct; (void)window_pct;
    (void)fan_pct; (void)light_pct; (void)estop_active;
}

#endif
