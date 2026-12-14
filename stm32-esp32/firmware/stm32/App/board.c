/*
 * LabGuard v2.0 STM32F103C8T6 板级硬件驱动（100% 兼容现有实机引脚接线）
 *
 * 相比初版的关键工程优化：
 * 1. 非阻塞 AHT20 两阶段状态机：彻底消除原版每秒 85ms 死等阻塞，保证急停与串口毫秒级响应；
 * 2. AHT20 CRC-8 校验（多项式 0x31）：杜绝 I2C 干扰导致的温湿度毛刺；
 * 3. ADC 去极值中位均值滤波（10 采样去最大最小后取均值）+ 转换超时保护；
 * 4. 独立看门狗（IWDG，约 2.6 秒超时）+ 看门狗复位原因溯源；
 * 5. UART 接收环形缓冲区扩容至 512 字节并统计溢出次数，TX 等待加边界防护。
 */

#include "board.h"

#include "stm32f10x.h"

#define UART_RING_SIZE 512U
#define UART_MONITOR_LINE_MAX 48U
#define UART_TX_SPIN_LIMIT 60000U
#define ADC_WAIT_LIMIT 40000U

#define LDR_LIGHT_FULL_SCALE 100U
#define AHT20_SCL_PIN GPIO_Pin_1
#define AHT20_SDA_PIN GPIO_Pin_2
#define SENSOR_GPIO GPIOA
#define AHT20_ADDRESS 0x38U

typedef enum {
    AHT20_STATE_IDLE = 0,
    AHT20_STATE_MEASURING = 1
} aht20_state_t;

static volatile uint32_t g_milliseconds;
static uint8_t g_uart_ring[UART_RING_SIZE];
static volatile uint16_t g_uart_head;
static volatile uint16_t g_uart_tail;
static volatile uint32_t g_uart_rx_overflows;

static char g_uart_rx_current[UART_MONITOR_LINE_MAX];
static char g_uart_tx_current[UART_MONITOR_LINE_MAX];
static char g_uart_last_rx[UART_MONITOR_LINE_MAX];
static char g_uart_last_tx[UART_MONITOR_LINE_MAX];
static uint8_t g_uart_rx_current_length;
static uint8_t g_uart_tx_current_length;
static volatile uint32_t g_uart_rx_revision;
static volatile uint32_t g_uart_tx_revision;
static volatile uint32_t g_uart_last_rx_ms;

static bool g_was_iwdg_reset;
static bool g_aht20_ready;
static aht20_state_t g_aht20_state = AHT20_STATE_IDLE;
static uint32_t g_aht20_trigger_ms;
static float g_temperature_c;
static float g_humidity_pct;
static int32_t g_light_lux;
static uint32_t g_last_sensor_poll_ms;
static uint32_t g_last_sensor_probe_ms;
static uint32_t g_last_analog_poll_ms;
static uint8_t g_smoke_pct;
static bool g_smoke_alarm_active;
static volatile bool g_buzzer_tone_enabled;
static volatile bool g_buzzer_pin_low;

static void sensor_delay(void);

static uint8_t aht20_crc8(const uint8_t *data, uint8_t length)
{
    uint8_t crc = 0xFFU;
    uint8_t i;
    uint8_t bit;

    for (i = 0U; i < length; ++i) {
        crc ^= data[i];
        for (bit = 0U; bit < 8U; ++bit) {
            if ((crc & 0x80U) != 0U) {
                crc = (uint8_t)((crc << 1) ^ 0x31U);
            } else {
                crc <<= 1;
            }
        }
    }
    return crc;
}

static void capture_uart_line(char byte, char *current,
                              uint8_t *length, char *last,
                              volatile uint32_t *revision)
{
    uint8_t i;

    if (byte == '\r') {
        return;
    }
    if (byte == '\n') {
        current[*length] = '\0';
        if (*length > 0U) {
            for (i = 0U; i <= *length; ++i) {
                last[i] = current[i];
            }
            (*revision)++;
        }
        *length = 0U;
        current[0] = '\0';
        return;
    }
    if (*length + 1U < UART_MONITOR_LINE_MAX) {
        current[(*length)++] = byte;
        current[*length] = '\0';
    } else {
        *length = 0U;
        current[0] = '\0';
    }
}

