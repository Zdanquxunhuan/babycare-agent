package com.yu.babycare.agent;

import com.yu.babycare.agent.LanguageModel.*;
import com.yu.babycare.auth.StoreSecurity.Store;
import com.yu.babycare.catalog.Catalog;
import com.yu.babycare.catalog.StoreStockMode;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.Set;

/**
 * 按门店启用的商品导购规划器 / Store-scoped product shopping planner.
 *
 * <p>门面只负责配置、准入与装配：模型选动作、执行器查事实的受控循环由
 * {@link ShoppingTurnJob} 执行；句柄、校验、工具和收束分别在 {@link HandleRegistry}、
 * {@link ToolDispatcher}、各工具与 {@link FallbackPolicy}。模型只能引用服务端签发的编号。
 * This facade owns configuration, eligibility and wiring only. The bounded "model picks, executor
 * reads" loop runs in {@link ShoppingTurnJob}; handles, validation, tools and wrap-up live in
 * {@link HandleRegistry}, {@link ToolDispatcher}, the tool classes and {@link FallbackPolicy}.
 * The model may only reference server-issued handles.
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
    private final ShoppingBrain brain;
    private final Catalog catalog;
    private final ShoppingQuotes quotes;
    private final PurchasePlanner purchases;
    private final StoreStockMode mode;
    private final ObjectMapper json;
    private final Set<String> stores;
    private final int maxSteps, maxTools;
    private final Duration timeout;
    private final boolean trace, selfCheck;
    private final java.math.BigDecimal inputRate, outputRate;
    private final String priceVersion;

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
     * 规划器入口：暂停检查 → 目标归约 → 启动一轮 Job / Planner entry: pause check, goal reduction,
     * then one {@link ShoppingTurnJob}.
     *
     * <p>先把“暂停库存”和“条件不完整”两类情况挡在循环外；其余情况装配本轮组件后交给
     * {@link ShoppingTurnJob#run()}。返回的 {@link Guide.Result} 会带上下一轮要继承的购物状态。
     * Paused stock and incomplete conditions are rejected before the loop; everything else is
     * wired and handed to {@link ShoppingTurnJob#run()}. The returned {@link Guide.Result} carries
     * the shopping state for the next turn.
     */
    Guide.Result answer(String question, Store store, Context context, Plan plan, long deadline) {
        // 暂停门店直接转人工：模型循环不能绕过库存盘点。
        // A paused store goes manual; the model loop must not bypass stock counting.
        if (mode.isPaused(store.id()))
            return new Guide.Result(
                    context.conditions(),
                    Guide.Reply.message("stock_manual", StoreStockMode.MANUAL_MESSAGE),
                    true);
        // 先把原话归约成目标；条件不完整就在这里追问，不进入工具循环。
        // Reduce the goal first; incomplete conditions are clarified before any tool runs.
        ShoppingGoal goal;
        try {
            goal =
                    ShoppingGoal.from(
                            question, context, plan, catalog.mentionedBrands(store, question));
        } catch (ShoppingGoal.Invalid invalid) {
            return new Guide.Result(
                    context.conditions(), Guide.Reply.message("clarify", "请确认购买包数和预算口径。"), true);
        }
        // 装配顺序固定：状态 → 句柄 → 上下文 → 共享服务 → 工具 → 调度器 → 兜底 → Job。
        // Fixed wiring order: state, handles, context, shared services, tools, dispatcher, fallback, job.
        var state = new TurnState(question, store, context, plan, goal, deadline, json, catalog);
        var registry = new HandleRegistry(state.id);
        var tracer = new TurnTracer(state, json, trace);
        var toolContext =
                new ToolContext(
                        state, registry, catalog, quotes, purchases, mode, tracer, json);
        var listing = new ListingService(toolContext);
        var search = new SearchProductsTool(toolContext, listing);
        var stock = new CheckStockTool(toolContext, listing, maxTools);
        var quote = new QuoteCandidatesTool(toolContext);
        var finalize = new FinalizeTool(toolContext);
        var ask = new AskClarificationTool(toolContext);
        var dispatcher =
                new ToolDispatcher(
                        toolContext,
                        search,
                        stock,
                        quote,
                        finalize,
                        ask,
                        maxSteps,
                        maxTools,
                        selfCheck);
        var fallback = new FallbackPolicy(toolContext, listing, finalize, maxTools);
        // 一轮一个 Job；返回的 Result 已带下一轮要继承的购物状态。
        // One job per turn; the result already carries the next turn's shopping state.
        return new ShoppingTurnJob(
                        toolContext,
                        brain,
                        dispatcher,
                        fallback,
                        stock,
                        mode,
                        maxSteps,
                        inputRate,
                        outputRate,
                        priceVersion)
                .run();
    }
}
