package com.yu.babycare.agent;

import static com.yu.babycare.agent.ShoppingGoal.require;

import com.yu.babycare.catalog.Catalog.BrandChoice;
import com.yu.babycare.catalog.StoreStockMode;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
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

    /**
     * 执行本轮规划循环：模型选动作 → 校验 → 执行 → 观察回写，直到终态或预算耗尽。
     * Runs this turn's planning loop: the model picks, the executor validates and runs, the
     * observation is written back, until a terminal state or the budget runs out.
     *
     * <p>退出原因写入 {@code stop}，最终统一交给 {@link FallbackPolicy#fallback(String)} 交付。
     * The exit reason is stored in {@code stop} and handed to {@link FallbackPolicy#fallback(String)}.
     */
    Guide.Result run() {
        // 本轮可变状态：历史、目标、操作阶段、步数/工具预算、终态等都在这里。
        // Mutable turn state: history, goal, operation phase, step/tool budgets and terminal state.
        var s = ctx.state;
        // calls 从 1 起算：路由已占第 1 步，所以 maxSteps=7 只剩 6 次模型决策。
        // calls starts at 1 because routing used step one; maxSteps=7 leaves six model decisions.
        String stop = "STEP_LIMIT"; // 默认退出原因，循环内可被超时/截止/库存异常覆盖 / Default exit reason, overridden by timeout, deadline or stock faults.
        // 两个闸门：决策次数预算 + 本轮剩余时间；任一耗尽都退出循环。
        // Two gates: decision budget and remaining turn time; either one exhausted exits the loop.
        while (s.calls < maxSteps && s.remaining() > 0) {
            s.calls++; // 先占一次决策预算，保证任何分支都不会无限调用模型 / Reserve one decision before calling the model so no branch can loop forever.
            long start = System.nanoTime(); // 模型调用起点，用于记录 modelMs / Model call start, used for the modelMs metric.
            ChatResponse response;
            try {
                response = ask(s);
            } catch (TimeoutException e) {
                // 模型超时：退出循环，交给收尾策略交付已有结果 / Model timeout: exit and let the wrap-up policy deliver what exists.
                stop = "MODEL_TIMEOUT";
                break;
            } catch (ResponseStatusException e) {
                // 模型服务不可用：本轮已有列表或报价就降级交付；否则把 503 原样上抛。
                // Model unavailable: degrade if a list or quote already exists; otherwise rethrow the 503.
                if (ctx.registry.lists.isEmpty() && ctx.registry.offers.isEmpty()) throw e;
                stop = "MODEL_UNAVAILABLE";
                break;
            }
            traceDecision(s, response, start);
            // 模型返回时可能已经耗尽时间：不再执行动作，直接按截止收尾。
            // Time may have run out while the model was thinking: skip execution and wrap up as DEADLINE.
            if (s.remaining() == 0) {
                stop = "DEADLINE";
                break;
            }
            // 取出模型这一步的回复与工具请求；正常应恰好一个，多工具仅在 COMPARE 阶段特殊放行。
            // Take the model reply and its tool requests; normally exactly one, with multi-tool allowed only under COMPARE.
            var message = response.aiMessage();
            var actions = message.toolExecutionRequests();
            if (invalidStep(s, actions)) {
                if (!correctInvalidStep(s, actions)) break;
                continue;
            }
            // 先把模型这步回复写入历史，随后每个工具结果各跟一条 ToolExecutionResultMessage。
            // Append the model reply first; each tool result follows as a ToolExecutionResultMessage.
            s.history.add(message);
            // 多工具只允许在 COMPARE 下并行核验互不依赖的候选；stock.parallel 会校验阶段、数量、候选和重复。
            // Multiple tools only as parallel independent stock checks under COMPARE; stock.parallel checks phase, count, candidates and duplicates.
            if (actions.size() > 1) {
                runBatch(s, actions);
                continue;
            }
            var outcome = executeAction(s, actions);
            if (outcome.delivered() != null) return outcome.delivered();
            if (outcome.stopReason() != null) stop = outcome.stopReason();
        }
        // 循环结束：把退出原因交给收尾策略——有报价先交报价，否则列表，最后降级。
        // Loop finished: hand the exit reason to the wrap-up policy — quotes first, then lists, then degrade.
        return fallback.fallback(stop);
    }

    /**
     * 向模型要一次决策：先算提问形态与能力集，再调用 brain。
     * Request one decision: compute the ask mode and capabilities, then call the brain.
     */
    private ChatResponse ask(TurnState s) throws TimeoutException {
        // 本轮是否可能改品牌授权：非“只看尺码”，且点名了品牌或上轮在等品牌答复。
        // Whether this turn may edit brand consent: not size-only, and a brand was named or consent is pending.
        boolean brandEdit =
                s.goal.filter().brandChoice() != BrandChoice.SIZE_ONLY
                        && (!s.goal.namedBrands().isEmpty()
                                || "BRAND_CONSENT".equals(s.goal.state().pending()));
        // 三份数据事实决定能力集：有候选才能报价，有展示列表才能选款，有结果才能收尾。
        // Three data facts decide capabilities: candidates to quote, a displayed list to select, results to finalize.
        boolean hasCandidates = !ctx.registry.candidates.isEmpty();
        boolean canSelect = !s.context.displayedSkus().isEmpty();
        boolean hasResult = !ctx.registry.offers.isEmpty() || !ctx.registry.lists.isEmpty();
        // remainingMs 预留 500ms 给校验、执行和收尾。
        // remainingMs reserves 500ms for validation, execution and wrap-up.
        return brain.next(
                s.history,
                Math.max(1, s.remaining() - 500),
                ShoppingBrain.AskMode.of(s.operation == null, brandEdit),
                ShoppingBrain.capabilities(hasCandidates, canSelect, hasResult));
    }

    /**
     * 记录本次决策的耗时、模型与 token；配置了单价时估算人民币成本。
     * Trace latency, model and tokens; estimate CNY cost when rates are configured.
     */
    private void traceDecision(TurnState s, ChatResponse response, long start) {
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
    }

    /**
     * 无效步判定：没有工具、超过三个、或 request id 为空/重复。
     * Invalid step: no tool, more than three, or a null/duplicate request id.
     */
    private boolean invalidStep(TurnState s, List<ToolExecutionRequest> actions) {
        return actions.isEmpty()
                || actions.size() > 3
                || actions.stream().anyMatch(r -> r.id() == null || !s.requests.add(r.id()));
    }

    /**
     * 第一次无效步写一条纠偏消息并继续；第二次返回 false，让循环收束。
     * Correct the first invalid step and continue; return false on the second to stop the loop.
     */
    private boolean correctInvalidStep(TurnState s, List<ToolExecutionRequest> actions) {
        if (!s.errors.add("INVALID_STEP")) return false;
        ctx.tracer.event(
                "executor",
                "rejected",
                Map.of("error", "INVALID_STEP", "actionCount", actions.size()));
        s.history.add(
                UserMessage.from(
                        "上一条未提供有效工具请求。请调用 SEARCH_PRODUCTS 查询，CHECK_STOCK 选款，或使用已有结果编号"
                                + " FINALIZE。"));
        return true;
    }

    /**
     * 并行批处理：只放行 COMPARE 下互不依赖的库存核验；不合法时逐条回错误结果。
     * Batch handling: only independent stock checks under COMPARE pass; otherwise every request gets an error result.
     */
    private void runBatch(TurnState s, List<ToolExecutionRequest> actions) {
        if (stock.parallel(actions)) return;
        for (var req : actions)
            s.history.add(
                    ToolExecutionResultMessage.from(
                            req, "{\"error\":\"BATCH_REQUIRES_DISTINCT_ISSUED_CANDIDATES\"}"));
    }

    /**
     * 执行单个动作：异常转成 observation，终态直接交付，库存暂不可读则记下原因继续。
     * Execute one action: exceptions become observations, terminal states deliver, unreadable
     * stock records the reason and keeps looping.
     */
    private ActionResult executeAction(TurnState s, List<ToolExecutionRequest> actions) {
        var req = actions.getFirst();
        Object observation;
        String stopReason = null;
        try {
            // 防御性前置条件：批量时只允许无依赖的库存/搜索动作。
            // Defensive precondition: batches may only contain independent stock/search actions.
            require(
                    actions.size() == 1
                            || Set.of("CHECK_STOCK", "SEARCH_PRODUCTS").contains(req.name()),
                    "DEPENDENT_ACTIONS");
            observation = dispatcher.execute(req);
        } catch (ShoppingGoal.Invalid ex) {
            // 参数或前置条件不合法：把错误和纠正提示回写模型，而不是让整轮失败。
            // Invalid arguments or preconditions: send the error and a correction hint back to the model instead of failing the turn.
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
            // 同一错误第二次出现：不再重试，直接按已有结果收尾/降级。
            // Second occurrence of the same error: stop retrying and fall back to existing results.
            if (!s.errors.add(ex.getMessage()))
                return ActionResult.deliver(fallback.fallback(ex.getMessage()));
        } catch (StoreStockMode.Paused ex) {
            // 门店库存被切到人工模式：暂停自动规划，返回人工提示。
            // Store stock switched to manual mode: pause automation and return the manual notice.
            return ActionResult.deliver(
                    fallback.stopped("stock_manual", StoreStockMode.MANUAL_MESSAGE));
        } catch (ResponseStatusException ex) {
            // 只有 503/504 才算“这次没读到库存”；其他服务端错误原样上抛。
            // Only 503/504 means stock was not read this time; other server faults are rethrown.
            if (ex.getStatusCode() != HttpStatus.SERVICE_UNAVAILABLE
                    && ex.getStatusCode() != HttpStatus.GATEWAY_TIMEOUT) throw ex;
            // 库存服务 503/504 表示“这次没读到”，必须作废旧报价，不能把上一轮价格当本轮结果。
            // A 503/504 means "not read this time"; old quotes must be invalidated, never reused.
            // Previously read availability must not be quoted after a failed recheck.
            ctx.registry.invalidateResults();
            ctx.registry.candidates.clear();
            observation = Map.of("status", "UNKNOWN", "instruction", "库存待核实");
            stopReason = "STOCK_UNKNOWN";
        }
        // 执行后门店可能刚被切到人工模式，此时立即暂停，避免继续自动决策。
        // The store may have switched to manual mode during execution: pause immediately.
        if (mode.isPaused(s.store.id()))
            return ActionResult.deliver(
                    fallback.stopped("stock_manual", StoreStockMode.MANUAL_MESSAGE));
        // 模型已经给出终态（澄清或最终结果），本轮立即结束。
        // The model reached a terminal state (clarify or final result); end the turn now.
        if (s.terminal != null)
            return ActionResult.deliver(fallback.delivered(s.terminal, "model", "COMPLETED"));
        // observation 编号只在这里推进；工具本身不写历史（并行核验是唯一例外）。
        // Observation ids advance only here; tools never append history (parallel stock is the only exception).
        String oid = "obs" + (++s.sequence);
        s.observations.add(oid);
        // 回写本轮观察：编号 + 操作阶段是否已确立 + 工具结果，供模型下一轮引用。
        // Write the observation back: id + whether the phase is established + result, for the next round.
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
        return stopReason == null ? ActionResult.CONTINUE : ActionResult.stop(stopReason);
    }

    /**
     * 单步执行的结果：直接交付、更新退出原因，或两者都没有（继续循环）。
     * Result of executing one action: deliver now, record a stop reason, or neither (keep looping).
     */
    private record ActionResult(Guide.Result delivered, String stopReason) {
        static final ActionResult CONTINUE = new ActionResult(null, null);

        static ActionResult deliver(Guide.Result result) {
            return new ActionResult(result, null);
        }

        static ActionResult stop(String reason) {
            return new ActionResult(null, reason);
        }
    }
}