static void sensor_scl(bool high)
{
    GPIO_WriteBit(SENSOR_GPIO, AHT20_SCL_PIN, high ? Bit_SET : Bit_RESET);
}

static void sensor_sda(bool high)
{
    GPIO_WriteBit(SENSOR_GPIO, AHT20_SDA_PIN, high ? Bit_SET : Bit_RESET);
}

static bool sensor_sda_is_high(void)
{
    return GPIO_ReadInputDataBit(SENSOR_GPIO, AHT20_SDA_PIN) != 0U;
}

static bool sensor_bus_is_idle(void)
{
    sensor_scl(true);
    sensor_sda(true);
    sensor_delay();
    return GPIO_ReadInputDataBit(SENSOR_GPIO, AHT20_SCL_PIN) != 0U &&
           GPIO_ReadInputDataBit(SENSOR_GPIO, AHT20_SDA_PIN) != 0U;
}

static void sensor_delay(void)
{
    volatile uint32_t count = 120U;
    while (count-- > 0U) {
        __NOP();
    }
}

static void sensor_i2c_init(void)
{
    GPIO_InitTypeDef gpio;

    RCC_APB2PeriphClockCmd(RCC_APB2Periph_GPIOA, ENABLE);
    GPIO_StructInit(&gpio);
    gpio.GPIO_Pin = AHT20_SCL_PIN | AHT20_SDA_PIN;
    gpio.GPIO_Speed = GPIO_Speed_50MHz;
    gpio.GPIO_Mode = GPIO_Mode_Out_OD;
    GPIO_Init(SENSOR_GPIO, &gpio);
    GPIO_SetBits(SENSOR_GPIO, AHT20_SCL_PIN | AHT20_SDA_PIN);
}

static void sensor_i2c_start(void)
{
    sensor_sda(true);
    sensor_scl(true);
    sensor_delay();
    sensor_sda(false);
    sensor_delay();
    sensor_scl(false);
    sensor_delay();
}

static void sensor_i2c_stop(void)
{
    sensor_sda(false);
    sensor_scl(false);
    sensor_delay();
    sensor_scl(true);
    sensor_delay();
    sensor_sda(true);
    sensor_delay();
}

static bool sensor_i2c_write_byte(uint8_t value)
{
    uint8_t mask;
    bool acknowledged;

    for (mask = 0x80U; mask != 0U; mask >>= 1) {
        sensor_sda((value & mask) != 0U);
        sensor_delay();
        sensor_scl(true);
        sensor_delay();
        sensor_scl(false);
        sensor_delay();
    }

    sensor_sda(true);
    sensor_delay();
    sensor_scl(true);
    sensor_delay();
    acknowledged = !sensor_sda_is_high();
    sensor_scl(false);
    sensor_delay();
    return acknowledged;
}

static uint8_t sensor_i2c_read_byte(bool acknowledge)
{
    uint8_t value = 0U;
    uint8_t i;

    sensor_sda(true);
    for (i = 0U; i < 8U; ++i) {
        value <<= 1;
        sensor_delay();
        sensor_scl(true);
        sensor_delay();
        if (sensor_sda_is_high()) {
            value |= 1U;
        }
        sensor_scl(false);
        sensor_delay();
    }

    sensor_sda(!acknowledge);
    sensor_delay();
    sensor_scl(true);
    sensor_delay();
    sensor_scl(false);
    sensor_sda(true);
    sensor_delay();
    return value;
}

