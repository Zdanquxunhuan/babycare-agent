package com.yu.babycare.agent;

import static com.yu.babycare.agent.ShoppingGoal.require;

import com.yu.babycare.agent.ShoppingBrain.*;

import dev.langchain4j.agent.tool.ToolExecutionRequest;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.*;

/**
 * 工具调度：校验模型请求，再交给具体工具执行 / Validate a model request, then hand it to a tool.
 *
 * <p>顺序固定：参数 schema → 字段白名单 → 首步证据 → 条件增量 → 操作切换 → 截止时间 →
 * 工具预算 → 缓存 → 真正执行。任何一步失败都抛 {@link ShoppingGoal.Invalid}，由主循环决定
 * 纠正还是收束。这是唯一做校验的地方，工具本身不再重复。
 * Fixed order: argument schema, field whitelist, first-step evidence, goal delta, operation
 * switch, deadline, tool budget, cache, then execution. Any failure throws
 * {@link ShoppingGoal.Invalid}; the loop decides whether to correct or stop. Validation lives here
 * and only here.
 */
final class ToolDispatcher {
    private final ToolContext ctx;
    private final SearchProductsTool search;
    private final CheckStockTool stock;
    private final QuoteCandidatesTool quote;
    private final FinalizeTool finalize;
    private final AskClarificationTool ask;
    private final int maxSteps;
    private final int maxTools;
    private final boolean selfCheck;

    ToolDispatcher(
            ToolContext ctx,
            SearchProductsTool search,
            CheckStockTool stock,
            QuoteCandidatesTool quote,
            FinalizeTool finalize,
            AskClarificationTool ask,
            int maxSteps,
            int maxTools,
            boolean selfCheck) {
        this.ctx = ctx;
        this.search = search;
        this.stock = stock;
        this.quote = quote;
        this.finalize = finalize;
        this.ask = ask;
        this.maxSteps = maxSteps;
        this.maxTools = maxTools;
        this.selfCheck = selfCheck;
    }

    Object execute(ToolExecutionRequest req) {
        var s = ctx.state;
        // 参数先做结构解析；非对象或解析失败统一按 INVALID_SCHEMA 处理。
        // Parse structurally first; non-objects and parse failures both become INVALID_SCHEMA.
        var args = arguments(ctx.json, req);
        require(args != null && args.isObject(), "INVALID_ARGUMENTS");
        Step step;
        Action action;
        try {
            step = ctx.json.treeToValue(args, Step.class);
            action = Action.valueOf(req.name());
        } catch (RuntimeException e) {
            throw new ShoppingGoal.Invalid("INVALID_SCHEMA");
        }
        // 字段白名单：不同动作只允许携带自己声明的参数，防止模型塞入未定义字段。
        // Field whitelist: each action may only carry its declared arguments.
        var fields = new HashSet<>(Set.of("working", "operation", "evidence", "change"));
        fields.addAll(
                switch (action) {
                    case QUOTE_CANDIDATES -> Set.of("baskets");
                    case FINALIZE -> Set.of("results");
                    case ASK_CLARIFICATION -> Set.of("reason");
                    case CHECK_STOCK -> Set.of("phrase", "candidate");
                    default -> Set.of();
                });
        require(fields.containsAll(args.propertyNames()), "UNKNOWN_ARGUMENT");
        // operation 可省略：省略表示沿用上一步，模型不必每步重复声明阶段。
        // operation may be omitted to inherit the previous step, so the phase need not be repeated.
        var proposed = step.operation() == null ? s.operation : step.operation();
        require(proposed != null, "MISSING_OPERATION");
        // 首步证据必须是原话子串：授权、预算和品牌都只能来自顾客原话。
        // First-step evidence must be a literal substring: consent, budget and brands may only come from the raw question.
        if (s.operation == null) {
            // CHECK_STOCK 允许用 phrase 作首步证据：顾客说“第二款”本身就是指代证据。
            // CHECK_STOCK may cite phrase: "the second one" is itself the customer's evidence.
            require(
                    ShoppingGoal.cited(s.question, step.evidence())
                            || (action == Action.CHECK_STOCK
                                    && ShoppingGoal.cited(s.question, step.phrase())),
                    "INVALID_EVIDENCE");
            s.goal = s.goal.edit(step.change(), s.question);
            s.acceptedEdit = step.change();
        } else {
            require(
                    step.change() == null || step.change().equals(s.acceptedEdit),
                    "DELTA_ALREADY_APPLIED");
            if (proposed != s.operation)
                require(
                        step.working() != null
                                && s.observations.contains(step.working().observation()),
                        "MISSING_OBSERVATION");
        }
        // 校验全部通过后才提交阶段切换，失败请求不能改变本轮状态。
        // Commit the phase only after validation; a rejected request must not mutate turn state.
        s.operation = proposed;
        require(s.remaining() > 0, "DEADLINE");
        var details = new LinkedHashMap<String, Object>();
        details.put("action", action);
        details.put("request", req.id());
        details.put("basedOn", step.working() == null ? null : step.working().observation());
        details.put(
                "evidenceOffset",
                step.evidence() == null ? null : s.question.indexOf(step.evidence()));
        details.put("evidenceLength", step.evidence() == null ? 0 : step.evidence().length());
        details.put("goal", s.goal.filter());
        details.put("constraints", s.goal.state());
        if (action == Action.QUOTE_CANDIDATES && step.baskets() != null) {
            // Only serialize handles we issued. Rejected model strings do not enter the log.
            var proposedBaskets = new ArrayList<List<Map<String, Object>>>();
            for (var b : step.baskets()) {
                if (b == null || b.lines() == null) continue;
                proposedBaskets.add(
                        b.lines().stream()
                                .filter(l -> l != null && ctx.registry.candidates.containsKey(l.candidate()))
                                .map(
                                        l ->
                                                Map.<String, Object>of(
                                                        "candidate",
                                                        l.candidate(),
                                                        "packs",
                                                        l.packs()))
                                .toList());
            }
            details.put("baskets", proposedBaskets);
        }
        if (step.results() != null)
            details.put(
                    "results",
                    step.results().stream()
                            .filter(ref -> ctx.registry.offers.containsKey(ref) || ctx.registry.lists.containsKey(ref))
                            .toList());
        ctx.tracer.event("model", "action", details);
        long start = System.nanoTime();
        Object result;
        // ASK / FINALIZE 是终态动作，不扣工具预算；只有查询类动作扣预算。
        // ASK and FINALIZE are terminal and consume no tool budget; only lookup actions do.
        if (action == Action.ASK_CLARIFICATION) {
            ask.execute(step.reason());
            result = "ASK";
        } else if (action == Action.FINALIZE) {
            var checked = finalize.execute(step.results());
            // 可选自检：先让模型复核硬条件和已核验报价，再允许 FINALIZE，降低“模型自说自话完成”的风险。
            // Optional self-check: make the model review hard constraints and verified quotes before FINALIZE.
            if (selfCheck && !s.reviewed && s.calls < maxSteps && s.remaining() > 0) {
                s.reviewed = true;
                result =
                        Map.of(
                                "status",
                                "REVIEW",
                                "results",
                                step.results(),
                                "instruction",
                                "复核顾客硬条件和已核验报价；确认后用 FINALIZE 引用结果。");
            } else {
                s.terminal = checked;
                result = "FINALIZE";
            }
        } else {
            // 工具预算在真正执行前扣减；失败调用也占额度，防止模型无限重试。
            // The tool budget is charged before execution; failed calls also count, preventing infinite retries.
            require(++s.tools <= maxTools, "TOOL_LIMIT");
            String key =
                    ctx.json.writeValueAsString(
                            Arrays.asList(
                                    action,
                                    s.operation,
                                    step.baskets(),
                                    step.phrase(),
                                    step.candidate()));
            // 相同动作与参数直接复用本轮结果；CHECK_STOCK 例外，因为库存必须每次重读。
            // Reuse results for identical actions and arguments; CHECK_STOCK is excluded because stock must be re-read.
            if (action != Action.CHECK_STOCK && ctx.registry.cache.containsKey(key))
                return ctx.registry.cache.get(key);
            result =
                    switch (action) {
                        case SEARCH_PRODUCTS -> search.execute();
                        case CHECK_STOCK -> stock.execute(args);
                        case QUOTE_CANDIDATES -> quote.execute(step.baskets());
                        default -> throw new ShoppingGoal.Invalid("INVALID_ACTION");
                    };
            if (action != Action.CHECK_STOCK) ctx.registry.cache.put(key, result);
        }
        s.visibleTrace.add("模型动作 · " + action);
        // 这里的 observation 是“即将生成”的编号，所以用 sequence+1；真正入历史在 Job 里。
        // This is the upcoming observation id (sequence+1); the Job appends it to history.
        ctx.tracer.event(
                "executor",
                "validated",
                Map.of(
                        "action",
                        action,
                        "request",
                        req.id(),
                        "toolMs",
                        s.elapsed(start),
                        "observation",
                        "obs" + (s.sequence + 1),
                        "result",
                        result));
        return result;
    }

