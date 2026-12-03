package com.yu.babycare.agent;

import static com.yu.babycare.agent.ShoppingGoal.require;

import com.yu.babycare.agent.ShoppingBrain.*;
import com.yu.babycare.agent.ShoppingQuotes.Quoted;

import java.util.*;

/**
 * QUOTE_CANDIDATES：核验模型提出的一到两个篮子 / Verify one or two model-proposed baskets.
 *
 * <p>每个篮子先解析成 SKU/包数，再由 {@link ShoppingQuotes} 重读库存并计算价格；
 * 同时记录篮子组成，便于后续按 SKU 精确作废。
 * Each basket is resolved to SKUs and packs, then {@link ShoppingQuotes} re-reads stock and
 * prices it. The composition is recorded so later stock changes can invalidate precisely.
 */
final class QuoteCandidatesTool {
    private final ToolContext ctx;

    QuoteCandidatesTool(ToolContext ctx) {
        this.ctx = ctx;
    }

    Object execute(List<Basket> baskets) {
        var state = ctx.state;
        require(
                state.operation == Operation.COMPARE || state.operation == Operation.SELECT_ITEM,
                "INCOMPATIBLE_OPERATION");
        var checked =
                ctx.quotes.check(
                        state.store,
                        state.goal,
                        baskets,
                        ctx.registry.candidates,
                        state.deadline);
        var issued = new LinkedHashMap<String, Quoted>();
        for (int i = 0; i < checked.size(); i++) {
            var q = checked.get(i);
            String ref = ctx.registry.nextQuoteRef();
            var contents = new LinkedHashMap<String, Integer>();
            for (var line : baskets.get(i).lines())
                contents.merge(
                        ctx.registry.candidates.get(line.candidate()).sku(),
                        line.packs(),
                        Integer::sum);
            ctx.registry.compositions.put(ref, contents);
            ctx.registry.offers.put(ref, q);
            issued.put(ref, q);
        }
        return Map.of("quotes", issued);
    }
}
