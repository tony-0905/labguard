package com.labguard.edge.assess;

import com.labguard.edge.domain.EnvTargets;
import com.labguard.edge.domain.Telemetry;
import com.labguard.edge.feature.BuildStateText;
import com.labguard.edge.laya.LayaClient;
import com.labguard.edge.laya.LayaDecision;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 环境状态评估：把状态文本作为“文本编码器模型输入”的替代实现，输出 typed 判断。
 *
 * <p>核心是<b>不确定性感知门控</b>：置信度低时倾向升级而非本地乱动；在中等风险区间，
 * 用 {@code costWrongAct} 与可配置的 {@code escalateCost} 比较期望损失，得到可调的
 * operating point（成本-可靠性帕累托前沿）。气体超限时安全优先，直接本地动作。
 * 真实 laya 小模型接入时，只需替换本类的打分部分，保持 {@link Action} 与
 * {@link Assessment} 契约不变。
 */
@Component
public class EnvAssessor {

    private static final double LOW_RISK = 0.2;

    private final AssessmentProperties properties;
    private final LayaClient layaClient;

    public EnvAssessor(AssessmentProperties properties) {
        this(properties, (LayaClient) null);
    }

    public EnvAssessor(AssessmentProperties properties, LayaClient layaClient) {
        this.properties = properties;
        this.layaClient = layaClient;
    }

    @Autowired
    public EnvAssessor(AssessmentProperties properties, ObjectProvider<LayaClient> layaProvider) {
        this(properties, layaProvider.getIfAvailable());
    }

    public Assessment assess(Telemetry current, Telemetry previous, EnvTargets targets) {
        return assess(current, previous, targets, this.properties);
    }

    /** 允许在不修改全局配置的前提下使用临时 operating point 参数进行沙盒评估演练。 */
    public Assessment assess(Telemetry current, Telemetry previous, EnvTargets targets,
                             AssessmentProperties effectiveProperties) {
        AssessmentProperties props = effectiveProperties == null ? this.properties : effectiveProperties;
        String stateText = BuildStateText.build(current, previous, targets);

        List<String> reasons = new ArrayList<>();
        double envRisk = maxOf(
                rangeRisk(current.tempC, targets.tempMin, targets.tempMax, "温度", reasons),
                rangeRisk(current.humidityPct, targets.humidityMin, targets.humidityMax, "湿度", reasons),
                rangeRisk(current.lux, targets.luxMin, targets.luxMax, "光照", reasons));
        double gasRisk = maxOf(
                gasRisk(current.smokePpm, targets.smokeThresholdPpm, "烟雾", reasons, true),
                gasRisk(current.gasPpm, targets.gasThresholdPpm, "可燃气", reasons, false));
        double degradeRisk = clamp01(Math.max(envRisk, gasRisk));
        boolean gasBreach = gasBreach(current, targets);

        double ruleConfidence = confidence(current, previous, targets);
        double confidence = ruleConfidence;
        LayaDecision laya = layaClient == null ? null : layaClient.predict(stateText);
        if (laya != null) {
            double layaConf = clamp01(laya.getConfidence());
            double layaRisk = clamp01(laya.getDegradeRisk());
            if (layaRisk > 0.0) {
                degradeRisk = clamp01(Math.max(degradeRisk, layaRisk));
            }
            // 当 Laya 明确判定 ESCALATE 时，模型概率代表“需要升级的确信度”，映射到低本地执行置信度
            if ("ESCALATE".equalsIgnoreCase(laya.getAction())) {
                confidence = clamp01(Math.min(ruleConfidence, 1.0 - 0.65 * layaConf));
            } else {
                confidence = clamp01(Math.min(ruleConfidence, layaConf));
            }
            reasons.add(String.format("laya 决策 %s（模型概率 %.2f，模型风险 %.2f，融合置信度 %.2f）",
                    laya.getAction(), layaConf, layaRisk, confidence));
        }
        double gasProximity = maxOf(
                proximity(current.smokePpm, targets.smokeThresholdPpm),
                proximity(current.gasPpm, targets.gasThresholdPpm));
        double urgency = clamp01(Math.max(degradeRisk, gasProximity));

        Action action = gasBreach ? actOnSafetyBreach(reasons)
                : decide(degradeRisk, confidence, reasons, props);
        if (!gasBreach && laya != null && "ESCALATE".equalsIgnoreCase(laya.getAction())
                && (action == Action.ACT || degradeRisk >= LOW_RISK)) {
            if (action != Action.ESCALATE) {
                reasons.add("laya 建议升级且风险达标，覆盖为云端复核");
            }
            action = Action.ESCALATE;
        }

        return new Assessment(stateText, round3(degradeRisk), round3(confidence),
                round3(urgency), action, reasons);
    }

    private static boolean gasBreach(Telemetry current, EnvTargets targets) {
        boolean smoke = !Telemetry.missing(current.smokePpm)
                && current.smokePpm >= targets.smokeThresholdPpm;
        boolean gas = !Telemetry.missing(current.gasPpm)
                && current.gasPpm >= targets.gasThresholdPpm;
        return smoke || gas;
    }