static bool sensor_i2c_write(uint8_t address, const uint8_t *data,
                             uint8_t length)
{
    uint8_t i;
    bool acknowledged;

    if (!sensor_bus_is_idle()) {
        return false;
    }
    sensor_i2c_start();
    acknowledged = sensor_i2c_write_byte((uint8_t)(address << 1));
    if (acknowledged) {
        for (i = 0U; i < length; ++i) {
            if (!sensor_i2c_write_byte(data[i])) {
                acknowledged = false;
                break;
            }
        }
    }
    sensor_i2c_stop();
    return acknowledged;
}

static bool sensor_i2c_read(uint8_t address, uint8_t *data, uint8_t length)
{
    uint8_t i;

    if (!sensor_bus_is_idle()) {
        return false;
    }
    sensor_i2c_start();
    if (!sensor_i2c_write_byte((uint8_t)((address << 1) | 1U))) {
        sensor_i2c_stop();
        return false;
    }
    for (i = 0U; i < length; ++i) {
        data[i] = sensor_i2c_read_byte(i + 1U < length);
    }
    sensor_i2c_stop();
    return true;
}

static void configure_clock_tick(void)
{
    SystemCoreClockUpdate();
    (void)SysTick_Config(SystemCoreClock / 1000U);
}

static void configure_usart1(void)
{
    GPIO_InitTypeDef gpio;
    USART_InitTypeDef uart;
    NVIC_InitTypeDef nvic;

    RCC_APB2PeriphClockCmd(
        RCC_APB2Periph_GPIOA | RCC_APB2Periph_USART1, ENABLE);

    GPIO_StructInit(&gpio);
    gpio.GPIO_Pin = GPIO_Pin_9;
    gpio.GPIO_Speed = GPIO_Speed_50MHz;
    gpio.GPIO_Mode = GPIO_Mode_AF_PP;
    GPIO_Init(GPIOA, &gpio);

    gpio.GPIO_Pin = GPIO_Pin_10;
    gpio.GPIO_Mode = GPIO_Mode_IN_FLOATING;
    GPIO_Init(GPIOA, &gpio);

    USART_StructInit(&uart);
    uart.USART_BaudRate = 115200;
    uart.USART_WordLength = USART_WordLength_8b;
    uart.USART_StopBits = USART_StopBits_1;
    uart.USART_Parity = USART_Parity_No;
    uart.USART_HardwareFlowControl = USART_HardwareFlowControl_None;
    uart.USART_Mode = USART_Mode_Rx | USART_Mode_Tx;
    USART_Init(USART1, &uart);
    USART_ITConfig(USART1, USART_IT_RXNE, ENABLE);
    USART_Cmd(USART1, ENABLE);

    nvic.NVIC_IRQChannel = USART1_IRQn;
    nvic.NVIC_IRQChannelPreemptionPriority = 1;
    nvic.NVIC_IRQChannelSubPriority = 0;
    nvic.NVIC_IRQChannelCmd = ENABLE;
    NVIC_Init(&nvic);
}

static void configure_servo_pwm(void)
{
    GPIO_InitTypeDef gpio;
    TIM_TimeBaseInitTypeDef base;
    TIM_OCInitTypeDef output;

    RCC_APB2PeriphClockCmd(RCC_APB2Periph_GPIOA, ENABLE);
    RCC_APB1PeriphClockCmd(RCC_APB1Periph_TIM2, ENABLE);

    GPIO_StructInit(&gpio);
    gpio.GPIO_Pin = GPIO_Pin_0;
    gpio.GPIO_Speed = GPIO_Speed_50MHz;
    gpio.GPIO_Mode = GPIO_Mode_AF_PP;
    GPIO_Init(GPIOA, &gpio);

    TIM_TimeBaseStructInit(&base);
    base.TIM_Prescaler = 72U - 1U;
    base.TIM_Period = 20000U - 1U;
    base.TIM_ClockDivision = TIM_CKD_DIV1;
    base.TIM_CounterMode = TIM_CounterMode_Up;
    TIM_TimeBaseInit(TIM2, &base);

    TIM_OCStructInit(&output);
    output.TIM_OCMode = TIM_OCMode_PWM1;
    output.TIM_OutputState = TIM_OutputState_Enable;
    output.TIM_Pulse = LABGUARD_SERVO_MIN_US;
    output.TIM_OCPolarity = TIM_OCPolarity_High;
    TIM_OC1Init(TIM2, &output);
    TIM_Cmd(TIM2, ENABLE);
}

