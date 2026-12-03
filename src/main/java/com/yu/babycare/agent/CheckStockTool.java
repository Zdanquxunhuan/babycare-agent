package com.yu.babycare.agent;

import static com.yu.babycare.agent.ShoppingGoal.require;

import com.yu.babycare.agent.ShoppingBrain.Operation;
import com.yu.babycare.catalog.Catalog.*;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.ToolExecutionResultMessage;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.databind.JsonNode;

import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * CHECK_STOCK：按候选引用或列表序号核验一款，并支持并行核验 / Verify one item, optionally in parallel.
 *
 * <p>两种模式互斥：COMPARE 下按 candidate 核验候选；SELECT_ITEM 下按 phrase 解析已展示列表。
 * 选中后旧结果全部作废，并检查最低保留品牌。并行只允许 COMPARE 下互不依赖的候选。
 * Two exclusive modes: under COMPARE verify a candidate handle; under SELECT_ITEM resolve a
 * phrase against the displayed list. Selection invalidates old results and checks the minimum
 * retained brand. Parallel reads are only allowed for independent candidates under COMPARE.
 */
final class CheckStockTool {
    private final ToolContext ctx;
    private final ListingService listing;
    private final int maxTools;

    CheckStockTool(ToolContext ctx, ListingService listing, int maxTools) {
        this.ctx = ctx;
        this.listing = listing;
        this.maxTools = maxTools;
    }

    Object execute(JsonNode args) {
        var state = ctx.state;
        if (args.has("candidate")) {
            var item = ctx.registry.candidates.get(args.path("candidate").asString());
            require(state.operation == Operation.COMPARE && item != null, "INVALID_CANDIDATE");
            ctx.registry.invalidateStock(item.sku());
            var rows = ctx.catalog.check(state.store, List.of(item.sku()), true, ctx.remaining());
            require(!rows.isEmpty(), "UNKNOWN");
            return Map.of(
                    "status",
                    "OK",
                    "stock",
                    rows.getFirst().packs(),
                    "candidate",
                    args.path("candidate").asString());
        }
        require(state.operation == Operation.SELECT_ITEM, "INCOMPATIBLE_OPERATION");
        String sku = state.reference.resolve(args);
        require(
                sku != null
                        && ctx.catalog.search(state.store, state.goal.filter().select(sku)).contains(sku),
                "NO_RESOLVABLE_ITEM");
        var selected = ctx.catalog.listedProduct(state.store, sku).orElseThrow();
        require(
                state.goal.state().minimumPacks() == 0
                        || selected.brand().equals(state.goal.state().minimumBrand()),
                "BRAND_MINIMUM");
        ctx.registry.invalidateResults();
        return listing.listing(state.goal.filter().select(sku));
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
    boolean parallel(List<ToolExecutionRequest> actions) {
        var state = ctx.state;
        if (state.operation != Operation.COMPARE || state.tools + actions.size() > maxTools) return false;
        var refs = new ArrayList<String>();
        for (var req : actions) {
            var args = GuideOperationLoop.arguments(ctx.json, req);
            if (!"CHECK_STOCK".equals(req.name())
                    || args == null
                    || !args.propertyNames().equals(Set.of("candidate"))) return false;
            String ref = args.path("candidate").asString("");
            if (!ctx.registry.candidates.containsKey(ref) || refs.contains(ref)) return false;
            refs.add(ref);
        }
        state.tools += actions.size();
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            refs.forEach(ref -> ctx.registry.invalidateStock(ctx.registry.candidates.get(ref).sku()));
            var work =
                    refs.stream()
                            .<java.util.concurrent.Callable<List<Offer>>>map(
                                    ref -> {
                                        String sku = ctx.registry.candidates.get(ref).sku();
                                        return () ->
                                                ctx.catalog.check(
                                                        state.store,
                                                        List.of(sku),
                                                        true,
                                                        state.remaining());
                                    })
                            .toList();
            var tasks = pool.invokeAll(work, state.remaining(), TimeUnit.MILLISECONDS);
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
                String oid = "obs" + (++state.sequence);
                state.observations.add(oid);
                ctx.tracer.event(
                        "executor",
                        "parallel_stock",
                        Map.of("observation", oid, "result", status));
                state.history.add(
                        ToolExecutionResultMessage.from(
                                actions.get(i),
                                ctx.json.writeValueAsString(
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
}
