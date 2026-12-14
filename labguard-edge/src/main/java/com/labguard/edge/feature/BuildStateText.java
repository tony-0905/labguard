package com.labguard.edge.feature;

import com.labguard.edge.domain.EnvTargets;
import com.labguard.edge.domain.Telemetry;

import java.util.Locale;

/**
 * 遥测 -> 状态文本 的【唯一化函数】。
 *
 * <p>方案强制规则：任何涉及遥测到状态文本的转换都必须调用本类，禁止在别处内联拼装。
 * 输出遵循四条原则：给偏差、给趋势、给上下文、给目标区间，且格式确定（便于训练/推理同分布）。
 */
public final class BuildStateText {

    private BuildStateText() {
    }

    /**
     * @param current  当前遥测
     * @param previous 上一条遥测（可为 null，表示无历史，趋势记为“无历史”）
     * @param targets  目标区间与阈值
     */
    public static String build(Telemetry current, Telemetry previous, EnvTargets targets) {
        StringBuilder sb = new StringBuilder(256);
        appendTemp(sb, current, previous, targets);
        sb.append("；");
        appendHumidity(sb, current, previous, targets);
        sb.append("；");
        appendLux(sb, current, previous, targets);
        sb.append("；");
        appendGas(sb, "烟雾", current.smokePpm, targets.smokeThresholdPpm);
        sb.append("；");
        appendGas(sb, "可燃气", current.gasPpm, targets.gasThresholdPpm);
        sb.append("；安全状态 ").append(current.safety == null ? "unknown" : current.safety);
        return sb.toString();
    }

    private static void appendTemp(StringBuilder sb, Telemetry c, Telemetry p, EnvTargets t) {
        if (Telemetry.missing(c.tempC)) {
            sb.append("温度 缺失");
            return;
        }
        double deviation = deviationFromRange(c.tempC, t.tempMin, t.tempMax);
        sb.append(String.format(Locale.ROOT, "温度 %s°C（目标 %s–%s，偏差 %s）趋势 %s",
                num(c.tempC), num(t.tempMin), num(t.tempMax), signed(deviation),
                trend(c.tempC, p == null ? Double.NaN : p.tempC)));
    }

    private static void appendHumidity(StringBuilder sb, Telemetry c, Telemetry p, EnvTargets t) {
        if (Telemetry.missing(c.humidityPct)) {
            sb.append("湿度 缺失");
            return;
        }
        double deviation = deviationFromRange(c.humidityPct, t.humidityMin, t.humidityMax);
        sb.append(String.format(Locale.ROOT, "湿度 %s%%（目标 %s–%s，偏差 %s）趋势 %s",
                num(c.humidityPct), num(t.humidityMin), num(t.humidityMax), signed(deviation),
                trend(c.humidityPct, p == null ? Double.NaN : p.humidityPct)));
    }

    private static void appendLux(StringBuilder sb, Telemetry c, Telemetry p, EnvTargets t) {
        if (Telemetry.missing(c.lux)) {
            sb.append("光照 缺失");
            return;
        }
        double deviation = deviationFromRange(c.lux, t.luxMin, t.luxMax);
        sb.append(String.format(Locale.ROOT, "光照 %s%%（目标 %s–%s，偏差 %s）趋势 %s",
                num(c.lux), num(t.luxMin), num(t.luxMax), signed(deviation),
                trend(c.lux, p == null ? Double.NaN : p.lux)));
    }

    /** 烟雾/可燃气在 v1.1 契约里都是 0~100 百分比，不是 ppm。 */
    private static void appendGas(StringBuilder sb, String name, double value, double threshold) {
        if (Telemetry.missing(value)) {
            sb.append(name).append(" 缺失");
            return;
        }
        String flag = value >= threshold ? "超限" : "正常";
        sb.append(String.format(Locale.ROOT, "%s %s%%（阈值 %s%%，%s）", name, num(value), num(threshold), flag));
    }

    /** 超出目标区间的绝对偏差；在区间内返回 0。 */
    private static double deviationFromRange(double value, double min, double max) {
        if (value < min) {
            return value - min;
        }
        if (value > max) {
            return value - max;
        }
        return 0.0;
    }

    private static String trend(double current, double previous) {
        if (Telemetry.missing(previous)) {
            return "无历史";
        }
        double delta = current - previous;
        double eps = 0.05;
        String dir;
        if (delta > eps) {
            dir = "上升";
        } else if (delta < -eps) {
            dir = "下降";
        } else {
            dir = "平稳";
        }
        return String.format(Locale.ROOT, "%s %s", dir, signed(delta));
    }

    private static String num(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private static String signed(double value) {
        return String.format(Locale.ROOT, "%+.2f", value);
    }
}