static void configure_indicators_and_inputs(void)
{
    GPIO_InitTypeDef gpio;

    RCC_APB2PeriphClockCmd(
        RCC_APB2Periph_GPIOA | RCC_APB2Periph_GPIOB, ENABLE);

    GPIO_StructInit(&gpio);
    gpio.GPIO_Speed = GPIO_Speed_50MHz;

    /* PB15: 无源蜂鸣器（低电平驱动，空闲拉高静音） */
    gpio.GPIO_Pin = GPIO_Pin_15;
    gpio.GPIO_Mode = GPIO_Mode_Out_PP;
    GPIO_Init(GPIOB, &gpio);
    GPIO_SetBits(GPIOB, GPIO_Pin_15);

    /* PB1: 急停输入, PB11: 安全复位, PB14: 本地舵机步进键 */
    gpio.GPIO_Pin = GPIO_Pin_1 | GPIO_Pin_11 | GPIO_Pin_14;
    gpio.GPIO_Mode = GPIO_Mode_IPU;
    GPIO_Init(GPIOB, &gpio);
}

static void configure_analog_adc(void)
{
    GPIO_InitTypeDef gpio;
    ADC_InitTypeDef adc;
    uint32_t guard;

    RCC_APB2PeriphClockCmd(RCC_APB2Periph_GPIOA | RCC_APB2Periph_ADC1, ENABLE);
    RCC_ADCCLKConfig(RCC_PCLK2_Div6);

    GPIO_StructInit(&gpio);
    /* PA3: MQ-2 烟雾 AO (ADC1_IN3), PA4: LDR 光敏 AO (ADC1_IN4) */
    gpio.GPIO_Pin = GPIO_Pin_3 | GPIO_Pin_4;
    gpio.GPIO_Mode = GPIO_Mode_AIN;
    GPIO_Init(GPIOA, &gpio);

    ADC_DeInit(ADC1);
    ADC_StructInit(&adc);
    adc.ADC_Mode = ADC_Mode_Independent;
    adc.ADC_ScanConvMode = DISABLE;
    adc.ADC_ContinuousConvMode = DISABLE;
    adc.ADC_ExternalTrigConv = ADC_ExternalTrigConv_None;
    adc.ADC_DataAlign = ADC_DataAlign_Right;
    adc.ADC_NbrOfChannel = 1;
    ADC_Init(ADC1, &adc);

    ADC_Cmd(ADC1, ENABLE);

    ADC_ResetCalibration(ADC1);
    guard = ADC_WAIT_LIMIT;
    while (ADC_GetResetCalibrationStatus(ADC1) != RESET && guard-- > 0U) {
    }
    ADC_StartCalibration(ADC1);
    guard = ADC_WAIT_LIMIT;
    while (ADC_GetCalibrationStatus(ADC1) != RESET && guard-- > 0U) {
    }
}

static uint32_t read_adc_once(void)
{
    uint32_t guard = ADC_WAIT_LIMIT;
    ADC_SoftwareStartConvCmd(ADC1, ENABLE);
    while (ADC_GetFlagStatus(ADC1, ADC_FLAG_EOC) == RESET && guard-- > 0U) {
    }
    return (uint32_t)ADC_GetConversionValue(ADC1);
}

/* 10 次采样去除最大与最小值后求均值，抑制开关电源与电机尖峰干扰 */
static uint32_t read_adc_channel_trimmed(uint8_t channel)
{
    uint32_t sum = 0U;
    uint32_t min_val = 4095U;
    uint32_t max_val = 0U;
    uint8_t i;

    ADC_RegularChannelConfig(ADC1, channel, 1, ADC_SampleTime_239Cycles5);
    /* 丢弃切换通道后的首帧，避免多路复用器残余串扰 */
    (void)read_adc_once();

    for (i = 0U; i < 10U; ++i) {
        uint32_t sample = read_adc_once();
        sum += sample;
        if (sample < min_val) {
            min_val = sample;
        }
        if (sample > max_val) {
            max_val = sample;
        }
    }
    return (sum - min_val - max_val) / 8U;
}

