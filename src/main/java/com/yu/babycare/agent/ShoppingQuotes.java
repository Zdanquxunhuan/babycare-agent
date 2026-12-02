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

@Component
class ShoppingQuotes {
    record Quoted(String description, BigDecimal total, boolean eligible, String status) {}

    private final Catalog catalog;
    private final Promotions promotions;

    ShoppingQuotes(Catalog catalog, Promotions promotions) {
        this.catalog = catalog;
        this.promotions = promotions;
    }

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
        var fresh = new HashMap<String, Offer>();
        for (var row : catalog.check(store, skus, true, GuideOperationLoop.remaining(deadline)))
            fresh.put(row.sku(), row);
        var results = new ArrayList<Quoted>();
        for (var basket : items) results.add(price(store, goal, basket, fresh));
        return List.copyOf(results);
    }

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
        if (minimumCount < state.minimumPacks())
            return new Quoted("不满足保留原品牌的最低包数。", null, false, "BRAND_MINIMUM");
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
        boolean eligible =
                withinUnit
                        && (room == null || room.signum() >= 0)
                        && consent == ShoppingState.Consent.YES;
        return new Quoted(
                label + "。", total, eligible, eligible ? "WITHIN_CONSTRAINTS" : "TRADEOFF");
    }
}
