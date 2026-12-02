package com.yu.babycare.agent;

import static com.yu.babycare.agent.ShoppingGoal.require;

import com.yu.babycare.auth.StoreSecurity.Store;
import com.yu.babycare.catalog.*;
import com.yu.babycare.catalog.Catalog.*;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.*;

/**
 * 购物篮核价器 / Basket quote engine.
 *
 * <p>输入是模型提出的篮子结构和本轮候选，输出是“能不能买、多少钱、差多少预算”。它负责三件事：
 * 校验篮子结构、重新读取库存与价格、按顾客授权判断方案是否可行。它不调用模型，也不生成话术，
 * 因此同一篮子在同一份库存下结果稳定。
 * Input: model-proposed baskets and this turn's candidates. Output: feasibility, total price and
 * budget gap. It validates basket shape, re-reads stock and prices, and judges feasibility against
 * customer consent. It calls no model and writes no prose, so the same basket over the same stock
 * is deterministic.
 */
@Component
class ShoppingQuotes {
    /**
     * 一个篮子的核价结果 / Pricing result of one basket.
     *
     * @param description 给导购看的说明，包含商品、合计、预算余量和限制 / text shown to the guide
     * @param total       合计金额；库存不足时可能为 null / total amount, possibly null when unavailable
     * @param eligible    是否同时满足预算、单包上限和品牌授权 / whether budget, unit cap and brand consent all hold
     * @param status      机器可读状态：WITHIN_CONSTRAINTS / TRADEOFF / INSUFFICIENT / ... / machine-readable status
     */
    record Quoted(String description, BigDecimal total, boolean eligible, String status) {}

    private final Catalog catalog;
    private final Promotions promotions;

    ShoppingQuotes(Catalog catalog, Promotions promotions) {
        this.catalog = catalog;
        this.promotions = promotions;
    }

    /**
     * 把模型给的篮子解析成 SKU → 包数 / Resolve a model basket into SKU → packs.
     *
     * <p>硬规则：每行必须有本轮候选；包数为正；总包数必须等于购买数；最多两款。
     * 这些规则在价格计算之前就挡住结构错误。
     * Hard rules: every line must reference a this-turn candidate, packs must be positive, the sum
     * must equal the requested quantity, and at most two SKUs are allowed.
     */
    private Map<String, Integer> resolve(
            ShoppingBrain.Basket basket, Map<String, Offer> candidates, int quantity) {
        require(
                basket != null
                        && basket.lines() != null
                        && !basket.lines().isEmpty()
                        && basket.lines().size() <= 2,
                "INVALID_BASKET");
        var items = new LinkedHashMap<String, Integer>();
        long sum = 0;
        for (var line : basket.lines()) {
            require(
                    line != null
                            && line.candidate() != null
                            && candidates.containsKey(line.candidate()),
                    "INVALID_CANDIDATE");
            require(line.packs() > 0 && (sum += line.packs()) <= quantity, "INVALID_QUANTITY");
            items.merge(candidates.get(line.candidate()).sku(), line.packs(), Integer::sum);
        }
        require(sum == quantity && (items.size() == 1 || quantity == 2), "INVALID_QUANTITY");
        return items;
    }

    /**
     * 核验一到两个篮子 / Verify one or two baskets.
     *
     * <p>先解析结构并去重，再一次性重读所有涉及 SKU 的库存，最后逐个算价。
     * 这一步保证“历史报价不能当本轮报价”。
     * Resolve and deduplicate first, then re-read stock for all involved SKUs in one pass, then price
     * each basket. This is what keeps historical quotes from being reused.
     */
    List<Quoted> check(
            Store store,
            ShoppingGoal goal,
            List<ShoppingBrain.Basket> baskets,
            Map<String, Offer> candidates,
            long deadline) {
        require(baskets != null && !baskets.isEmpty() && baskets.size() <= 2, "INVALID_BASKETS");
        var f = goal.filter();
        require(f.quantity() != null, "MISSING_QUANTITY");
        require(f.pendingBudget() == null, "BUDGET_SCOPE");
        var items = baskets.stream().map(b -> resolve(b, candidates, f.quantity())).toList();
        require(new HashSet<>(items).size() == items.size(), "DUPLICATE_BASKET");
        var skus = new LinkedHashSet<String>();
        items.forEach(b -> skus.addAll(b.keySet()));
        // 一次性重读所有涉及 SKU 的库存与价格；上一轮报价不能当本轮报价。
        // Re-read stock and prices for every involved SKU in one pass; last turn's quote is never reused.
        var fresh = new HashMap<String, Offer>();
        for (var row : catalog.check(store, skus, true, GuideOperationLoop.remaining(deadline)))
            fresh.put(row.sku(), row);
        var results = new ArrayList<Quoted>();
        for (var basket : items) results.add(price(store, goal, basket, fresh));
        return List.copyOf(results);
    }

