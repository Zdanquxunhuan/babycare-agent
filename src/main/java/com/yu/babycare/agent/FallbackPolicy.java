package com.yu.babycare.agent;

import com.yu.babycare.catalog.StoreStockMode;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

/**
 * 收束与恢复：所有失败路径的唯一出口 / Wrap-up and recovery: the single exit of every failure path.
 *
 * <p>优先交付已核验结果，其次尝试恢复列表，最后给降级话术。恢复只能重做普通列表或定位
 * 已展示款，不能新造篮子、授予换牌权限或复用旧价。
 * Deliver verified results first, then try to recover a list, and finally degrade. Recovery may
 * only rebuild an ordinary list or resolve a displayed item; it may never originate a basket,
 * grant brand permission or reuse an old price.
 */
final class FallbackPolicy {
    private final ToolContext ctx;
    private final ListingService listing;
    private final FinalizeTool finalize;
    private final int maxTools;

    FallbackPolicy(ToolContext ctx, ListingService listing, FinalizeTool finalize, int maxTools) {
        this.ctx = ctx;
        this.listing = listing;
        this.finalize = finalize;
        this.maxTools = maxTools;
    }

    Guide.Result fallback(String why) {
        var state = ctx.state;
        if (ctx.mode.isPaused(state.store.id()))
            return stopped("stock_manual", StoreStockMode.MANUAL_MESSAGE);
        if (!ctx.registry.offers.isEmpty()) {
            var ids =
                    ctx.registry.offers.entrySet().stream()
                            .sorted(Comparator.comparing(e -> !e.getValue().eligible()))
                            .limit(2)
                            .map(Map.Entry::getKey)
                            .toList();
            return delivered(finalize.execute(ids), "executor", why);
        }
        if (!ctx.registry.lists.isEmpty())
            return delivered(
                    ctx.registry.lists.values().stream().reduce((a, b) -> b).orElseThrow(),
                    "executor",
                    why);
        if (!why.equals("STOCK_UNKNOWN") && canRecoverList()) {
            try {
                var recovery = recoverList();
                if (recovery != null) {
                    if (ctx.mode.isPaused(state.store.id()))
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
                                state.context.conditions(),
                                Guide.Reply.message("planning_limit", "本轮商品核验未完成，请重试。"),
                                true),
                        "executor",
                        why);
    }

    // 只允许恢复普通列表或能本地定位的已展示款；任何兜底都不能新造篮子、授予换牌权限或复用旧价。
    // Recovery is limited to an ordinary list or a locally resolvable displayed item; no fallback
    // may originate a basket, grant brand permission or reuse an old price.
    boolean canRecoverList() {
        var state = ctx.state;
        return state.basicProduct
                && state.unresolved.isEmpty()
                && (state.goal.filter().brandChoice() == null || listing.singleBrandSearch())
                && state.goal.state().minimumPacks() == 0
                && state.goal.state().previousBaskets().isEmpty()
                && state.goal.filter().pendingBudget() == null
                && state.tools < maxTools
                && state.remaining() > 0
                && state.errors.stream()
                        .noneMatch(e -> e.contains("CONSENT") || e.contains("MINIMUM"));
    }

    /**
     * 尝试用原话恢复一张普通列表 / Try to recover an ordinary list from the raw question.
     *
     * <p>先处理“第几款”的歧义，再尝试按原话定位；只有条件没变或明确指代时才继续，否则放弃恢复。
     * Handles ordinal ambiguity first, then resolves the phrase. It proceeds only when conditions
     * are unchanged or the reference is explicit; otherwise it gives up.
     */
    Guide.Result recoverList() {
        var state = ctx.state;
        var f = state.goal.filter();
        if (state.reference.ambiguous() && !state.context.displayedSkus().isEmpty()) {
            if ("AMBIGUOUS_SELECTION".equals(state.goal.state().pending())
                    && f.equals(state.context.conditions())
                    && state.context.displayedSkus().equals(state.goal.state().pendingSkus()))
                return null;
            state.pending = "AMBIGUOUS_SELECTION";
            return new Guide.Result(
                    f,
                    Guide.Reply.message(
                            "clarify",
                            "请确认当前列表中的第几款，共 "
                                    + state.context.displayedSkus().size()
                                    + " 款。"));
        }
        String sku = state.reference.resolve(ctx.json.createObjectNode().put("phrase", state.question));
        if (sku == null && listing.singleBrandSearch() && !state.reference.explicitSingleRequest()) {
            state.tools++;
            listing.originalListing();
            return ctx.registry.lists.values().iterator().next();
        }
        if (sku == null
                && (state.reference.explicitSingleRequest() || f.equals(state.context.conditions())))
            return null;
        if (sku != null && !ctx.catalog.search(state.store, f.select(sku)).contains(sku)) return null;
        state.tools++;
        listing.listing(f.select(sku));
        return ctx.registry.lists.values().iterator().next();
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
                        ctx.state.context.conditions(), Guide.Reply.message(type, message), true),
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
        var state = ctx.state;
        ctx.tracer.event(actor, "end", Map.of("reason", why, "calls", state.calls, "tools", state.tools));
        var r = result.reply();
        state.visibleTrace.addAll(r.trace());
        state.visibleTrace.add(
                ("model".equals(actor) ? "模型呈现" : "执行器收束") + " · " + why + " · " + state.id);
        var reply =
                new Guide.Reply(
                        r.type(),
                        r.text(),
                        r.products(),
                        r.citations(),
                        r.quantity(),
                        r.totals(),
                        List.copyOf(state.visibleTrace),
                        r.quotes(),
                        r.policyText(),
                        r.reviewDraft(),
                        r.basketQuote());
        var memory =
                state.goal
                        .state()
                        .end(
                                Objects.toString(state.operation, ""),
                                state.pending,
                                state.context.displayedSkus(),
                                state.selectedBaskets);
        return new Guide.Result(result.filter(), reply, result.preserveContext(), null, memory);
    }
}
