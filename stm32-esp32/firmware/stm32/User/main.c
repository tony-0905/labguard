/*
 * LabGuard v2.0 STM32F103C8T6 主控程序
 *
 * 优化点：
 * 1. 全主循环零阻塞运行（配合非阻塞 AHT20 状态机）+ 独立看门狗（IWDG）保护；
 * 2. PB1 急停零延迟锁存，PB11 复位按键增加 25ms 消抖与 PB1 未释放防误解；
 * 3. 烟雾滞回报警或 PB14 现场步进操作后立即推送事件与最新 TEL 帧；
 * 4. 主 OLED 状态栏三态指示：EST（急停）/ SMK（烟雾报警）/ RUN（正常）。
 */

#include "board.h"
#include "labguard_controller.h"
#include "OLED.h"

static labguard_controller_t g_controller;

static void oled_draw_labels(void)
{
    OLED_SelectBus(OLED_BUS_MAIN);
    OLED_Clear();
    OLED_ShowString(1, 1, "SEQ:");
    OLED_ShowString(2, 1, "T");
    OLED_ShowString(2, 5, "C H:");
    OLED_ShowString(2, 12, "%");
    OLED_ShowString(3, 1, "W:");
    OLED_ShowString(3, 6, "F:");
    OLED_ShowString(3, 11, "L:");
    OLED_ShowString(4, 1, "LIT:");
    OLED_ShowString(4, 8, "% SM:");
    OLED_ShowString(4, 16, "%");
}

static void run_fan_bench_test(void)
{
    uint32_t started_ms = Board_GetMilliseconds();
    uint32_t stopped_ms;

    OLED_SelectBus(OLED_BUS_MAIN);
    OLED_Clear();
    OLED_ShowString(1, 1, "FAN TEST");
    OLED_ShowString(2, 1, "TB6612 CH-A");
    OLED_ShowString(3, 1, "PWM:030%");
    OLED_ShowString(4, 1, "RUNNING...");
    Board_SetFanPercent(30U);

    while ((uint32_t)(Board_GetMilliseconds() - started_ms) < 5000U) {
        if (Board_EmergencyStopActive()) {
            Board_SetFanPercent(0U);
            OLED_ShowString(4, 1, "ESTOP STOP");
            stopped_ms = Board_GetMilliseconds();
            while ((uint32_t)(Board_GetMilliseconds() - stopped_ms) < 1000U) {
            }
            return;
        }
    }

    Board_SetFanPercent(0U);
    OLED_ShowString(4, 1, "TEST DONE");
}

static int round_to_int(float value)
{
    return (int)(value >= 0.0f ? value + 0.5f : value - 0.5f);
}

static void oled_update(uint32_t now_ms)
{
    static uint32_t last_update_ms;
    int temperature;
    int humidity;
    int light_lux;
    int smoke_pct;
    const char *state_tag;

    if ((uint32_t)(now_ms - last_update_ms) < 500U) {
        return;
    }
    last_update_ms = now_ms;
    OLED_SelectBus(OLED_BUS_MAIN);

    temperature = round_to_int(Board_ReadTemperatureC());
    humidity = round_to_int(Board_ReadHumidityPercent());
    light_lux = (int)Board_ReadLightLux();
    smoke_pct = (int)Board_ReadSmokePercent();

    if (g_controller.safety_stop_latched) {
        state_tag = "EST";
    } else if (Board_SmokeAlarmActive()) {
        state_tag = "SMK";
    } else {
        state_tag = "RUN";
    }

    OLED_ShowNum(1, 5, g_controller.seq, 5);
    OLED_ShowString(1, 11, (char *)state_tag);

    if (Board_Aht20Ready()) {
        OLED_ShowSignedNum(2, 2, temperature, 2);
        OLED_ShowNum(2, 9, (uint32_t)humidity, 3);
    } else {
        OLED_ShowString(2, 2, "--");
        OLED_ShowString(2, 9, "---");
    }

    OLED_ShowNum(3, 3, g_controller.window_pct, 3);
    OLED_ShowNum(3, 8, g_controller.fan_pct, 3);
    OLED_ShowNum(3, 13, g_controller.light_pct, 3);

    if (Board_Bh1750Ready()) {
        OLED_ShowNum(4, 5, (uint32_t)light_lux, 3);
    } else {
        OLED_ShowString(4, 5, "---");
    }
    OLED_ShowNum(4, 13, (uint32_t)smoke_pct, 3);
}