    /**
     * 计算单个篮子的价格与可行性 / Price one basket and decide feasibility.
     *
     * <p>顺序：逐行检查库存/品牌/优惠 → 校验最低保留品牌 → 判断换牌或混牌授权 →
     * 计算预算余量与单包上限 → 生成说明。任何一项不满足都会体现在 status 或 eligible 上。
     * Order: per-line stock, brand and promotion checks; minimum retention; consent for substitution
     * or mixing; budget room and unit cap; then the description. Failures surface in status or
     * eligible rather than throwing.
     */
    private Quoted price(
            Store store,
            ShoppingGoal goal,
            Map<String, Integer> basket,
            Map<String, Offer> offers) {
        var f = goal.filter();
        var state = goal.state();
        int minimumCount = 0;
        boolean outside = false;
        boolean withinUnit = true;
        boolean activityUnknown = false;
        BigDecimal total = BigDecimal.ZERO;
        var brands = new HashSet<String>();
        var names = new StringJoiner("＋");
        String category = null, size = null;
        for (var entry : basket.entrySet()) {
            var row = offers.get(entry.getKey());
            int count = entry.getValue();
            require(row != null, "UNKNOWN");
            if (category != null)
                require(
                        Objects.equals(category, row.category())
                                && Objects.equals(size, row.size()),
                        "INCOMPATIBLE_PRODUCTS");
            category = row.category();
            size = row.size();
            require(!f.excluded().contains(row.brand()), "EXCLUDED_BRAND");
            if (row.packs() < count)
                return new Quoted(row.name() + "库存不足。", null, false, "INSUFFICIENT");
            if (row.brand().equals(state.minimumBrand())) minimumCount += count;
            outside |= !f.brands().isEmpty() && !f.brands().contains(row.brand());
            brands.add(row.brand());
            var subtotal = row.price().multiply(BigDecimal.valueOf(count));
            if (!Boolean.FALSE.equals(f.promotions())) {
                try {
                    var rule = promotions.lookup(store, List.of(row.sku()), count);
                    if (rule.isPresent())
                        subtotal = subtotal.subtract(rule.get().discount().min(subtotal));
                } catch (ResponseStatusException ex) {
                    if (ex.getStatusCode() != HttpStatus.SERVICE_UNAVAILABLE) throw ex;
                    activityUnknown = true;
                }
            }
            total = total.add(subtotal);
            withinUnit &=
                    f.budget() == null
                            || subtotal.compareTo(f.budget().multiply(BigDecimal.valueOf(count)))
                                    <= 0;
            names.add(row.name() + " × " + count);
        }
        // 最低保留包数不满足时直接判不可选，避免把违反硬约束的方案展示成可选。
        // If the minimum retained packs are not met, the basket is not selectable, so a hard-constraint violation is never shown as feasible.
        if (minimumCount < state.minimumPacks())
            return new Quoted("不满足保留原品牌的最低包数。", null, false, "BRAND_MINIMUM");
        // 混牌看 mix 授权，整单换牌看 substitute 授权；点名两个品牌比较时默认视为已授权。
        // Mixed brands need mix consent, all-brand substitution needs substitute consent, and a named two-brand comparison counts as consented.
        var consent =
                brands.size() > 1
                        ? state.mix()
                        : outside ? state.substitute() : ShoppingState.Consent.YES;
        if (outside
                && (f.brandChoice() == BrandChoice.REQUIRE_ORIGINAL
                        || f.brandChoice() == BrandChoice.SIZE_ONLY))
            consent = ShoppingState.Consent.NO;
        if (goal.namedComparison()
                && goal.namedBrands().containsAll(brands)
                && consent == ShoppingState.Consent.UNKNOWN) consent = ShoppingState.Consent.YES;
        require(consent != ShoppingState.Consent.NO, "BRAND_NOT_ALLOWED");
        var room = f.totalBudget() == null ? null : f.totalBudget().subtract(total);
        String label =
                names + "，" + (activityUnknown ? "普通价合计 " : "合计 ") + total.toPlainString() + " 元";
        if (activityUnknown) label += "（优惠待核实）";
        if (room != null)
            label +=
                    room.signum() < 0
                            ? "，超预算 " + room.abs().toPlainString() + " 元"
                            : "，预算余 " + room.toPlainString() + " 元";
        if (!withinUnit) label += "，超过单包上限";
        if (consent == ShoppingState.Consent.UNKNOWN)
            label += "，需确认" + (brands.size() > 1 ? "混牌" : "换牌");
        // 只有预算、单包上限和品牌授权同时满足才算“可选方案”，其余都进入取舍说明。
        // Only when budget, unit cap and brand consent all hold is the basket selectable; otherwise it becomes a trade-off note.
        boolean eligible =
                withinUnit
                        && (room == null || room.signum() >= 0)
                        && consent == ShoppingState.Consent.YES;
        return new Quoted(
                label + "。", total, eligible, eligible ? "WITHIN_CONSTRAINTS" : "TRADEOFF");
    }
}
