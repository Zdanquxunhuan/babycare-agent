package com.yu.babycare.agent;

import static com.yu.babycare.agent.ShoppingGoal.require;

import com.yu.babycare.catalog.Catalog.*;

import java.util.*;

/**
 * 列表与同款核验的公共出口 / Shared exit for lists and same-SKU verification.
 *
 * <p>SEARCH_PRODUCTS、CHECK_STOCK 和兜底恢复都会走到这里：要么生成一张普通列表，要么复用
 * 旧路径的同款多包核验，保证价格口径一致。签发编号只在 {@link HandleRegistry} 里发生。
 * SEARCH_PRODUCTS, CHECK_STOCK and fallback recovery all land here: either build an ordinary list
 * or reuse the legacy same-SKU purchase verification so pricing matches. Handles are issued only
 * by {@link HandleRegistry}.
 */
final class ListingService {
    private final ToolContext ctx;

    ListingService(ToolContext ctx) {
        this.ctx = ctx;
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
        var state = ctx.state;
        var f = state.goal.filter();
        return state.basicProduct
                && !f.brands().isEmpty()
                && f.brandChoice() != null
                && f.category() != null
                && f.size() != null
                && f.quantity() != null
                && f.pendingBudget() == null
                && state.goal.state().minimumPacks() == 0
                && state.goal.state().mix() != ShoppingState.Consent.YES
                && (f.brandChoice() != BrandChoice.ALLOW_ALTERNATIVE
                        || state.goal.state().substitute() == ShoppingState.Consent.YES);
    }

    /**
     * 按原品牌重新核验并登记一张列表 / Re-verify the original brand and register a list result.
     *
     * <p>如果只换了尺码，先追问尺码；否则复用同款多包核验流程，保证与旧路径价格口径一致。
     * If only the size is being changed, ask for it first; otherwise reuse the same-SKU purchase
     * verification so pricing matches the legacy path.
     */
    Object originalListing() {
        var state = ctx.state;
        var filter = state.goal.filter().select(null);
        if (filter.brandChoice() == BrandChoice.SIZE_ONLY)
            return registerList(
                    filter, Guide.Reply.message("clarify", "想换成哪个尺码？我会保留原品牌重新查库存。"));
        var result = ctx.purchases.verifyOriginal(state.store, filter, state.deadline);
        return registerList(result.filter(), result.reply());
    }

    /**
     * 生成并登记一张可展示的列表 / Build and register a presentable list.
     *
     * <p>先校验预算口径、最低保留包数和包数是否存在，再决定走购买核验还是普通目录查询。
     * Checks budget semantics, minimum retention and quantity before choosing purchase
     * verification or a plain catalog query.
     */
    Object listing(Filter filter) {
        var state = ctx.state;
        require(filter.pendingBudget() == null, "BUDGET_SCOPE");
        require(
                state.goal.state().minimumPacks() == 0
                        || filter.quantity() != null
                                && filter.quantity() >= state.goal.state().minimumPacks(),
                "CONFLICTING_CONDITIONS");
        require(
                filter.quantity() != null
                        || (filter.totalBudget() == null
                                && !Boolean.TRUE.equals(filter.promotions())),
                "MISSING_QUANTITY");
        Guide.Reply reply;
        if (filter.quantity() != null) reply = ctx.purchases.verify(state.store, filter, state.deadline);
        else {
            var rows = ctx.catalog.query(state.store, state.store.id(), filter, ctx.remaining());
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
        String ref = ctx.registry.nextListRef();
        ctx.registry.lists.put(ref, new Guide.Result(filter, reply));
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
}
