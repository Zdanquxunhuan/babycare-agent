package com.yu.babycare.agent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Objects;

/**
 * 规划器结构化追踪 / Structured planner trace.
 *
 * <p>每轮只写同一类日志行，字段固定为 turnId、stepId、actor、event、operation、details，
 * 评测脚本按 messageId 关联。关闭 trace 时完全不构造日志内容。
 * Emits one line shape per turn with fixed fields: turnId, stepId, actor, event, operation and
 * details; eval scripts correlate by messageId. Nothing is serialized when trace is off.
 */
final class TurnTracer {
    private static final Logger log = LoggerFactory.getLogger(ShoppingPlanner.class);
    private final TurnState state;
    private final ObjectMapper json;
    private final boolean enabled;

    TurnTracer(TurnState state, ObjectMapper json, boolean enabled) {
        this.state = state;
        this.json = json;
        this.enabled = enabled;
    }

    void event(String actor, String kind, Object details) {
        if (enabled)
            log.info(
                    "shoppingPlanner={}",
                    json.writeValueAsString(
                            Map.of(
                                    "turnId",
                                    state.id,
                                    "stepId",
                                    state.calls,
                                    "actor",
                                    actor,
                                    "event",
                                    kind,
                                    "operation",
                                    Objects.toString(state.operation, ""),
                                    "details",
                                    details)));
    }
}
