package com.yu.babycare.agent;

import static com.yu.babycare.agent.ShoppingGoal.require;

import com.yu.babycare.catalog.Catalog.BrandChoice;
import com.yu.babycare.catalog.StoreStockMode;

import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.response.ChatResponse;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.TimeoutException;

/**
 * 一轮规划：模型选动作 → 校验 → 执行 → 观察回写 / One planning turn: model picks, executor
 * validates, runs, and writes the observation back.
 *
 * <p>循环最多 maxSteps-1 次。模型超时、库存故障或工具预算耗尽都会退出循环，由
 * {@link FallbackPolicy} 决定交付已有结果还是降级。本类只做编排，不查目录、不核价、不发日志
 * 内容。
 * Runs at most maxSteps-1 rounds. A model timeout, stock fault or exhausted tool budget exits the
 * loop; {@link FallbackPolicy} either delivers existing results or degrades. This class only
 * orchestrates; it reads no catalog, prices nothing and formats no trace payloads.
 */
final class ShoppingTurnJob {
    private final ToolContext ctx;
    private final ShoppingBrain brain;
    private final ToolDispatcher dispatcher;
    private final FallbackPolicy fallback;
    private final CheckStockTool stock;
    private final StoreStockMode mode;
    private final int maxSteps;
    private final BigDecimal inputRate, outputRate;
    private final String priceVersion;

    ShoppingTurnJob(
            ToolContext ctx,
            ShoppingBrain brain,
            ToolDispatcher dispatcher,
            FallbackPolicy fallback,
            CheckStockTool stock,
            StoreStockMode mode,
            int maxSteps,
            BigDecimal inputRate,
            BigDecimal outputRate,
            String priceVersion) {
        this.ctx = ctx;
        this.brain = brain;
        this.dispatcher = dispatcher;
        this.fallback = fallback;
        this.stock = stock;
        this.mode = mode;
        this.maxSteps = maxSteps;
        this.inputRate = inputRate;
        this.outputRate = outputRate;
        this.priceVersion = priceVersion;
    }

