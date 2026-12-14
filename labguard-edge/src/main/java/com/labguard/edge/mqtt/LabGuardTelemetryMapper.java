package com.labguard.edge.mqtt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labguard.edge.domain.Telemetry;
import org.springframework.stereotype.Component;

/**
 * 按 ESP32 v1.1 契约把多种 payload 结构归一为 {@link Telemetry}。
 *
 * <ul>
 *   <li>{@code labguard/stm32/telemetry}: 传感器在 {@code sensors} 对象里
 *       （{@code temp_c}/{@code humidity_pct}/{@code light_lux}/{@code smoke_pct}），
 *       执行器在 {@code actuators}，安全态在 {@code safety}。</li>
 *   <li>{@code labguard/esp32/state/<module>}: 旧协议的 {@code data} 对象，保留兼容。</li>
 * </ul>
 *
 * <p>字段名兼容 snake_case / camelCase；缺失保留 NaN；非 JSON（online/offline、PING）或
 * 只有模拟 level 的 demo 状态返回 null，不污染真实遥测窗口。
 */
@Component
public class LabGuardTelemetryMapper implements TelemetryMapper {

    private final ObjectMapper mapper;

    public LabGuardTelemetryMapper(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public Telemetry map(String topic, byte[] payload) {
        if (topic == null || payload == null || payload.length == 0) {
            return null;
        }
        JsonNode root;
        try {
            root = mapper.readTree(payload);
        } catch (Exception e) {
            return null;
        }
        if (root == null || !root.isObject()) {
            return null;
        }

        JsonNode body = root.get("sensors");
        if (body == null || !body.isObject()) {
            JsonNode data = root.get("data");
            body = (data != null && data.isObject()) ? data : root;
        }

        Telemetry telemetry = new Telemetry();
        telemetry.tempC = number(body, "temp_c", "tempC", "celsius", "temperature");
        telemetry.humidityPct = number(body, "humidity_pct", "humidity", "humidityPct", "hum_pct");
        telemetry.lux = number(body, "light_lux", "lux", "illuminance");
        telemetry.smokePpm = number(body, "smoke_pct", "smoke", "smoke_ppm", "smokePpm");
        telemetry.gasPpm = number(body, "gas", "gas_ppm", "gasPpm", "combustible");
        telemetry.timestampMillis = timestamp(root);

        JsonNode actuators = root.get("actuators");
        if (actuators != null && actuators.isObject()) {
            telemetry.windowPct = number(actuators, "window_pct", "windowPct");
            telemetry.fanPct = number(actuators, "fan_pct", "fanPct");
            telemetry.lightPct = number(actuators, "light_pct", "lightPct");
        }
        String safety = text(root, "safety");
        if (safety != null) {
            telemetry.safety = safety;
        }
        telemetry.seq = longValue(root, "seq");
        telemetry.source = text(root, "source");

        if (allMissing(telemetry)) {
            return null;
        }
        return telemetry;
    }

    private static Long longValue(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.canConvertToLong()) {
            return value.asLong();
        }
        if (value.isTextual()) {
            try {
                return Long.parseLong(value.asText().trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static long timestamp(JsonNode root) {
        JsonNode ts = root.get("timestampMillis");
        if (ts == null) {
            ts = root.get("timestamp");
        }
        if (ts == null) {
            ts = root.get("ts");
        }
        if (ts != null && ts.canConvertToLong()) {
            return ts.asLong();
        }
        // 协议里的 ts_ms 是设备开机计时，不是 Unix 时间；统一用服务器收到时间
        return System.currentTimeMillis();
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static double number(JsonNode node, String... names) {
        for (String name : names) {
            JsonNode value = node.get(name);
            if (value == null || value.isNull()) {
                continue;
            }
            if (value.isNumber()) {
                return value.asDouble();
            }
            if (value.isTextual()) {
                try {
                    return Double.parseDouble(value.asText().trim());
                } catch (NumberFormatException ignored) {
                    // 非数值文本，继续尝试下一个别名
                }
            }
        }
        return Double.NaN;
    }

    private static boolean allMissing(Telemetry t) {
        return Double.isNaN(t.tempC) && Double.isNaN(t.humidityPct) && Double.isNaN(t.lux)
                && Double.isNaN(t.smokePpm) && Double.isNaN(t.gasPpm);
    }
}
