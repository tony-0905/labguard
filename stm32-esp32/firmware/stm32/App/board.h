#ifndef LABGUARD_BOARD_H
#define LABGUARD_BOARD_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

/* 舵机脉宽标定参数（单位：微秒，50 Hz 周期 20000 us） */
#define LABGUARD_SERVO_MIN_US 500U
#define LABGUARD_SERVO_SPAN_US 2000U

/* MQ-2 烟雾滞回报警阈值（%）与 ADC 满量程 */
#define LABGUARD_SMOKE_ADC_FULL_SCALE 3102U
#define LABGUARD_SMOKE_ALARM_ON_PCT 50U
#define LABGUARD_SMOKE_ALARM_OFF_PCT 40U

void Board_Init(void);
void Board_InitWatchdog(void);
void Board_FeedWatchdog(void);
bool Board_WasWatchdogReset(void);
void Board_Tick(void);
uint32_t Board_GetMilliseconds(void);
void Board_PollSensors(uint32_t now_ms);

void Board_UartWrite(const char *data, size_t length);
bool Board_UartReadByte(uint8_t *byte);
void Board_UartIrqByte(uint8_t byte);
uint32_t Board_UartRxOverflows(void);
const char *Board_UartLastRxLine(void);
const char *Board_UartLastTxLine(void);
uint32_t Board_UartRxRevision(void);
uint32_t Board_UartTxRevision(void);
uint32_t Board_UartLastRxMs(void);

void Board_SetWindowPercent(uint8_t percent);
void Board_SetFanPercent(uint8_t percent);
void Board_SetLightPercent(uint8_t percent);

bool Board_EmergencyStopActive(void);
bool Board_ClearButtonActive(void);
bool Board_StepButtonActive(void);
bool Board_SmokeAlarmActive(void);
void Board_UpdateBuzzer(uint32_t now_ms, bool alarm_active);
void Board_BuzzerIrq(void);

float Board_ReadTemperatureC(void);
float Board_ReadHumidityPercent(void);
int32_t Board_ReadLightLux(void);
uint8_t Board_ReadSmokePercent(void);
bool Board_Aht20Ready(void);
bool Board_Bh1750Ready(void);

#endif