    /**
     * 把错误码翻译成给模型的下一步指令 / Translate an error code into the model's next instruction.
     *
     * <p>只给“怎么改”，不重复解释规则；未知错误给通用兜底。
     * It only says how to correct, not why; unknown errors get a generic instruction.
     */
    /**
     * 解析工具参数 JSON / Parse the tool arguments JSON.
     *
     * <p>只用做“形状”校验：必须是一个 JSON 对象，否则返回 {@code null}；内容合法性交给各动作分支持续判断。
     * Only validates shape: it must be a JSON object, else {@code null}; content validity is decided
     * by each action branch.
     *
     * @param json    序列化器 / serializer
     * @param request 工具请求 / the tool request
     * @return 参数对象或 {@code null} / the argument object or {@code null}
     */
    static JsonNode arguments(ObjectMapper json, ToolExecutionRequest request) {
        try {
            var node = json.readTree(request.arguments());
            return node != null && node.isObject() ? node : null;
        } catch (RuntimeException invalid) {
            // 非 JSON 或解析失败统一当作无参数。 / Non-JSON or parse failure is treated as no arguments.
            return null;
        }
    }

    String correction(String error) {
        return switch (error) {
            case "INVALID_EVIDENCE", "INVALID_CONSENT_EVIDENCE" ->
                    "evidence 逐字复制本轮原话。未改变的条件省略 change。";
            case "MINIMUM_NEEDS_RETENTION_EVIDENCE", "INVALID_BRAND_MINIMUM" ->
                    "仅明确要求最低包数才填 minimumBrand 与 minimumPacks；其余槽位仍可独立提出。";
            case "DELTA_ALREADY_APPLIED" -> "条件已确认，直接选下一工具，省略 change。";
            case "NO_RESOLVABLE_ITEM" -> "尺码或重新筛选应改 REFINE_LIST；单款不明确才问所指序号。";
            case "MISSING_OBSERVATION" -> "转换操作时 working.observation 填本条 observation 编号。";
            case "INVALID_CANDIDATE" -> "候选引用须取本轮 candidates 中的键；指代已展示款请用 phrase 原话。";
            default -> "依据原话和观察校正操作或参数。";
        };
    }
}
