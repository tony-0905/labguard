package com.labguard.edge.safety;

import java.util.Collections;
import java.util.List;

/** 安全联锁结果：是否触发、是否需立即断电/报警、触发原因。 */
public class InterlockResult {

    private final boolean triggered;
    private final boolean emergencyShutdown;
    private final List<String> reasons;

    public InterlockResult(boolean triggered, boolean emergencyShutdown, List<String> reasons) {
        this.triggered = triggered;
        this.emergencyShutdown = emergencyShutdown;
        this.reasons = reasons == null ? Collections.emptyList()
                : Collections.unmodifiableList(reasons);
    }

    public boolean isTriggered() {
        return triggered;
    }

    public boolean isEmergencyShutdown() {
        return emergencyShutdown;
    }

    public List<String> getReasons() {
        return reasons;
    }
}