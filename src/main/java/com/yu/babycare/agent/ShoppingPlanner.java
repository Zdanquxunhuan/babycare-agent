package com.yu.babycare.agent;

import static com.yu.babycare.agent.ShoppingGoal.require;

import com.yu.babycare.agent.LanguageModel.*;
import com.yu.babycare.agent.ShoppingBrain.*;
import com.yu.babycare.auth.StoreSecurity.Store;
import com.yu.babycare.catalog.*;
import com.yu.babycare.catalog.Catalog.*;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.*;
import dev.langchain4j.model.chat.response.ChatResponse;

import org.slf4j.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 按门店启用的商品导购规划器 / Store-scoped product shopping planner.
 *
 * <p>把一轮顾客原话变成“模型选动作 + 执行器查事实”的受控循环。模型只决定下一步调用哪个工具；
 * 商品、库存、价格与结果编号始终由本店目录和执行器产出，模型只能引用。只处理
 * PRODUCT / PRODUCT_POLICY / COMPARE / MIXED_BASKET / CONTINUE_BASKET，其余意图仍由
 * {@link Guide} 的其他分支处理。
 * Turns one customer utterance into a bounded loop where the model picks the next action and the
 * executor reads the facts. The model never owns products, stock, prices or result handles; it may
 * only reference what the executor issued. Handles only PRODUCT / PRODUCT_POLICY / COMPARE /
 * MIXED_BASKET / CONTINUE_BASKET; other intents stay on {@link Guide}'s other branches.
 *
 * <p>硬约束 / Hard invariants:
 * <ul>
 *   <li>授权与金额只能来自原话：首步 evidence 必须是原话子串。
 *       Consent and amounts may only come from the raw question: first-step evidence must be a
 *       literal substring.</li>
 *   <li>结果编号由服务端签发，模型引用不存在的编号会被拒绝。
 *       Result handles are server-issued; referencing an unknown handle is rejected.</li>
 *   <li>库存核验失败即作废本轮旧报价，绝不沿用上一轮价格。
 *       A failed stock recheck invalidates this turn's old quotes; stale prices are never reused.</li>
 *   <li>模型调用、工具次数与总耗时都有硬上限，超限后由执行器收束。
 *       Model calls, tool executions and total time are capped; the executor wraps up on overflow.</li>
 * </ul>
 */
@Component
class ShoppingPlanner {
    /** 结构化追踪日志；可用 babycare.planner.trace 关闭 / structured trace logger, disabled via babycare.planner.trace. */
    private static final Logger log = LoggerFactory.getLogger(ShoppingPlanner.class);
    /** 模型决策客户端：只负责返回下一个工具调用 / model client that only returns the next tool call. */
    private final ShoppingBrain brain;
    /** 本店商品目录；所有查询、库存与报价都以登录门店为边界 / store catalog; every lookup is scoped to the signed-in store. */
    private final Catalog catalog;
    /** 购物篮核价：重读库存、算优惠、判预算与换牌可行性 / basket quoting: re-reads stock, applies promotions, checks budget and brand consent. */
    private final ShoppingQuotes quotes;
    /** 复用同款多包核验流程，保证规划器与旧路径的价格口径一致 / reuses the same-SKU purchase verification so pricing matches the legacy path. */
    private final PurchasePlanner purchases;
    /** 门店库存采集状态；暂停时直接转人工 / per-store stock collection state; paused stores fall back to manual POS checks. */
    private final StoreStockMode mode;
    /** 历史消息、工具结果与追踪事件的 JSON 序列化 / JSON serialization for history, tool results and trace events. */
    private final ObjectMapper json;
    /** 允许启用规划器的门店白名单；空集合表示全部关闭 / stores allowed to use the planner; empty means disabled everywhere. */
    private final Set<String> stores;
    /** 一轮最多决策步数、最多工具执行次数 / max decision steps and tool executions per turn. */
    private final int maxSteps, maxTools;
    /** 整轮共享的截止时间，含一级分流 / whole-turn deadline shared with intent routing. */
    private final Duration timeout;
    /** 是否输出结构化追踪；是否要求 FINALIZE 前自检 / whether to emit structured trace; whether to require a FINALIZE self-check. */
    private final boolean trace, selfCheck;
    /** 可选的人民币单价（每百万 token），用于估算本轮模型费用 / optional CNY per million tokens for cost estimates. */
    private final java.math.BigDecimal inputRate, outputRate;
    /** 价目版本号；为空时只记录 token 不估算金额 / price version; blank means tokens are recorded without a cost estimate. */
    private final String priceVersion;

    /**
     * 构造器：把配置项一次性固化，避免运行期反复读取 / constructor: freeze configuration once instead of re-reading it per turn.
     *
     * @param brain        模型决策客户端 / model decision client
     * @param catalog      本店商品目录 / store catalog
     * @param quotes       购物篮核价器 / basket quote engine
     * @param purchases    同款多包核价流程 / same-SKU purchase verification
     * @param mode         门店库存采集状态 / per-store stock collection state
     * @param json         JSON 编解码 / JSON codec
     * @param stores       启用规划器的门店白名单 / stores allowed to use the planner
     * @param maxSteps     一轮最多决策步数（含已用的一步分流）/ max decision steps per turn, including routing
     * @param maxTools     一轮最多工具执行次数 / max tool executions per turn
     * @param timeout      整轮截止时间 / whole-turn deadline
     * @param trace        是否输出 shoppingPlanner 结构化日志 / whether to emit shoppingPlanner trace logs
     * @param selfCheck    是否在 FINALIZE 前插入一次复核 / whether to insert one review before FINALIZE
     * @param inputRate    输入 token 单价 / input token rate
     * @param outputRate   输出 token 单价 / output token rate
     * @param priceVersion 价目版本 / price version
     */
    ShoppingPlanner(
            ShoppingBrain brain,
            Catalog catalog,
            ShoppingQuotes quotes,
            PurchasePlanner purchases,
            StoreStockMode mode,
            ObjectMapper json,
            @Value("${babycare.planner.stores:}") Set<String> stores,
            @Value("${babycare.planner.max-steps:4}") int maxSteps,
            @Value("${babycare.planner.max-tools:6}") int maxTools,
            @Value("${babycare.planner.timeout:30s}") Duration timeout,
            @Value("${babycare.planner.trace:true}") boolean trace,
            @Value("${babycare.planner.self-check:false}") boolean selfCheck,
            @Value("${babycare.planner.input-cny-per-million:#{null}}")
                    java.math.BigDecimal inputRate,
            @Value("${babycare.planner.output-cny-per-million:#{null}}")
                    java.math.BigDecimal outputRate,
            @Value("${babycare.planner.price-version:}") String priceVersion) {
        this.brain = brain;
        this.catalog = catalog;
        this.quotes = quotes;
        this.purchases = purchases;
        this.mode = mode;
        this.json = json;
        this.stores = Set.copyOf(stores);
        this.maxSteps = maxSteps;
        this.maxTools = maxTools;
        this.timeout = timeout;
        this.trace = trace;
        this.selfCheck = selfCheck;
        this.inputRate = inputRate;
        this.outputRate = outputRate;
        this.priceVersion = priceVersion;
    }