    Guide.Result run() {
        var s = ctx.state;
        // calls 从 1 起算：路由已占第 1 步，所以 maxSteps=4 只剩 3 次模型决策。
        // calls starts at 1 because routing used step one; maxSteps=4 leaves three model decisions.
        String stop = "STEP_LIMIT";
        while (s.calls < maxSteps && s.remaining() > 0) {
            s.calls++;
            long start = System.nanoTime();
            ChatResponse response;
            try {
                // 后三个布尔量按阶段裁剪工具可见性：候选、展示列表、已有结果。
                // The last three booleans prune tool visibility by phase: candidates, displayed list, existing results.
                response =
                        brain.next(
                                s.history,
                                Math.max(1, s.remaining() - 500),
                                s.operation == null,
                                s.goal.filter().brandChoice() != BrandChoice.SIZE_ONLY
                                        && (!s.goal.namedBrands().isEmpty()
                                                || "BRAND_CONSENT"
                                                        .equals(s.goal.state().pending())),
                                !ctx.registry.candidates.isEmpty(),
                                !s.context.displayedSkus().isEmpty(),
                                !ctx.registry.offers.isEmpty() || !ctx.registry.lists.isEmpty());
            } catch (TimeoutException e) {
                stop = "MODEL_TIMEOUT";
                break;
            } catch (ResponseStatusException e) {
                if (ctx.registry.lists.isEmpty() && ctx.registry.offers.isEmpty()) throw e;
                stop = "MODEL_UNAVAILABLE";
                break;
            }
            var usage = response.tokenUsage();
            var metrics = new LinkedHashMap<String, Object>();
            metrics.put("modelMs", s.elapsed(start));
            metrics.put("model", response.modelName());
            metrics.put("inputTokens", usage == null ? null : usage.inputTokenCount());
            metrics.put("outputTokens", usage == null ? null : usage.outputTokenCount());
            if (usage != null
                    && usage.inputTokenCount() != null
                    && usage.outputTokenCount() != null
                    && inputRate != null
                    && outputRate != null
                    && !priceVersion.isBlank()) {
                metrics.put(
                        "estimatedCny",
                        inputRate
                                .multiply(BigDecimal.valueOf(usage.inputTokenCount()))
                                .add(
                                        outputRate.multiply(
                                                BigDecimal.valueOf(usage.outputTokenCount())))
                                .movePointLeft(6));
                metrics.put("priceVersion", priceVersion);
            }
            ctx.tracer.event("model", "decision", metrics);
            if (s.remaining() == 0) {
                stop = "DEADLINE";
                break;
            }
            var message = response.aiMessage();
            var actions = message.toolExecutionRequests();
            // 没有工具、一次超过 3 个、或 request id 重复，都视为无效步：第一次纠正模型，第二次直接收束。
            // No tool, more than three tools, or a duplicate request id is an invalid step: correct once, then stop.
            if (actions.isEmpty()
                    || actions.size() > 3
                    || actions.stream()
                            .anyMatch(r -> r.id() == null || !s.requests.add(r.id()))) {
                if (!s.errors.add("INVALID_STEP")) break;
                ctx.tracer.event(
                        "executor",
                        "rejected",
                        Map.of("error", "INVALID_STEP", "actionCount", actions.size()));
                s.history.add(
                        UserMessage.from(
                                "上一条未提供有效工具请求。请调用 SEARCH_PRODUCTS 查询，CHECK_STOCK 选款，或使用已有结果编号"
                                        + " FINALIZE。"));
                continue;
            }
            s.history.add(message);
            // 多工具只允许在 COMPARE 下并行核验互不依赖的候选；其余情况整批拒绝。
            // Multiple tools are only allowed as parallel independent stock checks under COMPARE; otherwise the batch is rejected.
            if (actions.size() > 1) {
                if (!stock.parallel(actions)) {
                    for (var req : actions)
                        s.history.add(
                                ToolExecutionResultMessage.from(
                                        req,
                                        "{\"error\":\"BATCH_REQUIRES_DISTINCT_ISSUED_CANDIDATES\"}"));
                }
                continue;
            }
            for (var req : actions) {
                Object observation;
                try {
                    require(
                            actions.size() == 1
                                    || Set.of("CHECK_STOCK", "SEARCH_PRODUCTS")
                                            .contains(req.name()),
                            "DEPENDENT_ACTIONS");
                    observation = dispatcher.execute(req);
                } catch (ShoppingGoal.Invalid ex) {
                    observation =
                            Map.of(
                                    "error",
                                    ex.getMessage(),
                                    "instruction",
                                    dispatcher.correction(ex.getMessage()));
                    ctx.tracer.event(
                            "executor",
                            "rejected",
                            Map.of("action", req.name(), "error", ex.getMessage()));
                    if (!s.errors.add(ex.getMessage()))
                        return fallback.fallback(ex.getMessage());
                } catch (StoreStockMode.Paused ex) {
                    return fallback.stopped("stock_manual", StoreStockMode.MANUAL_MESSAGE);
                } catch (ResponseStatusException ex) {
                    if (ex.getStatusCode() != HttpStatus.SERVICE_UNAVAILABLE
                            && ex.getStatusCode() != HttpStatus.GATEWAY_TIMEOUT) throw ex;
                    // 库存服务 503/504 表示“这次没读到”，必须作废旧报价，不能把上一轮价格当本轮结果。
                    // A 503/504 means "not read this time"; old quotes must be invalidated, never reused.
                    // Previously read availability must not be quoted after a failed recheck.
                    ctx.registry.invalidateResults();
                    ctx.registry.candidates.clear();
                    observation = Map.of("status", "UNKNOWN", "instruction", "库存待核实");
                    stop = "STOCK_UNKNOWN";
                }
                if (mode.isPaused(s.store.id()))
                    return fallback.stopped("stock_manual", StoreStockMode.MANUAL_MESSAGE);
                // 模型已经给出终态（澄清或最终结果），本轮立即结束。
                // The model reached a terminal state (clarify or final result); end the turn now.
                if (s.terminal != null) return fallback.delivered(s.terminal, "model", "COMPLETED");
                // observation 编号只在这里推进；工具本身不写历史（并行核验是唯一例外）。
                // Observation ids advance only here; tools never append history (parallel stock is the only exception).
                String oid = "obs" + (++s.sequence);
                s.observations.add(oid);
                s.history.add(
                        ToolExecutionResultMessage.from(
                                req,
                                ctx.json.writeValueAsString(
                                        Map.of(
                                                "observation",
                                                oid,
                                                "conditionsAccepted",
                                                s.operation != null,
                                                "result",
                                                observation))));
            }
        }
        // 退出原因交给收尾策略：有报价先交报价，否则列表，最后降级。
        // The exit reason goes to the wrap-up policy: quotes first, then lists, then degrade.
        return fallback.fallback(stop);
    }
}