    private static Action actOnSafetyBreach(List<String> reasons) {
        reasons.add("气体超限，安全优先，本地立即动作");
        return Action.ACT;
    }

    private Action decide(double degradeRisk, double confidence, List<String> reasons,
                          AssessmentProperties props) {
        if (degradeRisk < LOW_RISK) {
            reasons.add(String.format("综合退化风险 %.2f 低于 %.2f，保持观察", degradeRisk, LOW_RISK));
            return Action.NOOP;
        }
        double actLoss = degradeRisk * props.getCostWrongAct();
        double uncertainty = 1.0 - confidence;
        double escalateLoss = props.getEscalateCost() * (1.0 + uncertainty);
        if (confidence < props.getConfidenceThreshold()) {
            reasons.add(String.format("置信度 %.2f 低于阈值 %.2f，升级云端复核",
                    confidence, props.getConfidenceThreshold()));
            return Action.ESCALATE;
        }
        if (actLoss <= escalateLoss) {
            reasons.add(String.format("本地动作期望损失 %.2f <= 升级损失 %.2f，本地处理",
                    actLoss, escalateLoss));
            return Action.ACT;
        }
        reasons.add(String.format("本地动作期望损失 %.2f > 升级损失 %.2f，升级云端",
                actLoss, escalateLoss));
        return Action.ESCALATE;
    }

    /** 环境量相对目标区间跨度的超差，归一到 0..1。 */
    private static double rangeRisk(double value, double min, double max, String name, List<String> reasons) {
        if (Telemetry.missing(value)) {
            reasons.add(name + " 缺失，无法评估该项");
            return 0.0;
        }
        double deviation = value < min ? min - value : (value > max ? value - max : 0.0);
        double span = max - min;
        if (span <= 0) {
            span = 1.0;
        }
        if (deviation > 0) {
            reasons.add(String.format("%s = %.2f 超出目标区间 [%.2f, %.2f]，偏差 %.2f",
                    name, value, min, max, deviation));
        }
        return clamp01(deviation / span);
    }

    /** 气体相对阈值的风险：阈值一半以下为 0，到阈值线性升到 1，超限封顶 1。 */
    private static double gasRisk(double value, double threshold, String name,
                                  List<String> reasons, boolean requiredChannel) {
        if (Telemetry.missing(value)) {
            if (requiredChannel) {
                reasons.add(name + " 缺失，无法评估该项");
            }
            return 0.0;
        }
        if (value >= threshold) {
            reasons.add(String.format("%s = %.2f 已超阈值 %.2f，触发本地动作", name, value, threshold));
            return 1.0;
        }
        double ratio = value / threshold;
        if (ratio >= 0.85) {
            reasons.add(String.format("%s = %.2f 接近阈值 %.2f", name, value, threshold));
        }
        return clamp01((ratio - 0.5) / 0.5);
    }

    /** 气体越接近阈值越紧急，0..1。 */
    private static double proximity(double value, double threshold) {
        if (Telemetry.missing(value) || threshold <= 0) {
            return 0.0;
        }
        return clamp01(value / threshold);
    }

    private static double confidence(Telemetry current, Telemetry previous, EnvTargets targets) {
        // v1.1 实机只含 4 路物理传感器（无独立可燃气通道），按 4 路计算缺失扣分避免健康帧误扣
        double[] values = {current.tempC, current.humidityPct, current.lux, current.smokePpm};
        int missing = 0;
        for (double value : values) {
            if (Telemetry.missing(value)) {
                missing++;
            }
        }
        double confidence = 1.0 - 0.20 * missing;
        if (ambig(current.tempC, targets.tempMin, targets.tempMax)
                || ambig(current.humidityPct, targets.humidityMin, targets.humidityMax)
                || ambig(current.lux, targets.luxMin, targets.luxMax)) {
            confidence -= 0.10;
        }
        if (nearThreshold(current.smokePpm, targets.smokeThresholdPpm)
                || nearThreshold(current.gasPpm, targets.gasThresholdPpm)) {
            confidence -= 0.10;
        }
        if (previous == null) {
            confidence -= 0.05;
        }
        return clamp01(confidence);
    }

    private static boolean ambig(double value, double min, double max) {
        if (Telemetry.missing(value)) {
            return true;
        }
        double span = max - min;
        if (span <= 0) {
            return true;
        }
        double edge = 0.10 * span;
        return Math.abs(value - min) <= edge || Math.abs(value - max) <= edge;
    }

    private static boolean nearThreshold(double value, double threshold) {
        return !Telemetry.missing(value) && threshold > 0 && value >= 0.85 * threshold;
    }

    private static double maxOf(double... values) {
        double result = 0.0;
        for (double value : values) {
            if (value > result) {
                result = value;
            }
        }
        return result;
    }

    private static double clamp01(double value) {
        return Math.max(0.0, Math.min(1.0, value));
    }

    private static double round3(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }
}