    /**
     * 该门店是否启用本规划器 / Whether this store uses the planner.
     *
     * <p>只有白名单内的门店才会走模型工具循环；其他门店仍走确定性的旧路径。
     * Only whitelisted stores enter the model tool loop; other stores keep the deterministic legacy path.
     */
    boolean enabled(Store store) {
        return stores.contains(store.id());
    }

    /**
     * 该计划是否适合交给规划器 / Whether this plan is eligible for the planner.
     *
     * <p>三个条件同时满足才接管：门店已启用、路由没有缺失槽位、意图属于商品/比较/混搭/续办。
     * 缺一不可，避免把知识问答、风险或尺码推荐误送进工具循环。
     * All three must hold: the store is enabled, routing has no missing slot, and the intent is a
     * product/comparison/basket one. This keeps knowledge, risk and size-recommendation intents out.
     */
    boolean supports(Store store, Plan plan) {
        return enabled(store)
                && plan.missingField() == null
                && switch (plan.intent()) {
                    case PRODUCT, PRODUCT_POLICY, COMPARE, MIXED_BASKET, CONTINUE_BASKET -> true;
                    default -> false;
                };
    }

    /**
     * 生成本轮截止时间 / Create this turn's deadline.
     *
     * <p>从收到请求开始计时，后续每次模型调用和工具执行都只拿剩余时间，不能各自续期。
     * Timing starts when the request arrives; every later model call and tool execution only gets
     * the remaining time and may not extend it.
     */
    long deadline() {
        return System.nanoTime() + timeout.toNanos();
    }

    /**
     * 规划器入口：暂停检查 → 目标归约 → 启动一轮 Turn / Planner entry: pause check, goal reduction, then one Turn.
     *
     * <p>先把“暂停库存”和“条件不完整”两类情况挡在循环外；其余情况交给 {@link Turn} 执行。
     * 返回的 {@link Guide.Result} 会带上下一轮要继承的购物状态。
     * Paused stock and incomplete conditions are rejected before the loop; everything else runs in
     * {@link Turn}. The returned {@link Guide.Result} carries the shopping state for the next turn.
     */
    Guide.Result answer(String question, Store store, Context context, Plan plan, long deadline) {
        if (mode.isPaused(store.id()))
            return new Guide.Result(
                    context.conditions(),
                    Guide.Reply.message("stock_manual", StoreStockMode.MANUAL_MESSAGE),
                    true);
        ShoppingGoal goal;
        try {
            goal =
                    ShoppingGoal.from(
                            question, context, plan, catalog.mentionedBrands(store, question));
        } catch (ShoppingGoal.Invalid invalid) {
            return new Guide.Result(
                    context.conditions(), Guide.Reply.message("clarify", "请确认购买包数和预算口径。"), true);
        }
        return new Turn(question, store, context, plan, goal, deadline).run();
    }

    /**
     * 一轮对话的执行上下文 / Execution context of one turn.
     *
     * <p>把本轮所有可变状态收在一个对象里：历史消息、候选、已签发结果、缓存、错误集合和预算计数。
     * 这些状态只活一轮；跨轮只把顾客约束写回 {@link ShoppingState}。
     * Holds every mutable value of one turn: history, candidates, issued results, cache, error sets
     * and budget counters. These live for one turn only; across turns only customer constraints
     * survive in {@link ShoppingState}.
     */
    private class Turn {
        /** 本轮 id：优先复用 MDC 的 messageId，便于日志与评测关联 / turn id, preferring MDC messageId for log/eval correlation. */
        final String question,
                id =
                        Optional.ofNullable(MDC.get("messageId"))
                                .orElseGet(() -> UUID.randomUUID().toString());
        /** 登录门店；所有数据访问都限定在这里 / signed-in store; every data access is scoped to it. */
        final Store store;
        /** 上轮条件、待答问题与展示顺序 / previous conditions, pending question and display order. */
        final Context context;
        /** 本轮点名但尚未消歧的品牌 / brands named this turn but not yet resolved. */
        final Set<String> unresolved;
        /** 是否属于篮子/混搭请求 / whether this is a basket or mixed-purchase request. */
        final boolean basketRequest;
        /** 是否是单款普通查询 / whether this is a plain single-product query. */
        final boolean basicProduct;
        /** 把“它/第2款/这款”解析成 SKU 的引用器 / resolver for "it / the 2nd / this one" references. */
        final GuideOperationLoop.DisplayReference reference;
        /** 发给模型的消息历史；工具结果也追加在这里 / message history sent to the model; tool results are appended too. */
        final List<ChatMessage> history = new ArrayList<>();
        /** 本轮候选：服务端签发的引用 → 本轮读到的报价快照 / server-issued handle → offer snapshot read this turn. */
        final Map<String, Offer> candidates = new LinkedHashMap<>();
        /** 已签发的列表结果编号 → 可直接展示的结果 / issued list handle → presentable result. */
        final Map<String, Guide.Result> lists = new LinkedHashMap<>();
        /** 报价编号 → 该篮子包含的 SKU 与包数，用于按 SKU 精确作废 / quote handle → SKUs and packs for precise invalidation. */
        final Map<String, Map<String, Integer>> compositions = new LinkedHashMap<>();
        /** 本轮最终选中的篮子，跨轮只保留结构，不保留价格 / baskets selected this turn; only structure survives, not prices. */
        List<Map<String, Integer>> selectedBaskets = List.of();
        /** 已签发的报价编号 → 核价结果 / issued quote handle → pricing result. */
        final Map<String, ShoppingQuotes.Quoted> offers = new LinkedHashMap<>();
        /** 同参数工具结果缓存，避免模型重复同一查询 / cache of tool results for identical arguments. */
        final Map<String, Object> cache = new HashMap<>();
        /** 已发布观察、已用 request id、已出现错误；三者共同防重复 / published observations, used request ids and seen errors; together they block repeats. */
        final Set<String> observations = new HashSet<>(),
                requests = new HashSet<>(),
                errors = new HashSet<>();
        /** 给前端看的步骤追踪 / step trace shown to the UI. */
        final List<String> visibleTrace = new ArrayList<>();
        /** 整轮截止时间 / whole-turn deadline. */
        final long deadline;
        /** 本轮归约后的目标；首步可能被模型的授权增量修改 / this turn's goal; the first step may edit it. */
        ShoppingGoal goal;
        /** 当前操作阶段 / current operation phase. */
        Operation operation;
        /** 首步接受的授权增量；后续步骤不得重复应用 / consent delta accepted on the first step; later steps must not reapply it. */
        BrandEdit acceptedEdit;
        /** 一旦非空，本轮立即以它为最终回复 / once non-null, the turn ends with this result. */
        Guide.Result terminal;
        /** 本轮最后一次追问原因 / the reason of the last clarification. */
        String pending;
        /** 自检是否已经执行过 / whether the optional self-check already ran. */
        boolean reviewed;
        /** 已用决策步、已用工具、观察序号、结果序号 / used decision steps, used tools, observation counter and result counter. */
        int calls = 1, tools, sequence, resultNumber;

