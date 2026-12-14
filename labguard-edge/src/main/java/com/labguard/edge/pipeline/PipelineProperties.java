package com.labguard.edge.pipeline;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 遥测闭环配置：是否允许决策结果自动下发命令。
 *
 * <p>默认关闭，避免在硬件模块尚未确认时误动作；演示或联调时显式打开。
 * 自动策略按目标区间动态计算三路执行器，不在这里写死目标值。
 */
@ConfigurationProperties(prefix = "labguard.pipeline")
public class PipelineProperties {

    private boolean autoCommandEnabled = false;
    /** 是否将 Laya 模型评估放到独立单线程执行器，避免阻塞 MQTT 回调线程（安全联锁始终同步执行）。 */
    private boolean asyncAssessEnabled = true;

    public boolean isAutoCommandEnabled() {
        return autoCommandEnabled;
    }

    public void setAutoCommandEnabled(boolean autoCommandEnabled) {
        this.autoCommandEnabled = autoCommandEnabled;
    }

    public boolean isAsyncAssessEnabled() {
        return asyncAssessEnabled;
    }

    public void setAsyncAssessEnabled(boolean asyncAssessEnabled) {
        this.asyncAssessEnabled = asyncAssessEnabled;
    }
}
