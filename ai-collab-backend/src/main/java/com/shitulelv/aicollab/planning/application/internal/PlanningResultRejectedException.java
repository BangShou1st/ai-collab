package com.shitulelv.aicollab.planning.application.internal;

import java.util.List;
import java.util.Map;

/** 规划结果内容被 Java 拒绝（HTTP 422）；不写版本，由 worker 转为 fail 回调。 */
public class PlanningResultRejectedException extends RuntimeException {

    private final String code;
    private final List<Map<String, Object>> issues;

    public PlanningResultRejectedException(String code, List<Map<String, Object>> issues) {
        super(code);
        this.code = code;
        this.issues = issues == null ? List.of() : List.copyOf(issues);
    }

    public String code() {
        return code;
    }

    public List<Map<String, Object>> issues() {
        return issues;
    }
}