        /**
         * 组装本轮初始上下文 / Build the initial turn context.
         *
         * <p>这里确定三件事：是不是篮子请求、是不是普通单款、还有哪些品牌没有消歧；
         * 同时把系统提示、顾客原话、路由计划、上轮追问和上轮展示顺序压成首条用户消息。
         * Three decisions happen here: whether this is a basket request, whether it is a basic
         * single product, and which named brands are still unresolved. It also packs the system
         * prompt, raw question, routing plan, previous question and previous display order into the
         * first user message.
         */
        Turn(
                String question,
                Store store,
                Context context,
                Plan plan,
                ShoppingGoal goal,
                long deadline) {
            this.question = question;
            this.store = store;
            this.context = context;
            this.goal = goal;
            this.deadline = deadline;
            basketRequest =
                    plan.intent() == Intent.MIXED_BASKET
                            || plan.intent() == Intent.CONTINUE_BASKET
                            || goal.namedComparison()
                            || (context.shopping() != null
                                    && !context.shopping().previousBaskets().isEmpty()
                                    && (question.contains("混")
                                            || question.contains("买法")
                                            || plan.basket() != null));
            basicProduct =
                    (plan.intent() == Intent.PRODUCT || plan.intent() == Intent.PRODUCT_POLICY)
                            && plan.basket() == null
                            && !basketRequest;
            unresolved = new LinkedHashSet<>(goal.namedBrands());
            unresolved.removeAll(goal.filter().brands());
            unresolved.removeAll(goal.filter().excluded());
            if (plan.allow() != null) unresolved.removeAll(plan.allow());
            if (plan.basket() != null) unresolved.remove(plan.basket().otherBrand());
            var displayed = catalog.displayedProducts(store, context.displayedSkus());
            reference = new GuideOperationLoop.DisplayReference(question, displayed, context, plan);
            history.add(SystemMessage.from(ShoppingBrain.INSTRUCTIONS));
            history.add(
                    UserMessage.from(
                            json.writeValueAsString(
                                    Map.of(
                                            "原话",
                                            question,
                                            "本轮目标",
                                            goal.filter(),
                                            "约束",
                                            goal.state(),
                                            "解析建议",
                                            plan,
                                            "上轮追问",
                                            Objects.toString(context.pendingQuestion(), ""),
                                            "上轮展示顺序",
                                            context.displayedSkus(),
                                            "展示商品",
                                            displayed))));
        }

        /**
         * 主循环：模型选动作 → 校验 → 执行 → 把观察结果写回历史 / Main loop: model picks, executor validates and runs, observation goes back to history.
         *
         * <p>循环最多 maxSteps-1 次；任何一次模型超时、库存故障或工具预算耗尽都会让循环退出，
         * 由 {@link #fallback(String)} 决定是交付已有结果还是给出降级话术。
         * Runs at most maxSteps-1 rounds. A model timeout, stock fault or exhausted tool budget
         * exits the loop; {@link #fallback(String)} then either delivers existing results or a
         * degraded message.
         */
        Guide.Result run() {
            // stop 记录收束原因，最终交给 fallback 决定怎么收尾 / stop records why the loop ended; fallback decides how to wrap up.
            String stop = "STEP_LIMIT";
            while (calls < maxSteps && remaining() > 0) {
                calls++;
                long start = System.nanoTime();
                ChatResponse response;
                try {
                    response =
                            brain.next(
                                    history,
                                    Math.max(1, remaining() - 500),
                                    operation == null,
                                    goal.filter().brandChoice() != BrandChoice.SIZE_ONLY
                                            && (!goal.namedBrands().isEmpty()
                                                    || "BRAND_CONSENT"
                                                            .equals(goal.state().pending())),
                                    !candidates.isEmpty(),
                                    !context.displayedSkus().isEmpty(),
                                    !offers.isEmpty() || !lists.isEmpty());
                } catch (TimeoutException e) {
                    stop = "MODEL_TIMEOUT";
                    break;
                } catch (ResponseStatusException e) {
                    if (lists.isEmpty() && offers.isEmpty()) throw e;
                    stop = "MODEL_UNAVAILABLE";
                    break;
                }
                var usage = response.tokenUsage();
                var metrics = new LinkedHashMap<String, Object>();
                metrics.put("modelMs", elapsed(start));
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
                                    .multiply(java.math.BigDecimal.valueOf(usage.inputTokenCount()))
                                    .add(
                                            outputRate.multiply(
                                                    java.math.BigDecimal.valueOf(
                                                            usage.outputTokenCount())))
                                    .movePointLeft(6));
                    metrics.put("priceVersion", priceVersion);
                }
                event("model", "decision", metrics);
                if (remaining() == 0) {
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
                                .anyMatch(r -> r.id() == null || !requests.add(r.id()))) {
                    if (!errors.add("INVALID_STEP")) break;
                    event(
                            "executor",
                            "rejected",
                            Map.of("error", "INVALID_STEP", "actionCount", actions.size()));
                    history.add(
                            UserMessage.from(
                                    "上一条未提供有效工具请求。请调用 SEARCH_PRODUCTS 查询，CHECK_STOCK 选款，或使用已有结果编号"
                                            + " FINALIZE。"));
                    continue;
                }
                history.add(message);
                // 多工具只允许在 COMPARE 下并行核验互不依赖的候选；其余情况整批拒绝。
                // Multiple tools are only allowed as parallel independent stock checks under COMPARE; otherwise the batch is rejected.
                if (actions.size() > 1) {
                    if (!parallelStock(actions)) {
                        for (var req : actions)
                            history.add(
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
                        observation = execute(req);
                    } catch (ShoppingGoal.Invalid ex) {
                        observation =
                                Map.of(
                                        "error",
                                        ex.getMessage(),
                                        "instruction",
                                        correction(ex.getMessage()));
                        event(
                                "executor",
                                "rejected",
                                Map.of("action", req.name(), "error", ex.getMessage()));
                        if (!errors.add(ex.getMessage())) return fallback(ex.getMessage());
                    } catch (StoreStockMode.Paused ex) {
                        return stopped("stock_manual", StoreStockMode.MANUAL_MESSAGE);
                    } catch (ResponseStatusException ex) {
                        if (ex.getStatusCode() != HttpStatus.SERVICE_UNAVAILABLE
                                && ex.getStatusCode() != HttpStatus.GATEWAY_TIMEOUT) throw ex;
                        // 库存服务 503/504 表示“这次没读到”，必须作废旧报价，不能把上一轮价格当本轮结果。
                        // A 503/504 means "not read this time"; old quotes must be invalidated, never reused.
                        // Previously read availability must not be quoted after a failed recheck.
                        invalidateResults();
                        candidates.clear();
                        observation = Map.of("status", "UNKNOWN", "instruction", "库存待核实");
                        stop = "STOCK_UNKNOWN";
                    }
                    if (mode.isPaused(store.id()))
                        return stopped("stock_manual", StoreStockMode.MANUAL_MESSAGE);
                    // 模型已经给出终态（澄清或最终结果），本轮立即结束。
                    // The model reached a terminal state (clarify or final result); end the turn now.
                    if (terminal != null) return delivered(terminal, "model", "COMPLETED");
                    String oid = "obs" + (++sequence);
                    observations.add(oid);
                    history.add(
                            ToolExecutionResultMessage.from(
                                    req,
                                    json.writeValueAsString(
                                            Map.of(
                                                    "observation",
                                                    oid,
                                                    "conditionsAccepted",
                                                    operation != null,
                                                    "result",
                                                    observation))));
                }
            }
            return fallback(stop);
        }