static void sample_analog_sensors(void)
{
    uint32_t smoke_avg = read_adc_channel_trimmed(ADC_Channel_3);
    uint32_t ldr_avg = read_adc_channel_trimmed(ADC_Channel_4);
    uint32_t smoke_pct;
    uint32_t ldr_inverted;

    if (smoke_avg >= LABGUARD_SMOKE_ADC_FULL_SCALE) {
        smoke_pct = 100U;
    } else {
        smoke_pct =
            (smoke_avg * 100U + (LABGUARD_SMOKE_ADC_FULL_SCALE / 2U)) /
            LABGUARD_SMOKE_ADC_FULL_SCALE;
    }
    g_smoke_pct = (uint8_t)smoke_pct;

    if (!g_smoke_alarm_active && g_smoke_pct >= LABGUARD_SMOKE_ALARM_ON_PCT) {
        g_smoke_alarm_active = true;
    } else if (g_smoke_alarm_active && g_smoke_pct < LABGUARD_SMOKE_ALARM_OFF_PCT) {
        g_smoke_alarm_active = false;
    }

    /* 4 针光敏电阻模块：光越强阻值越小 -> AO 电压越低，反向映射为 0-100% */
    ldr_inverted = (ldr_avg >= 4095U) ? 0U : (4095U - ldr_avg);
    g_light_lux =
        (int32_t)((ldr_inverted * LDR_LIGHT_FULL_SCALE + 2047U) / 4095U);
}

static void configure_buzzer_timer(void)
{
    TIM_TimeBaseInitTypeDef base;
    NVIC_InitTypeDef nvic;

    RCC_APB1PeriphClockCmd(RCC_APB1Periph_TIM4, ENABLE);

    /* 72 MHz / 72 = 1 MHz；200 us 翻转一次 PB15 -> 2.5 kHz 无源蜂鸣器方波 */
    TIM_TimeBaseStructInit(&base);
    base.TIM_Prescaler = 72U - 1U;
    base.TIM_Period = 200U - 1U;
    base.TIM_ClockDivision = TIM_CKD_DIV1;
    base.TIM_CounterMode = TIM_CounterMode_Up;
    TIM_TimeBaseInit(TIM4, &base);
    TIM_ClearITPendingBit(TIM4, TIM_IT_Update);
    TIM_ITConfig(TIM4, TIM_IT_Update, ENABLE);
    TIM_Cmd(TIM4, DISABLE);

    nvic.NVIC_IRQChannel = TIM4_IRQn;
    nvic.NVIC_IRQChannelPreemptionPriority = 2;
    nvic.NVIC_IRQChannelSubPriority = 0;
    nvic.NVIC_IRQChannelCmd = ENABLE;
    NVIC_Init(&nvic);

    g_buzzer_tone_enabled = false;
    g_buzzer_pin_low = false;
    GPIO_SetBits(GPIOB, GPIO_Pin_15);
}

