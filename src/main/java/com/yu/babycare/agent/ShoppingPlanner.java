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

@Component
class ShoppingPlanner {
    private static final Logger log = LoggerFactory.getLogger(ShoppingPlanner.class);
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

    boolean enabled(Store store) {
        return stores.contains(store.id());
    }

    boolean supports(Store store, Plan plan) {
        return enabled(store)
                && plan.missingField() == null
                && switch (plan.intent()) {
                    case PRODUCT, PRODUCT_POLICY, COMPARE, MIXED_BASKET, CONTINUE_BASKET -> true;
                    default -> false;
                };
    }

    long deadline() {
        return System.nanoTime() + timeout.toNanos();
    }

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

    private class Turn {
        final String question,
                id =
                        Optional.ofNullable(MDC.get("messageId"))
                                .orElseGet(() -> UUID.randomUUID().toString());
        final Store store;
        final Context context;
        final Set<String> unresolved;
        final boolean basketRequest;
        final boolean basicProduct;
        final GuideOperationLoop.DisplayReference reference;
        final List<ChatMessage> history = new ArrayList<>();
        final Map<String, Offer> candidates = new LinkedHashMap<>();
        final Map<String, Guide.Result> lists = new LinkedHashMap<>();
        final Map<String, Map<String, Integer>> compositions = new LinkedHashMap<>();
        List<Map<String, Integer>> selectedBaskets = List.of();
        final Map<String, ShoppingQuotes.Quoted> offers = new LinkedHashMap<>();
        final Map<String, Object> cache = new HashMap<>();
        final Set<String> observations = new HashSet<>(),
                requests = new HashSet<>(),
                errors = new HashSet<>();
        final List<String> visibleTrace = new ArrayList<>();
        final long deadline;
        ShoppingGoal goal;
        Operation operation;
        BrandEdit acceptedEdit;
        Guide.Result terminal;
        String pending;
        boolean reviewed;
        int calls = 1, tools, sequence, resultNumber;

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

        Guide.Result run() {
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
                        // Previously read availability must not be quoted after a failed recheck.
                        invalidateResults();
                        candidates.clear();
                        observation = Map.of("status", "UNKNOWN", "instruction", "库存待核实");
                        stop = "STOCK_UNKNOWN";
                    }
                    if (mode.isPaused(store.id()))
                        return stopped("stock_manual", StoreStockMode.MANUAL_MESSAGE);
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
         * Parallel reads use immutable, turn-scoped handles. Only the owning thread publishes
         * observations.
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

        long remaining() {
            return GuideOperationLoop.remaining(deadline);
        }

        long elapsed(long start) {
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        }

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
                require(++tools <= maxTools, "TOOL_LIMIT");
                String key =
                        json.writeValueAsString(
                                Arrays.asList(
                                        action,
                                        operation,
                                        step.baskets(),
                                        step.phrase(),
                                        step.candidate()));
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

        // A fresh read supersedes even a previously successful quote within this turn.
        void invalidateResults() {
            offers.clear();
            compositions.clear();
            lists.clear();
            cache.clear();
        }

        void invalidateStock(String sku) {
            // An individual inventory read cannot invalidate a disjoint, already verified basket.
            compositions.entrySet().removeIf(entry -> entry.getValue().containsKey(sku));
            offers.keySet().retainAll(compositions.keySet());
            lists.clear();
            cache.clear();
        }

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

        Object originalListing() {
            var filter = goal.filter().select(null);
            if (filter.brandChoice() == BrandChoice.SIZE_ONLY)
                return registerList(
                        filter, Guide.Reply.message("clarify", "想换成哪个尺码？我会保留原品牌重新查库存。"));
            var result = purchases.verifyOriginal(store, filter, deadline);
            return registerList(result.filter(), result.reply());
        }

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
            require(
                    !reason.equals(goal.state().pending())
                            || !f.equals(context.conditions())
                            || !context.displayedSkus().equals(goal.state().pendingSkus()),
                    "NO_PROGRESS");
            pending = reason;
            terminal = new Guide.Result(f, Guide.Reply.message("clarify", prompt));
        }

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

        // Recover only an ordinary list or a locally resolvable displayed item.
        // No fallback can originate a basket, grant permission, or reuse an old price.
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

        Guide.Result stopped(String type, String message) {
            return delivered(
                    new Guide.Result(
                            context.conditions(), Guide.Reply.message(type, message), true),
                    "executor",
                    type);
        }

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