static void oled_monitor_segment(uint8_t line, const char *prefix,
                                 const char *text, uint8_t offset)
{
    char buffer[17];
    uint8_t column = 0U;

    while (*prefix != '\0' && column < 16U) {
        buffer[column++] = *prefix++;
    }
    while (text[offset] != '\0' && column < 16U) {
        buffer[column++] = text[offset++];
    }
    while (column < 16U) {
        buffer[column++] = ' ';
    }
    buffer[16] = '\0';
    OLED_ShowString(line, 1, buffer);
}

static void oled_monitor_update(uint32_t now_ms)
{
    static uint32_t last_rx_revision;
    static uint32_t last_tx_revision;
    static bool last_rx_online;
    static bool initialized;
    uint32_t rx_revision = Board_UartRxRevision();
    uint32_t tx_revision = Board_UartTxRevision();
    bool rx_online =
        (rx_revision > 0U) && ((uint32_t)(now_ms - Board_UartLastRxMs()) < 10000U);

    if (initialized && rx_revision == last_rx_revision &&
        tx_revision == last_tx_revision && rx_online == last_rx_online) {
        return;
    }

    OLED_SelectBus(OLED_BUS_MONITOR);
    if (!initialized) {
        OLED_Clear();
        initialized = true;
    }
    if (rx_online) {
        oled_monitor_segment(1, "RX ", Board_UartLastRxLine(), 0U);
        oled_monitor_segment(2, "   ", Board_UartLastRxLine(), 13U);
    } else {
        oled_monitor_segment(1, "RX ", "(OFFLINE)", 0U);
        oled_monitor_segment(2, "   ", "", 0U);
    }
    oled_monitor_segment(3, "TX ", Board_UartLastTxLine(), 0U);
    oled_monitor_segment(4, "   ", Board_UartLastTxLine(), 13U);
    OLED_SelectBus(OLED_BUS_MAIN);

    last_rx_revision = rx_revision;
    last_tx_revision = tx_revision;
    last_rx_online = rx_online;
}

static void uart_write(void *context, const char *data, size_t length)
{
    (void)context;
    Board_UartWrite(data, length);
}

static void set_window(void *context, uint8_t percent)
{
    (void)context;
    Board_SetWindowPercent(percent);
}

static void set_fan(void *context, uint8_t percent)
{
    (void)context;
    Board_SetFanPercent(percent);
}

static void set_light(void *context, uint8_t percent)
{
    (void)context;
    Board_SetLightPercent(percent);
}

static bool emergency_stop_active(void *context)
{
    (void)context;
    return Board_EmergencyStopActive();
}

static float read_temperature(void *context)
{
    (void)context;
    return Board_ReadTemperatureC();
}

static float read_humidity(void *context)
{
    (void)context;
    return Board_ReadHumidityPercent();
}

static int32_t read_light(void *context)
{
    (void)context;
    return Board_ReadLightLux();
}

static uint8_t read_smoke(void *context)
{
    (void)context;
    return Board_ReadSmokePercent();
}