static void configure_fan_and_light_pwm(void)
{
    GPIO_InitTypeDef gpio;
    TIM_TimeBaseInitTypeDef base;
    TIM_OCInitTypeDef output;

    RCC_APB2PeriphClockCmd(
        RCC_APB2Periph_GPIOA | RCC_APB2Periph_GPIOB, ENABLE);
    RCC_APB1PeriphClockCmd(RCC_APB1Periph_TIM3, ENABLE);

    GPIO_StructInit(&gpio);
    gpio.GPIO_Pin = GPIO_Pin_6 | GPIO_Pin_7;
    gpio.GPIO_Speed = GPIO_Speed_50MHz;
    gpio.GPIO_Mode = GPIO_Mode_AF_PP;
    GPIO_Init(GPIOA, &gpio);

    gpio.GPIO_Pin = GPIO_Pin_0 | GPIO_Pin_10;
    gpio.GPIO_Mode = GPIO_Mode_Out_PP;
    GPIO_Init(GPIOB, &gpio);
    GPIO_ResetBits(GPIOB, GPIO_Pin_0 | GPIO_Pin_10);

    TIM_TimeBaseStructInit(&base);
    base.TIM_Prescaler = 36U - 1U;
    base.TIM_Period = 100U - 1U;
    base.TIM_ClockDivision = TIM_CKD_DIV1;
    base.TIM_CounterMode = TIM_CounterMode_Up;
    TIM_TimeBaseInit(TIM3, &base);

    TIM_OCStructInit(&output);
    output.TIM_OCMode = TIM_OCMode_PWM1;
    output.TIM_OutputState = TIM_OutputState_Enable;
    output.TIM_Pulse = 0U;
    output.TIM_OCPolarity = TIM_OCPolarity_High;
    TIM_OC1Init(TIM3, &output);
    output.TIM_Pulse = 0U;
    TIM_OC2Init(TIM3, &output);
    TIM_Cmd(TIM3, ENABLE);
}

static bool aht20_start_measurement(uint32_t now_ms)
{
    const uint8_t trigger[] = {0xAC, 0x33, 0x00};
    if (!sensor_i2c_write(AHT20_ADDRESS, trigger, sizeof(trigger))) {
        return false;
    }
    g_aht20_trigger_ms = now_ms;
    g_aht20_state = AHT20_STATE_MEASURING;
    return true;
}

static bool aht20_finish_measurement(void)
{
    uint8_t data[7];
    uint32_t humidity_raw;
    uint32_t temperature_raw;
    float humidity_pct;
    float temperature_c;

    g_aht20_state = AHT20_STATE_IDLE;
    if (!sensor_i2c_read(AHT20_ADDRESS, data, sizeof(data))) {
        return false;
    }
    if ((data[0] & 0x80U) != 0U) {
        return false;
    }
    if (aht20_crc8(data, 6U) != data[6]) {
        return false;
    }

    humidity_raw = ((uint32_t)data[1] << 12) |
                   ((uint32_t)data[2] << 4) |
                   ((uint32_t)data[3] >> 4);
    temperature_raw = (((uint32_t)data[3] & 0x0FU) << 16) |
                      ((uint32_t)data[4] << 8) |
                      (uint32_t)data[5];
    humidity_pct = ((float)humidity_raw * 100.0f) / 1048576.0f;
    temperature_c = ((float)temperature_raw * 200.0f) / 1048576.0f - 50.0f;
    if (humidity_pct < 0.0f || humidity_pct > 100.0f ||
        temperature_c < -40.0f || temperature_c > 85.0f) {
        return false;
    }
    g_humidity_pct = humidity_pct;
    g_temperature_c = temperature_c;
    return true;
}

static void probe_sensors(uint32_t now_ms)
{
    const uint8_t aht20_init[] = {0xBE, 0x08, 0x00};

    g_aht20_state = AHT20_STATE_IDLE;
    if (sensor_bus_is_idle()) {
        g_aht20_ready =
            sensor_i2c_write(AHT20_ADDRESS, aht20_init, sizeof(aht20_init));
    } else {
        g_aht20_ready = false;
    }
    g_last_sensor_probe_ms = now_ms;
}

void Board_Init(void)
{
    g_was_iwdg_reset = (RCC_GetFlagStatus(RCC_FLAG_IWDGRST) != RESET);
    RCC_ClearFlag();

    configure_clock_tick();
    configure_indicators_and_inputs();
    configure_analog_adc();
    configure_buzzer_timer();
    configure_servo_pwm();
    configure_fan_and_light_pwm();
    sensor_i2c_init();
    configure_usart1();

    Board_SetWindowPercent(0U);
    Board_SetFanPercent(0U);
    Board_SetLightPercent(0U);
    sample_analog_sensors();
    probe_sensors(0U);
}

