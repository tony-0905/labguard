package com.labguard.edge.safety;

import com.labguard.edge.domain.EnvTargets;
import com.labguard.edge.domain.Telemetry;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 安全联锁：烟雾超限或现场急停时，必须在边缘本地毫秒级触发，不依赖网络或大模型。
 *
 * <p>阈值对齐 STM32 固件：烟雾 {@code smoke_pct >= 50} 报警（{@code <40} 解除），
 * {@code safety=estop} 表示物理急停已锁存。本类只做同步、无 IO 的判定，
 * 调用方不得在此路径上引入远程调用。
 */
@Component
public class SafetyInterlock {

    public InterlockResult check(Telemetry telemetry, EnvTargets targets) {
        List<String> reasons = new ArrayList<>();
        if (telemetry.isEmergencyStop()) {
            reasons.add("现场急停已锁存（safety=estop）");
        }
        if (!Telemetry.missing(telemetry.smokePpm)
                && telemetry.smokePpm >= targets.smokeThresholdPpm) {
            reasons.add(String.format("烟雾 %.2f%% >= 阈值 %.2f%%",
                    telemetry.smokePpm, targets.smokeThresholdPpm));
        }
        if (!Telemetry.missing(telemetry.gasPpm)
                && telemetry.gasPpm >= targets.gasThresholdPpm) {
            reasons.add(String.format("可燃气 %.2f%% >= 阈值 %.2f%%",
                    telemetry.gasPpm, targets.gasThresholdPpm));
        }
        boolean triggered = !reasons.isEmpty();
        return new InterlockResult(triggered, triggered, reasons);
    }
}
