package com.yu.babycare.agent;

import static com.yu.babycare.agent.ShoppingGoal.require;

import com.yu.babycare.agent.ShoppingBrain.Operation;
import com.yu.babycare.catalog.Catalog.*;

import java.util.*;

/**
 * SEARCH_PRODUCTS：把当前条件查成本店候选 / Resolve current conditions to store candidates.
 *
 * <p>先检查品牌是否已消歧，再区分“刷新列表”和“比较候选”。列表结果可直接展示；
 * 比较候选只返回引用和库存，价格要到 QUOTE_CANDIDATES 才核。
 * Checks brand resolution first, then distinguishes list refresh from comparison candidates.
 * Lists are presentable; comparison candidates only expose handles and stock, and pricing waits
 * for QUOTE_CANDIDATES.
 */
final class SearchProductsTool {
    private final ToolContext ctx;
    private final ListingService listing;

    SearchProductsTool(ToolContext ctx, ListingService listing) {
        this.ctx = ctx;
        this.listing = listing;
    }

    Object execute() {
        var state = ctx.state;
        // 品牌没消歧就不查：先问“要查还是排除”，不能把偏好当授权。
        // Do not search before brands are resolved; ask include-or-exclude, never treat preference as consent.
        require(state.unresolved.isEmpty() || state.goal.namedComparison(), "UNRESOLVED_BRAND");
        require(
                state.operation == Operation.REFINE_LIST || state.operation == Operation.COMPARE,
                "INCOMPATIBLE_OPERATION");
        // REFINE_LIST 是刷新/追加列表，不是比较；条件齐全时直接返回可展示列表。
        // REFINE_LIST refreshes or appends a list, not a comparison; with complete conditions it returns a presentable list.
        if (state.operation == Operation.REFINE_LIST) {
            require(!state.reference.explicitSingleRequest(), "ITEM_REFERENCE_REQUIRES_RESOLUTION");
            if (listing.singleBrandSearch()) return listing.originalListing();
            if (state.goal.state().minimumPacks() == 0
                    && (state.goal.filter().brandChoice() == null
                            || state.goal.filter().brandChoice() == BrandChoice.REQUIRE_ORIGINAL)
                    && !state.basketRequest) return listing.listing(state.goal.filter().select(null));
        }
        // COMPARE 才进入候选模式；candidates(true) 在允许替代时临时放开品牌过滤。
        // Only COMPARE enters candidate mode; candidates(true) temporarily drops the brand filter when substitution is allowed.
        var f = state.goal.candidates(true);
        var rows = ctx.catalog.check(state.store, ctx.catalog.search(state.store, f), true, ctx.remaining());
        var signed = new LinkedHashMap<String, Offer>();
        // 引用由服务端签发，模型只能用这些键；unitPrice 是展示快照，真正报价在 QUOTE。
        // Handles are server-issued and the model may only use these keys; unitPrice is a display snapshot, not a quote.
        for (var row : rows) signed.put(ctx.registry.candidateRef(row.sku()), row);
        ctx.registry.candidates.putAll(signed);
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
                state.goal.state(),
                "scope",
                state.goal.filter());
    }
}