void Board_InitWatchdog(void)
{
    /* LSI ~40 kHz / 64 = 625 Hz；Reload = 1625 -> 约 2.6 秒超时自动复位归零 */
    IWDG_WriteAccessCmd(IWDG_WriteAccess_Enable);
    IWDG_SetPrescaler(IWDG_Prescaler_64);
    IWDG_SetReload(1625U);
    IWDG_ReloadCounter();
    IWDG_Enable();
}

void Board_FeedWatchdog(void)
{
    IWDG_ReloadCounter();
}

bool Board_WasWatchdogReset(void)
{
    return g_was_iwdg_reset;
}

void Board_Tick(void)
{
    g_milliseconds++;
}

uint32_t Board_GetMilliseconds(void)
{
    return g_milliseconds;
}

void Board_PollSensors(uint32_t now_ms)
{
    if ((uint32_t)(now_ms - g_last_analog_poll_ms) >= 200U) {
        g_last_analog_poll_ms = now_ms;
        sample_analog_sensors();
    }

    /* 阶段二：非阻塞等待 85ms 后读取 AHT20 结果并校验 CRC-8 */
    if (g_aht20_ready && g_aht20_state == AHT20_STATE_MEASURING) {
        if ((uint32_t)(now_ms - g_aht20_trigger_ms) >= 85U) {
            if (!aht20_finish_measurement()) {
                g_aht20_ready = false;
                g_last_sensor_probe_ms = now_ms - 5000U;
            }
        }
        return;
    }

    if (!g_aht20_ready && (uint32_t)(now_ms - g_last_sensor_probe_ms) >= 5000U) {
        probe_sensors(now_ms);
    }

    /* 阶段一：每 1000ms 非阻塞触发一次 AHT20 采样 */
    if (g_aht20_ready && (uint32_t)(now_ms - g_last_sensor_poll_ms) >= 1000U) {
        g_last_sensor_poll_ms = now_ms;
        if (!aht20_start_measurement(now_ms)) {
            g_aht20_ready = false;
            g_last_sensor_probe_ms = now_ms - 5000U;
        }
    }
}

void Board_UartWrite(const char *data, size_t length)
{
    size_t i;
    for (i = 0U; i < length; ++i) {
        uint32_t guard = UART_TX_SPIN_LIMIT;
        while (USART_GetFlagStatus(USART1, USART_FLAG_TXE) == RESET &&
               guard-- > 0U) {
        }
        USART_SendData(USART1, (uint8_t)data[i]);
        capture_uart_line(data[i], g_uart_tx_current,
                          &g_uart_tx_current_length, g_uart_last_tx,
                          &g_uart_tx_revision);
    }
}

bool Board_UartReadByte(uint8_t *byte)
{
    uint32_t before_revision;

    if (byte == NULL || g_uart_tail == g_uart_head) {
        return false;
    }
    *byte = g_uart_ring[g_uart_tail];
    g_uart_tail = (uint16_t)((g_uart_tail + 1U) % UART_RING_SIZE);
    before_revision = g_uart_rx_revision;
    capture_uart_line((char)*byte, g_uart_rx_current,
                      &g_uart_rx_current_length, g_uart_last_rx,
                      &g_uart_rx_revision);
    if (g_uart_rx_revision != before_revision) {
        g_uart_last_rx_ms = g_milliseconds;
    }
    return true;
}

void Board_UartIrqByte(uint8_t byte)
{
    uint16_t next = (uint16_t)((g_uart_head + 1U) % UART_RING_SIZE);
    if (next != g_uart_tail) {
        g_uart_ring[g_uart_head] = byte;
        g_uart_head = next;
    } else {
        g_uart_rx_overflows++;
    }
}

uint32_t Board_UartRxOverflows(void)
{
    return g_uart_rx_overflows;
}

