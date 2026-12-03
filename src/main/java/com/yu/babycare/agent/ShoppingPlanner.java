package com.yu.babycare.agent;

import com.yu.babycare.agent.LanguageModel.*;
import com.yu.babycare.auth.StoreSecurity.Store;
import com.yu.babycare.catalog.Catalog;
import com.yu.babycare.catalog.StoreStockMode;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tools.jackson.databind.ObjectMapper;

import java.time.Duration;

/**
 * 商品导购规划器 / Product shopping planner.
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
            @Value("${babycare.planner.max-steps:7}") int maxSteps,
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
        // 先把原话归约成目标；条件不完整就在这里按错误码追问，不进入工具循环。
        // Reduce the goal first; incomplete conditions are clarified by error code before any tool runs.
        ShoppingGoal goal;
        try {
            goal =
                    ShoppingGoal.from(
                            question, context, plan, catalog.mentionedBrands(store, question));
        } catch (ShoppingGoal.Invalid invalid) {
            return clarify(invalid, context.conditions());
        }
        // 尺码推荐缺少尺码时无法给出候选，先追问，不进入工具循环。
        // A size recommendation without a size cannot produce candidates, so ask before the loop.
        if (plan.intent() == Intent.RECOMMEND_SIZE && goal.filter().size() == null)
            return askForSize(goal);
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
        var result =
                new ShoppingTurnJob(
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
        // 缺失属性不影响商品结论，但要在商品类结果末尾统一补说明；追问与失败话术保持原样。
        // A missing attribute never changes the product conclusion; note it on product answers only.
        return withMissingNote(result, question, plan);
    }

    /** 尺码推荐的缺尺码追问 / Clarification for a size recommendation without a size. */
    private static Guide.Result askForSize(ShoppingGoal goal) {
        return new Guide.Result(
                goal.filter(),
                Guide.Reply.message("clarify", "顾客需要什么尺码？可以直接告诉我包装上标的尺码。"));
    }

    /**
     * 把目标归约失败码翻成具体追问 / Turn a goal-reduction failure code into a specific clarification.
     *
     * <p>不同错误码对应不同的用户修复动作，不能都问成同一句话；未知错误码才回到通用提示。
     * Each code asks for the exact fix the customer must make; only unknown codes fall back to the
     * generic prompt.
     */
    private static Guide.Result clarify(ShoppingGoal.Invalid invalid, Catalog.Filter previous) {
        String prompt =
                switch (String.valueOf(invalid.getMessage())) {
                    case "MISSING_QUANTITY" -> "请提供大于零的整数包数。";
                    case "BUDGET_SCOPE" -> "请提供非负的预算金额，精确到分。";
                    case "EXTRA_BUDGET_WITHOUT_TOTAL" -> "要追加预算，请先告诉我原来的总预算。";
                    default -> "请确认购买包数和预算口径。";
                };
        return new Guide.Result(previous, Guide.Reply.message("clarify", prompt), true);
    }

    /**
     * 把资料缺失说明补到商品结果上 / Append the missing-data note to product results.
     *
     * <p>“透气”等卖点常不在已审核资料里；只在本轮确实缺少该字段且结果含商品或报价时追加，
     * 追问、空结果与失败话术保持原样。
     * Attributes like breathability are often absent from approved data; the note is added only
     * when the field is genuinely absent and the answer carries products or quotes. Clarifications,
     * empty results and failures stay untouched.
     */
    private static Guide.Result withMissingNote(Guide.Result result, String question, Plan plan) {
        String field = question.contains("透气") ? "透气性" : plan.missingField();
        if (field == null || field.isBlank()) return result;
        var reply = result.reply();
        if (!"products".equals(reply.type()) && !"basket_comparison".equals(reply.type()))
            return result;
        var annotated =
                new Guide.Reply(
                        reply.type(),
                        Guide.describeMissing(reply.text(), field),
                        reply.products(),
                        reply.citations(),
                        reply.quantity(),
                        reply.totals(),
                        reply.trace(),
                        reply.quotes(),
                        reply.policyText(),
                        reply.reviewDraft());
        return new Guide.Result(
                result.filter(), annotated, result.preserveContext(), result.basket(), result.shopping());
    }
}