int main(void)
{
    labguard_platform_t platform = {
        .context = NULL,
        .uart_write = uart_write,
        .set_window_pct = set_window,
        .set_fan_pct = set_fan,
        .set_light_pct = set_light,
        .emergency_stop_active = emergency_stop_active,
        .read_temp_c = read_temperature,
        .read_humidity_pct = read_humidity,
        .read_light_lux = read_light,
        .read_smoke_pct = read_smoke,
    };
    bool clear_raw_last = false;
    bool clear_stable_pressed = false;
    uint32_t clear_debounce_ms = 0U;
    bool step_raw_last = false;
    bool step_stable_pressed = false;
    uint32_t step_debounce_ms = 0U;
    bool smoke_alarm_was_active = false;
    uint8_t byte;

    Board_Init();
    OLED_Init();
    OLED_InitBus(OLED_BUS_MONITOR);
    OLED_SelectBus(OLED_BUS_MAIN);
    if (Board_ClearButtonActive()) {
        run_fan_bench_test();
    }
    oled_draw_labels();

    labguard_controller_init(&g_controller, &platform, Board_GetMilliseconds());
    if (Board_WasWatchdogReset()) {
        const char msg[] = "EVT boot labguard_stm32_iwdg_reset\r\n";
        Board_UartWrite(msg, sizeof(msg) - 1U);
    } else {
        const char msg[] = "EVT boot labguard_stm32_ready\r\n";
        Board_UartWrite(msg, sizeof(msg) - 1U);
    }

    Board_InitWatchdog();

    while (1) {
        uint32_t now_ms;
        bool smoke_alarm;
        uint8_t uart_budget = 64U;

        Board_FeedWatchdog();

        while (uart_budget-- > 0U && Board_UartReadByte(&byte)) {
            labguard_controller_receive_byte(&g_controller, byte);
        }

        now_ms = Board_GetMilliseconds();
        smoke_alarm = Board_SmokeAlarmActive();
        Board_UpdateBuzzer(now_ms, smoke_alarm);
        if (smoke_alarm != smoke_alarm_was_active) {
            if (smoke_alarm) {
                const char msg[] = "EVT smoke_alarm detected\r\n";
                Board_UartWrite(msg, sizeof(msg) - 1U);
            } else {
                const char msg[] = "EVT smoke_alarm cleared\r\n";
                Board_UartWrite(msg, sizeof(msg) - 1U);
            }
            smoke_alarm_was_active = smoke_alarm;
            labguard_controller_request_telemetry(&g_controller, now_ms);
        }

        labguard_controller_poll(&g_controller, now_ms);
        Board_PollSensors(now_ms);
        oled_update(now_ms);
        oled_monitor_update(now_ms);

        /* PB14 本地舵机 +25% 步进按键（25ms 消抖，触发后同步事件与遥测） */
        {
            bool step_raw = Board_StepButtonActive();
            if (step_raw != step_raw_last) {
                step_raw_last = step_raw;
                step_debounce_ms = now_ms;
            } else if (((uint32_t)(now_ms - step_debounce_ms) >= 25U) &&
                       (step_raw != step_stable_pressed)) {
                step_stable_pressed = step_raw;
                if (step_stable_pressed && !g_controller.safety_stop_latched) {
                    uint8_t next_window = (g_controller.window_pct >= 100U)
                                              ? 0U
                                              : (uint8_t)(g_controller.window_pct + 25U);
                    const char evt[] = "EVT local_override step_button_window\r\n";
                    if (next_window > 100U) {
                        next_window = 100U;
                    }
                    g_controller.window_pct = next_window;
                    Board_SetWindowPercent(next_window);
                    Board_UartWrite(evt, sizeof(evt) - 1U);
                    labguard_controller_request_telemetry(&g_controller, now_ms);
                }
            }
        }

        /* PB11 授权安全复位按键（25ms 消抖） */
        {
            bool clear_raw = Board_ClearButtonActive();
            if (clear_raw != clear_raw_last) {
                clear_raw_last = clear_raw;
                clear_debounce_ms = now_ms;
            } else if (((uint32_t)(now_ms - clear_debounce_ms) >= 25U) &&
                       (clear_raw != clear_stable_pressed)) {
                clear_stable_pressed = clear_raw;
                if (clear_stable_pressed) {
                    (void)labguard_controller_clear_safety_stop(
                        &g_controller, now_ms);
                }
            }
        }
    }
}
