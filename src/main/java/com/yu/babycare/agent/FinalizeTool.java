package com.yu.babycare.agent;

import static com.yu.babycare.agent.ShoppingGoal.require;

import com.yu.babycare.agent.ShoppingQuotes.Quoted;

import java.util.*;

/**
 * FINALIZE：把已签发的结果变成最终回复 / Turn issued handles into the final reply.
 *
 * <p>规则：一至两个不重复编号；单个列表直接返回；多个报价要求都已知，且可行方案排在前面。
 * 两个报价都带总额时，额外给出差额。
 * Rules: one or two unique handles; a single list is returned directly; multiple quotes must all
 * be known, with feasible ones first. When both have totals, show the difference.
 */
final class FinalizeTool {
    private final ToolContext ctx;

    FinalizeTool(ToolContext ctx) {
        this.ctx = ctx;
    }

    Guide.Result execute(List<String> ids) {
        var state = ctx.state;
        require(
                ids != null
                        && !ids.isEmpty()
                        && ids.size() <= 2
                        && new HashSet<>(ids).size() == ids.size(),
                "INVALID_RESULTS");
        if (ids.size() == 1 && ctx.registry.lists.containsKey(ids.getFirst()))
            return ctx.registry.lists.get(ids.getFirst());
        var checked = ids.stream().map(ctx.registry.offers::get).toList();
        require(checked.stream().allMatch(Objects::nonNull), "UNKNOWN_QUOTE");
        // 有可行方案时必须先展示可行的，避免模型把超预算/未授权方案排在最前。
        // When a feasible option exists it must come first, so the model cannot lead with an over-budget or unconsented plan.
        require(
                checked.getFirst().eligible()
                        || ctx.registry.offers.values().stream().noneMatch(Quoted::eligible),
                "PRESENT_FEASIBLE_FIRST");
        state.selectedBaskets = ids.stream().map(ctx.registry.compositions::get).toList();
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
                state.goal.filter(), Guide.Reply.message("basket_comparison", String.join(" ", lines)));
    }
}