const char *Board_UartLastRxLine(void)
{
    return g_uart_last_rx;
}

const char *Board_UartLastTxLine(void)
{
    return g_uart_last_tx;
}

uint32_t Board_UartRxRevision(void)
{
    return g_uart_rx_revision;
}

uint32_t Board_UartTxRevision(void)
{
    return g_uart_tx_revision;
}

uint32_t Board_UartLastRxMs(void)
{
    return g_uart_last_rx_ms;
}

void Board_SetWindowPercent(uint8_t percent)
{
    uint16_t compare;
    if (percent > 100U) {
        percent = 100U;
    }
    compare = (uint16_t)(LABGUARD_SERVO_MIN_US +
                         (((uint32_t)percent * LABGUARD_SERVO_SPAN_US) / 100U));
    TIM_SetCompare1(TIM2, compare);
}

void Board_SetFanPercent(uint8_t percent)
{
    if (percent > 100U) {
        percent = 100U;
    }
    if (percent == 0U) {
        TIM_SetCompare1(TIM3, 0U);
        GPIO_ResetBits(GPIOB, GPIO_Pin_0 | GPIO_Pin_10);
        return;
    }
    /* TB6612 通道 A 正转：AIN1 高、AIN2 低 */
    GPIO_SetBits(GPIOB, GPIO_Pin_0);
    GPIO_ResetBits(GPIOB, GPIO_Pin_10);
    TIM_SetCompare1(TIM3, (uint16_t)percent);
}

void Board_SetLightPercent(uint8_t percent)
{
    if (percent > 100U) {
        percent = 100U;
    }
    TIM_SetCompare2(TIM3, (uint16_t)percent);
}

bool Board_EmergencyStopActive(void)
{
    return GPIO_ReadInputDataBit(GPIOB, GPIO_Pin_1) == Bit_RESET;
}

bool Board_ClearButtonActive(void)
{
    return GPIO_ReadInputDataBit(GPIOB, GPIO_Pin_11) == Bit_RESET;
}

bool Board_StepButtonActive(void)
{
    return GPIO_ReadInputDataBit(GPIOB, GPIO_Pin_14) == Bit_RESET;
}

bool Board_SmokeAlarmActive(void)
{
    return g_smoke_alarm_active;
}

void Board_UpdateBuzzer(uint32_t now_ms, bool alarm_active)
{
    bool tone_on = alarm_active && (((now_ms / 250U) & 1U) == 0U);

    if (tone_on == g_buzzer_tone_enabled) {
        return;
    }

    g_buzzer_tone_enabled = tone_on;
    if (tone_on) {
        TIM_SetCounter(TIM4, 0U);
        TIM_ClearITPendingBit(TIM4, TIM_IT_Update);
        TIM_Cmd(TIM4, ENABLE);
    } else {
        TIM_Cmd(TIM4, DISABLE);
        g_buzzer_pin_low = false;
        GPIO_SetBits(GPIOB, GPIO_Pin_15);
    }
}

void Board_BuzzerIrq(void)
{
    if (!g_buzzer_tone_enabled) {
        g_buzzer_pin_low = false;
        GPIO_SetBits(GPIOB, GPIO_Pin_15);
        return;
    }

    g_buzzer_pin_low = !g_buzzer_pin_low;
    if (g_buzzer_pin_low) {
        GPIO_ResetBits(GPIOB, GPIO_Pin_15);
    } else {
        GPIO_SetBits(GPIOB, GPIO_Pin_15);
    }
}

float Board_ReadTemperatureC(void)
{
    return g_temperature_c;
}

float Board_ReadHumidityPercent(void)
{
    return g_humidity_pct;
}

int32_t Board_ReadLightLux(void)
{
    return g_light_lux;
}

uint8_t Board_ReadSmokePercent(void)
{
    return g_smoke_pct;
}

bool Board_Aht20Ready(void)
{
    return g_aht20_ready;
}

bool Board_Bh1750Ready(void)
{
    return true;
}