        /**
         * 并行核验互不依赖的候选库存 / Verify independent candidate stock in parallel.
         *
         * <p>只允许在 COMPARE 下、总工具次数不超预算、且每个引用都来自本轮候选时使用。
         * 每个引用先按 SKU 作废旧报价，再并发重读；只有拥有该 Turn 的线程写回观察，
         * 避免并发修改历史。超时或异常一律记为 UNKNOWN，不沿用旧库存。
         * Only under COMPARE, within the tool budget, and when every handle was issued this turn.
         * Each handle invalidates its SKU first, then all reads run concurrently; only the owning
         * thread publishes observations, avoiding concurrent history writes. Timeouts or faults
         * become UNKNOWN, never stale stock.
         */
        boolean parallelStock(List<ToolExecutionRequest> actions) {
            if (operation != Operation.COMPARE || tools + actions.size() > maxTools) return false;
            var refs = new ArrayList<String>();
            for (var req : actions) {
                var args = GuideOperationLoop.arguments(json, req);
                if (!"CHECK_STOCK".equals(req.name())
                        || args == null
                        || !args.propertyNames().equals(Set.of("candidate"))) return false;
                String ref = args.path("candidate").asString("");
                if (!candidates.containsKey(ref) || refs.contains(ref)) return false;
                refs.add(ref);
            }
            tools += actions.size();
            try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
                refs.forEach(ref -> invalidateStock(candidates.get(ref).sku()));
                var work =
                        refs.stream()
                                .<java.util.concurrent.Callable<List<Offer>>>map(
                                        ref -> {
                                            String sku = candidates.get(ref).sku();
                                            return () ->
                                                    catalog.check(
                                                            store, List.of(sku), true, remaining());
                                        })
                                .toList();
                var tasks = pool.invokeAll(work, remaining(), TimeUnit.MILLISECONDS);
                for (int i = 0; i < tasks.size(); i++) {
                    Object status;
                    try {
                        var rows = tasks.get(i).get();
                        status =
                                rows.isEmpty()
                                        ? Map.of("status", "UNKNOWN", "candidate", refs.get(i))
                                        : Map.of(
                                                "status",
                                                "OK",
                                                "candidate",
                                                refs.get(i),
                                                "stock",
                                                rows.getFirst().packs());
                    } catch (java.util.concurrent.ExecutionException
                            | java.util.concurrent.CancellationException ex) {
                        status = Map.of("status", "UNKNOWN", "candidate", refs.get(i));
                    }
                    String oid = "obs" + (++sequence);
                    observations.add(oid);
                    event(
                            "executor",
                            "parallel_stock",
                            Map.of("observation", oid, "result", status));
                    history.add(
                            ToolExecutionResultMessage.from(
                                    actions.get(i),
                                    json.writeValueAsString(
                                            Map.of(
                                                    "observation",
                                                    oid,
                                                    "conditionsAccepted",
                                                    true,
                                                    "result",
                                                    status))));
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "库存核验中断", ex);
            }
            return true;
        }

        /**
         * 把错误码翻译成给模型的下一步指令 / Translate an error code into the model's next instruction.
         *
         * <p>只给“怎么改”，不重复解释规则；未知错误给通用兜底。
         * It only says how to correct, not why; unknown errors get a generic instruction.
         */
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

        /** 距本轮截止还剩多少毫秒 / Milliseconds left before the turn deadline. */
        long remaining() {
            return GuideOperationLoop.remaining(deadline);
        }

        /** 从某个起点到现在的毫秒数 / Milliseconds elapsed since a start timestamp. */
        long elapsed(long start) {
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        }

        /**
         * 输出一条结构化追踪事件 / Emit one structured trace event.
         *
         * <p>只有开启 trace 才写日志；内容包含 turnId、stepId、actor、event 和 details，
         * 评测脚本按 messageId 关联这些事件。
         * Logs only when trace is on. Each event carries turnId, stepId, actor, event and details;
         * the eval scripts correlate them by messageId.
         */
        void event(String actor, String kind, Object details) {
            if (trace)
                log.info(
                        "shoppingPlanner={}",
                        json.writeValueAsString(
                                Map.of(
                                        "turnId",
                                        id,
                                        "stepId",
                                        calls,
                                        "actor",
                                        actor,
                                        "event",
                                        kind,
                                        "operation",
                                        Objects.toString(operation, ""),
                                        "details",
                                        details)));
        }

        /**
         * 校验并执行一个工具请求 / Validate and execute one tool request.
         *
         * <p>顺序是：参数 schema → 字段白名单 → 首步证据 → 条件增量 → 操作切换 → 截止时间 →
         * 工具预算 → 缓存 → 真正查目录/报价。任何一步失败都抛 {@link ShoppingGoal.Invalid}，
         * 由主循环决定纠正还是收束。
         * Order: argument schema, field whitelist, first-step evidence, goal delta, operation switch,
         * deadline, tool budget, cache, then the real catalog/quote call. Any failure throws
         * {@link ShoppingGoal.Invalid}; the loop decides whether to correct or stop.
         */
        Object execute(ToolExecutionRequest req) {
            var args = GuideOperationLoop.arguments(json, req);
            require(args != null && args.isObject(), "INVALID_ARGUMENTS");
            Step step;
            Action action;
            try {
                step = json.treeToValue(args, Step.class);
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
            var proposed = step.operation() == null ? operation : step.operation();
            require(proposed != null, "MISSING_OPERATION");
            // 首步证据必须是原话子串：授权、预算和品牌都只能来自顾客原话。
            // First-step evidence must be a literal substring: consent, budget and brands may only come from the raw question.
            if (operation == null) {
                require(
                        ShoppingGoal.cited(question, step.evidence())
                                || (action == Action.CHECK_STOCK
                                        && ShoppingGoal.cited(question, step.phrase())),
                        "INVALID_EVIDENCE");
                goal = goal.edit(step.change(), question);
                acceptedEdit = step.change();
            } else {
                require(
                        step.change() == null || step.change().equals(acceptedEdit),
                        "DELTA_ALREADY_APPLIED");
                if (proposed != operation)
                    require(
                            step.working() != null
                                    && observations.contains(step.working().observation()),
                            "MISSING_OBSERVATION");
            }
            operation = proposed;
            require(remaining() > 0, "DEADLINE");
            var details = new LinkedHashMap<String, Object>();
            details.put("action", action);
            details.put("request", req.id());
            details.put("basedOn", step.working() == null ? null : step.working().observation());
            details.put(
                    "evidenceOffset",
                    step.evidence() == null ? null : question.indexOf(step.evidence()));
            details.put("evidenceLength", step.evidence() == null ? 0 : step.evidence().length());
            details.put("goal", goal.filter());
            details.put("constraints", goal.state());
            if (action == Action.QUOTE_CANDIDATES && step.baskets() != null) {
                // Only serialize handles we issued. Rejected model strings do not enter the log.
                var proposedBaskets = new ArrayList<List<Map<String, Object>>>();
                for (var b : step.baskets()) {
                    if (b == null || b.lines() == null) continue;
                    proposedBaskets.add(
                            b.lines().stream()
                                    .filter(l -> l != null && candidates.containsKey(l.candidate()))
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
                                .filter(ref -> offers.containsKey(ref) || lists.containsKey(ref))
                                .toList());
            event("model", "action", details);
            long start = System.nanoTime();
            Object result;
            if (action == Action.ASK_CLARIFICATION) {
                clarify(step.reason());
                result = "ASK";
            } else if (action == Action.FINALIZE) {
                var checked = present(step.results());
                // 可选自检：先让模型复核硬条件和已核验报价，再允许 FINALIZE，降低“模型自说自话完成”的风险。
                // Optional self-check: make the model review hard constraints and verified quotes before FINALIZE.
                if (selfCheck && !reviewed && calls < maxSteps && remaining() > 0) {
                    reviewed = true;
                    result =
                            Map.of(
                                    "status",
                                    "REVIEW",
                                    "results",
                                    step.results(),
                                    "instruction",
                                    "复核顾客硬条件和已核验报价；确认后用 FINALIZE 引用结果。");
                } else {
                    terminal = checked;
                    result = "FINALIZE";
                }
            } else {
                // 工具预算在真正执行前扣减；失败调用也占额度，防止模型无限重试。
                // The tool budget is charged before execution; failed calls also count, preventing infinite retries.
                require(++tools <= maxTools, "TOOL_LIMIT");
                String key =
                        json.writeValueAsString(
                                Arrays.asList(
                                        action,
                                        operation,
                                        step.baskets(),
                                        step.phrase(),
                                        step.candidate()));
                // 相同动作与参数直接复用本轮结果；CHECK_STOCK 例外，因为库存必须每次重读。
                // Reuse results for identical actions and arguments; CHECK_STOCK is excluded because stock must be re-read.
                if (action != Action.CHECK_STOCK && cache.containsKey(key)) return cache.get(key);
                result =
                        switch (action) {
                            case SEARCH_PRODUCTS -> search();
                            case CHECK_STOCK -> select(args);
                            case QUOTE_CANDIDATES -> quote(step.baskets());
                            default -> throw new ShoppingGoal.Invalid("INVALID_ACTION");
                        };
                if (action != Action.CHECK_STOCK) cache.put(key, result);
            }
            visibleTrace.add("模型动作 · " + action);
            event(
                    "executor",
                    "validated",
                    Map.of(
                            "action",
                            action,
                            "request",
                            req.id(),
                            "toolMs",
                            elapsed(start),
                            "observation",
                            "obs" + (sequence + 1),
                            "result",
                            result));
            return result;
        }

        /**
         * 执行 SEARCH_PRODUCTS：把当前条件查成本店候选 / Run SEARCH_PRODUCTS: resolve current conditions to store candidates.
         *
         * <p>先检查品牌是否已消歧，再区分“刷新列表”和“比较候选”。列表结果可直接展示；
         * 比较候选只返回引用和库存，价格要到 QUOTE_CANDIDATES 才核。
         * First checks brand resolution, then distinguishes list refresh from comparison candidates.
         * Lists are presentable; comparison candidates only expose handles and stock, and pricing
         * waits for QUOTE_CANDIDATES.
         */
        Object search() {
            require(unresolved.isEmpty() || goal.namedComparison(), "UNRESOLVED_BRAND");
            require(
                    operation == Operation.REFINE_LIST || operation == Operation.COMPARE,
                    "INCOMPATIBLE_OPERATION");
            if (operation == Operation.REFINE_LIST) {
                require(!reference.explicitSingleRequest(), "ITEM_REFERENCE_REQUIRES_RESOLUTION");
                if (singleBrandSearch()) return originalListing();
                if (goal.state().minimumPacks() == 0
                        && (goal.filter().brandChoice() == null
                                || goal.filter().brandChoice() == BrandChoice.REQUIRE_ORIGINAL)
                        && !basketRequest) return listing(goal.filter().select(null));
            }
            var f = goal.candidates(true);
            var rows = catalog.check(store, catalog.search(store, f), true, remaining());
            var signed = new LinkedHashMap<String, Offer>();
            for (var row : rows) {
                String ref = id.substring(0, 8) + "-" + row.sku();
                signed.put(ref, row);
            }
            candidates.putAll(signed);
            var visible = new LinkedHashMap<String, Object>();
            signed.forEach(
                    (ref, row) ->
                            visible.put(
                                    ref,
                                    Map.of(
                                            "brand",
                                            row.brand(),
                                            "name",
                                            row.name(),
                                            "availablePacks",
                                            row.packs(),
                                            "unitPrice",
                                            row.price())));
            return Map.of(
                    "status",
                    rows.isEmpty() ? "EMPTY" : "OK",
                    "candidates",
                    visible,
                    "constraints",
                    goal.state(),
                    "scope",
                    goal.filter());
        }

        // 本轮重新读到库存后，上一份报价即使曾经成功也不再可信。
        // Once stock is re-read this turn, an earlier successful quote is no longer trustworthy.
        // A fresh read supersedes even a previously successful quote within this turn.
        void invalidateResults() {
            offers.clear();
            compositions.clear();
            lists.clear();
            cache.clear();
        }

        /**
         * 单个 SKU 的库存复读只作废包含它的篮子 / Re-reading one SKU invalidates only baskets containing it.
         *
         * <p>不相交的、已核验的篮子保持有效，避免一次单款复读误伤整轮结果。
         * Disjoint, already verified baskets stay valid, so one re-read does not wipe the whole turn.
         */
        void invalidateStock(String sku) {
            // 单个 SKU 的库存复读不能作废不相交、已经核验过的篮子。
            // An individual inventory read cannot invalidate a disjoint, already verified basket.
            compositions.entrySet().removeIf(entry -> entry.getValue().containsKey(sku));
            offers.keySet().retainAll(compositions.keySet());
            lists.clear();
            cache.clear();
        }

        /**
         * 是否属于“单品牌、条件齐全”的普通查询 / Whether this is a fully specified single-brand query.
         *
         * <p>只有品类、尺码、包数、品牌选择都齐全，且没有待确认预算、最低保留和混牌时，
         * 才允许走确定性的原品牌核验，避免把复杂请求误简化。
         * Only when category, size, packs and brand choice are all present, with no pending budget,
         * minimum retention or mix consent, may it take the deterministic original-brand path.
         */
        boolean singleBrandSearch() {
            var f = goal.filter();
            return basicProduct
                    && !f.brands().isEmpty()
                    && f.brandChoice() != null
                    && f.category() != null
                    && f.size() != null
                    && f.quantity() != null
                    && f.pendingBudget() == null
                    && goal.state().minimumPacks() == 0
                    && goal.state().mix() != ShoppingState.Consent.YES
                    && (f.brandChoice() != BrandChoice.ALLOW_ALTERNATIVE
                            || goal.state().substitute() == ShoppingState.Consent.YES);
        }

        /**
         * 按原品牌重新核验并登记一张列表 / Re-verify the original brand and register a list result.
         *
         * <p>如果只换了尺码，先追问尺码；否则复用同款多包核验流程，保证与旧路径价格口径一致。
         * If only the size is being changed, ask for it first; otherwise reuse the same-SKU purchase
         * verification so pricing matches the legacy path.
         */
        Object originalListing() {
            var filter = goal.filter().select(null);
            if (filter.brandChoice() == BrandChoice.SIZE_ONLY)
                return registerList(
                        filter, Guide.Reply.message("clarify", "想换成哪个尺码？我会保留原品牌重新查库存。"));
            var result = purchases.verifyOriginal(store, filter, deadline);
            return registerList(result.filter(), result.reply());
        }

        /**
         * 执行 CHECK_STOCK：按候选引用或列表序号核验一款 / Run CHECK_STOCK: verify one item by candidate handle or list ordinal.
         *
         * <p>两种模式互斥：COMPARE 下按 candidate 核验候选；SELECT_ITEM 下按 phrase 解析已展示列表。
         * 选中后旧结果全部作废，并检查最低保留品牌。
         * Two exclusive modes: under COMPARE verify a candidate handle; under SELECT_ITEM resolve a
         * phrase against the displayed list. Selection invalidates old results and checks the
         * minimum-retained brand.
         */
        Object select(tools.jackson.databind.JsonNode args) {
            if (args.has("candidate")) {
                var item = candidates.get(args.path("candidate").asString());
                require(operation == Operation.COMPARE && item != null, "INVALID_CANDIDATE");
                invalidateStock(item.sku());
                var rows = catalog.check(store, List.of(item.sku()), true, remaining());
                require(!rows.isEmpty(), "UNKNOWN");
                return Map.of(
                        "status",
                        "OK",
                        "stock",
                        rows.getFirst().packs(),
                        "candidate",
                        args.path("candidate").asString());
            }
            require(operation == Operation.SELECT_ITEM, "INCOMPATIBLE_OPERATION");
            String sku = reference.resolve(args);
            require(
                    sku != null && catalog.search(store, goal.filter().select(sku)).contains(sku),
                    "NO_RESOLVABLE_ITEM");
            var selected = catalog.listedProduct(store, sku).orElseThrow();
            require(
                    goal.state().minimumPacks() == 0
                            || selected.brand().equals(goal.state().minimumBrand()),
                    "BRAND_MINIMUM");
            invalidateResults();
            return listing(goal.filter().select(sku));
        }

        /**
         * 生成并登记一张可展示的列表 / Build and register a presentable list.
         *
         * <p>先校验预算口径、最低保留包数和包数是否存在，再决定走购买核验还是普通目录查询。
         * Checks budget semantics, minimum retention and quantity before choosing purchase
         * verification or a plain catalog query.
         */
        Object listing(Filter filter) {
            require(filter.pendingBudget() == null, "BUDGET_SCOPE");
            require(
                    goal.state().minimumPacks() == 0
                            || filter.quantity() != null
                                    && filter.quantity() >= goal.state().minimumPacks(),
                    "CONFLICTING_CONDITIONS");
            require(
                    filter.quantity() != null
                            || (filter.totalBudget() == null
                                    && !Boolean.TRUE.equals(filter.promotions())),
                    "MISSING_QUANTITY");
            Guide.Reply reply;
            if (filter.quantity() != null) reply = purchases.verify(store, filter, deadline);
            else {
                var rows = catalog.query(store, store.id(), filter, remaining());
                reply =
                        new Guide.Reply(
                                rows.isEmpty() ? "empty" : "products",
                                rows.isEmpty() ? "本店没有符合条件的商品。" : "本店核验结果如下。",
                                rows,
                                List.of());
            }
            return registerList(filter, reply);
        }

        /**
         * 给结果签发一个本轮编号 / Issue a turn-scoped result handle.
         *
         * <p>编号由服务端生成，模型只能引用；登记后模型即可用 FINALIZE 返回它。
         * Handles are server-issued and the model may only reference them; after registration the
         * model can FINALIZE with the handle.
         */
        Object registerList(Filter filter, Guide.Reply reply) {
            String ref = id.substring(0, 8) + "/L" + resultNumber++;
            lists.put(ref, new Guide.Result(filter, reply));
            return Map.of(
                    "resultId",
                    ref,
                    "status",
                    reply.type(),
                    "count",
                    reply.products().size(),
                    "summary",
                    reply.text(),
                    "instruction",
                    "这是已按当前条件核验并可展示的结果。若已满足请求，调用 FINALIZE，results 中引用 resultId。");
        }

        /**
         * 执行 QUOTE_CANDIDATES：核验模型提出的一到两个篮子 / Run QUOTE_CANDIDATES: verify one or two model-proposed baskets.
         *
         * <p>每个篮子先解析成 SKU/包数，再由 {@link ShoppingQuotes} 重读库存并计算价格；
         * 同时记录篮子组成，便于后续按 SKU 精确作废。
         * Each basket is resolved to SKUs and packs, then {@link ShoppingQuotes} re-reads stock and
         * prices it. The composition is recorded so later stock changes can invalidate precisely.
         */
        Object quote(List<Basket> baskets) {
            require(
                    operation == Operation.COMPARE || operation == Operation.SELECT_ITEM,
                    "INCOMPATIBLE_OPERATION");
            var checked = quotes.check(store, goal, baskets, candidates, deadline);
            var issued = new LinkedHashMap<String, ShoppingQuotes.Quoted>();
            for (int i = 0; i < checked.size(); i++) {
                var q = checked.get(i);
                String ref = id.substring(0, 8) + "/Q" + resultNumber++;
                var contents = new LinkedHashMap<String, Integer>();
                for (var line : baskets.get(i).lines())
                    contents.merge(
                            candidates.get(line.candidate()).sku(), line.packs(), Integer::sum);
                compositions.put(ref, contents);
                offers.put(ref, q);
                issued.put(ref, q);
            }
            return Map.of("quotes", issued);
        }

        /**
         * 执行 FINALIZE：把已签发的结果变成最终回复 / Run FINALIZE: turn issued handles into the final reply.
         *
         * <p>规则：一至两个不重复编号；单个列表直接返回；多个报价要求都已知，且可行方案排在前面。
         * 两个报价都带总额时，额外给出差额。
         * Rules: one or two unique handles; a single list is returned directly; multiple quotes must
         * all be known, with feasible ones first. When both have totals, show the difference.
         */
        Guide.Result present(List<String> ids) {
            require(
                    ids != null
                            && !ids.isEmpty()
                            && ids.size() <= 2
                            && new HashSet<>(ids).size() == ids.size(),
                    "INVALID_RESULTS");
            if (ids.size() == 1 && lists.containsKey(ids.getFirst()))
                return lists.get(ids.getFirst());
            var checked = ids.stream().map(offers::get).toList();
            require(checked.stream().allMatch(Objects::nonNull), "UNKNOWN_QUOTE");
            // 有可行方案时必须先展示可行的，避免模型把超预算/未授权方案排在最前。
            // When a feasible option exists it must come first, so the model cannot lead with an over-budget or unconsented plan.
            require(
                    checked.getFirst().eligible()
                            || offers.values().stream().noneMatch(ShoppingQuotes.Quoted::eligible),
                    "PRESENT_FEASIBLE_FIRST");
            selectedBaskets = ids.stream().map(compositions::get).toList();
            var lines = new ArrayList<String>();
            for (var q : checked) lines.add((q.eligible() ? "可选方案：" : "核验说明：") + q.description());
            if (checked.size() == 2 && checked.stream().allMatch(q -> q.total() != null))
                lines.add(
                        "两种买法相差 "
                                + checked.getFirst()
                                        .total()
                                        .subtract(checked.getLast().total())
                                        .abs()
                                        .toPlainString()
                                + " 元。");
            return new Guide.Result(
                    goal.filter(),
                    Guide.Reply.message("basket_comparison", String.join(" ", lines)));
        }

        /**
         * 执行 ASK_CLARIFICATION：把追问原因变成一句具体问题 / Run ASK_CLARIFICATION: turn a reason into one concrete question.
         *
         * <p>只允许预定义的追问原因，并且要求条件或展示列表相比上一轮确实变化，防止原地重复追问。
         * Only predefined reasons are allowed, and conditions or the displayed list must have changed
         * since the previous turn, preventing repeated identical questions.
         */
        void clarify(String reason) {
            var f = goal.filter();
            require(reason != null, "INVALID_CLARIFICATION");
            String prompt =
                    switch (reason) {
                        case "AMBIGUOUS_SELECTION" ->
                                operation == Operation.SELECT_ITEM
                                                && reference.ambiguous()
                                                && !context.displayedSkus().isEmpty()
                                        ? "请确认当前列表中的第几款，共 " + context.displayedSkus().size() + " 款。"
                                        : null;
                        case "BUDGET_SCOPE" ->
                                f.pendingBudget() != null ? "请确认这是整单预算还是每包上限？" : null;
                        case "UNRESOLVED_BRAND" ->
                                !unresolved.isEmpty()
                                        ? "请确认要查询还是排除品牌“" + String.join("、", unresolved) + "”？"
                                        : null;
                        case "MISSING_QUANTITY" -> f.quantity() == null ? "想买几包？" : null;
                        case "CONFLICTING_CONDITIONS" ->
                                f.quantity() != null && goal.state().minimumPacks() > f.quantity()
                                        ? "保留原品牌的最低包数超过了购买总包数，想调整哪项要求？"
                                        : null;
                        case "MISSING_SIZE" ->
                                f.size() == null
                                                && operation == Operation.COMPARE
                                                && lists.isEmpty()
                                        ? "需要什么尺码？"
                                        : null;
                        case "BRAND_CONSENT" ->
                                !reference.explicitSingleRequest()
                                                && (basketRequest || !candidates.isEmpty())
                                                && !f.brands().isEmpty()
                                                && (goal.state().mix()
                                                                == ShoppingState.Consent.UNKNOWN
                                                        || goal.state().substitute()
                                                                == ShoppingState.Consent.UNKNOWN)
                                        ? "可以整单换牌，还是保留一包原款与另一品牌混搭？"
                                        : null;
                        default -> null;
                    };
            require(prompt != null, "INVALID_CLARIFICATION");
            // 条件、列表都没变时不允许重复问同一个问题，否则会把整轮预算耗在追问上。
            // Conditions and list unchanged means the same question may not be asked again; otherwise the turn budget is wasted on clarification.
            require(
                    !reason.equals(goal.state().pending())
                            || !f.equals(context.conditions())
                            || !context.displayedSkus().equals(goal.state().pendingSkus()),
                    "NO_PROGRESS");
            pending = reason;
            terminal = new Guide.Result(f, Guide.Reply.message("clarify", prompt));
        }

        /**
         * 收束：优先交付已核验结果，其次尝试恢复列表，最后给降级话术 / Wrap up: deliver verified results first, then try to recover a list, and finally degrade.
         *
         * <p>这是所有失败路径的唯一出口：没有报价就退回列表，列表也恢复不了就明确告知未完成。
         * 库存未知时单独提示“待核实”，不借用旧价格。
         * The single exit of every failure path: fall back to a list when no quote exists, and tell
         * the guide plainly when even that fails. Unknown stock gets its own "pending" message,
         * never a stale price.
         */
        Guide.Result fallback(String why) {
            if (mode.isPaused(store.id()))
                return stopped("stock_manual", StoreStockMode.MANUAL_MESSAGE);
            if (!offers.isEmpty()) {
                var ids =
                        offers.entrySet().stream()
                                .sorted(Comparator.comparing(e -> !e.getValue().eligible()))
                                .limit(2)
                                .map(Map.Entry::getKey)
                                .toList();
                return delivered(present(ids), "executor", why);
            }
            if (!lists.isEmpty())
                return delivered(
                        lists.values().stream().reduce((a, b) -> b).orElseThrow(), "executor", why);
            if (!why.equals("STOCK_UNKNOWN") && canRecoverList()) {
                try {
                    var recovery = recoverList();
                    if (recovery != null) {
                        if (mode.isPaused(store.id()))
                            return stopped("stock_manual", StoreStockMode.MANUAL_MESSAGE);
                        return delivered(recovery, "executor", why);
                    }
                } catch (ShoppingGoal.Invalid ex) {
                    why = ex.getMessage();
                } catch (StoreStockMode.Paused ex) {
                    return stopped("stock_manual", StoreStockMode.MANUAL_MESSAGE);
                } catch (ResponseStatusException ex) {
                    if (ex.getStatusCode() != HttpStatus.SERVICE_UNAVAILABLE
                            && ex.getStatusCode() != HttpStatus.GATEWAY_TIMEOUT) throw ex;
                    why = "STOCK_UNKNOWN";
                }
            }
            return why.equals("STOCK_UNKNOWN")
                    ? stopped("stock_unavailable", "本轮库存待核实，请稍后重查。")
                    : delivered(
                            new Guide.Result(
                                    context.conditions(),
                                    Guide.Reply.message("planning_limit", "本轮商品核验未完成，请重试。"),
                                    true),
                            "executor",
                            why);
        }

        // 只允许恢复普通列表或能本地定位的已展示款；任何兜底都不能新造篮子、授予换牌权限或复用旧价。
        // Recovery is limited to an ordinary list or a locally resolvable displayed item; no fallback
        // may originate a basket, grant brand permission or reuse an old price.
        boolean canRecoverList() {
            return basicProduct
                    && unresolved.isEmpty()
                    && (goal.filter().brandChoice() == null || singleBrandSearch())
                    && goal.state().minimumPacks() == 0
                    && goal.state().previousBaskets().isEmpty()
                    && goal.filter().pendingBudget() == null
                    && tools < maxTools
                    && remaining() > 0
                    && errors.stream()
                            .noneMatch(e -> e.contains("CONSENT") || e.contains("MINIMUM"));
        }

        /**
         * 尝试用原话恢复一张普通列表 / Try to recover an ordinary list from the raw question.
         *
         * <p>先处理“第几款”的歧义，再尝试按原话定位；只有条件没变或明确指代时才继续，否则放弃恢复。
         * Handles ordinal ambiguity first, then resolves the phrase. It proceeds only when
         * conditions are unchanged or the reference is explicit; otherwise it gives up.
         */
        Guide.Result recoverList() {
            var f = goal.filter();
            if (reference.ambiguous() && !context.displayedSkus().isEmpty()) {
                if ("AMBIGUOUS_SELECTION".equals(goal.state().pending())
                        && f.equals(context.conditions())
                        && context.displayedSkus().equals(goal.state().pendingSkus())) return null;
                pending = "AMBIGUOUS_SELECTION";
                return new Guide.Result(
                        f,
                        Guide.Reply.message(
                                "clarify",
                                "请确认当前列表中的第几款，共 " + context.displayedSkus().size() + " 款。"));
            }
            String sku = reference.resolve(json.createObjectNode().put("phrase", question));
            if (sku == null && singleBrandSearch() && !reference.explicitSingleRequest()) {
                tools++;
                originalListing();
                return lists.values().iterator().next();
            }
            if (sku == null
                    && (reference.explicitSingleRequest() || f.equals(context.conditions())))
                return null;
            if (sku != null && !catalog.search(store, f.select(sku)).contains(sku)) return null;
            tools++;
            listing(f.select(sku));
            return lists.values().iterator().next();
        }

        /**
         * 构造一个“暂停/待核实”的终态 / Build a paused or pending terminal result.
         *
         * <p>这类回复保留上下文，方便库存恢复后继续同一任务。
         * These replies preserve context so the same task can resume after stock recovers.
         */
        Guide.Result stopped(String type, String message) {
            return delivered(
                    new Guide.Result(
                            context.conditions(), Guide.Reply.message(type, message), true),
                    "executor",
                    type);
        }

        /**
         * 交付最终结果，并把顾客约束写回下一轮 / Deliver the final result and persist customer constraints for the next turn.
         *
         * <p>这里统一补全可见追踪、计算本轮 memory，并清空价格/候选等易过期信息。
         * This fills in visible trace, computes the turn memory and drops expiring data such as
         * prices and candidate handles.
         */
        Guide.Result delivered(Guide.Result result, String actor, String why) {
            event(actor, "end", Map.of("reason", why, "calls", calls, "tools", tools));
            var r = result.reply();
            visibleTrace.addAll(r.trace());
            visibleTrace.add(("model".equals(actor) ? "模型呈现" : "执行器收束") + " · " + why + " · " + id);
            var reply =
                    new Guide.Reply(
                            r.type(),
                            r.text(),
                            r.products(),
                            r.citations(),
                            r.quantity(),
                            r.totals(),
                            List.copyOf(visibleTrace),
                            r.quotes(),
                            r.policyText(),
                            r.reviewDraft(),
                            r.basketQuote());
            var memory =
                    goal.state()
                            .end(
                                    Objects.toString(operation, ""),
                                    pending,
                                    context.displayedSkus(),
                                    selectedBaskets);
            return new Guide.Result(result.filter(), reply, result.preserveContext(), null, memory);
        }
    }
}
