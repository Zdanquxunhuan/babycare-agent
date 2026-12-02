package com.yu.babycare.agent;

import com.yu.babycare.auth.StoreSecurity.Store;
import com.yu.babycare.catalog.Catalog;
import com.yu.babycare.catalog.Promotions;
import com.yu.babycare.catalog.Catalog.Filter;
import com.yu.babycare.catalog.Catalog.Offer;
import com.yu.babycare.agent.LanguageModel.Check;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PurchasePlanner {
    public record Quote(String name, BigDecimal regularTotal, String activity, BigDecimal discount,
                        BigDecimal payable, boolean meetsBudget) {}
    private final Catalog catalog;
    private final Promotions promotions;
    private final LanguageModel model;
    private final int maxSteps;
    private final Duration timeout;

    public PurchasePlanner(Catalog catalog, Promotions promotions, LanguageModel model,
            @Value("${babycare.purchase.max-steps:7}") int maxSteps,
            @Value("${babycare.purchase.timeout:45s}") Duration timeout) {
        this.catalog = catalog;
        this.promotions = promotions;
        this.model = model;
        this.maxSteps = maxSteps;
        this.timeout = timeout;
    }

    public Guide.Reply run(Store store, Filter filter) {
        return run(store,filter,new ArrayList<>(),System.nanoTime()+timeout.toNanos(),true);
    }

    Guide.Reply verify(Store store, Filter filter, long deadline) {
        return run(store, filter, new ArrayList<>(), deadline, false);
    }

    Guide.Result checkOriginal(Store store, Filter original) {
        return checkOriginal(store, original, System.nanoTime()+timeout.toNanos(), true);
    }

    Guide.Result verifyOriginal(Store store, Filter original, long deadline) {
        return checkOriginal(store, original, deadline, false);
    }

    private Guide.Result checkOriginal(Store store, Filter original, long deadline, boolean planFirstCheck) {
        List<String> trace = new ArrayList<>();
        if (maxSteps < 2 || remainingMillis(deadline)<=0) return new Guide.Result(original,limited(trace));
        var skus = catalog.search(store,original);
        trace.add("本店原品牌检索 · " + skus.size() + " 款");
        if (skus.isEmpty())
            return new Guide.Result(original,stop("empty","本店未找到指定品牌、品类和尺码的原款，请核对条件。",trace));
        List<Offer> stock;
        try {
            stock = catalog.check(store,skus,true,remainingMillis(deadline));
        } catch (ResponseStatusException ex) {
            if (ex.getStatusCode()!=HttpStatus.SERVICE_UNAVAILABLE && ex.getStatusCode()!=HttpStatus.GATEWAY_TIMEOUT) throw ex;
            return new Guide.Result(original,stop("stock_unavailable","原款库存暂无法确认，请稍后再查或请店员核实。",trace));
        }
        int available = stock.stream().mapToInt(Offer::packs).max().orElse(0);
        String brand = String.join("、",original.brands());
        trace.add("原款库存核验 · 同款最多 " + available + " 包");
        Filter target = original;
        String detail = "";
        if (available < original.quantity()) {
            detail = brand + "同款最多有 " + available + " 包，还差 " + (original.quantity()-available) + " 包。";
            if (original.brandChoice()!=Catalog.BrandChoice.ALLOW_ALTERNATIVE)
                return new Guide.Result(original,stop("empty",detail+"需要调整购买条件吗？",trace));
            Set<String> excluded = new HashSet<>(original.excluded());
            excluded.addAll(original.brands());
            target = new Filter(original.category(),original.size(),original.budget(),true,Set.of(),Set.copyOf(excluded),
                original.quantity(),original.totalBudget(),null,!Boolean.FALSE.equals(original.promotions()));
            detail += "按本店同品类、同尺码查找其他品牌。";
        } else if (original.promotions()==null) {
            target = new Filter(original.category(),original.size(),original.budget(),true,original.brands(),original.excluded(),
                original.quantity(),original.totalBudget(),null,true,original.selectedSku());
        }
        var reply = run(store,target,trace,deadline,planFirstCheck);
        var result = new Guide.Reply(reply.type(),detail+reply.text(),reply.products(),reply.citations(),
            reply.quantity(),reply.totals(),reply.trace(),reply.quotes());
        return new Guide.Result(detail.isEmpty() ? original : original.select(null),result);
    }

    private Guide.Reply run(Store store, Filter filter,List<String> trace,long deadline,boolean planFirstCheck) {
        if (trace.size() >= maxSteps || remainingMillis(deadline)<=0) return limited(trace);
        List<String> candidates = catalog.search(store, filter);
        trace.add("本店商品检索 · " + candidates.size() + " 款候选");
        if (candidates.isEmpty()) return stop("empty","本店无符合品类、尺码及品牌条件的商品。",trace);
        EnumSet<Check> remaining = EnumSet.of(Check.STOCK);
        boolean checkActivity = Boolean.TRUE.equals(filter.promotions());
        if (checkActivity) remaining.add(Check.PROMOTION);
        if (checkActivity || filter.totalBudget()!=null || filter.budget()!=null) remaining.add(Check.PRICE);
        boolean first = true;
        boolean activityUnavailable = false;
        Optional<Promotions.Rule> rule = Optional.empty();
        List<Offer> inStock = List.of();
        List<Offer> rows = List.of();
        while (!remaining.isEmpty()) {
            if (trace.size()>=maxSteps || remainingMillis(deadline)<=0) return limited(trace);
            Check next = remaining.iterator().next();
            if (first && planFirstCheck && remaining.size()>1) {
                try {
                    next = model.firstCheck(filter, candidates.size(), remainingMillis(deadline));
                } catch (ResponseStatusException ex) {
                    return stop("planning_failed","规划服务暂不可用，请稍后重试。",trace);
                }
                if (next==null || !remaining.contains(next))
                    return stop("planning_failed","无法确认下一步核验工具，请重试。",trace);
                trace.add("选择核验顺序 · " + label(next) + "优先");
                if (trace.size()>=maxSteps || remainingMillis(deadline)<=0) return limited(trace);
            }

            first = false;
            remaining.remove(next);
            if (next==Check.PROMOTION) {
                try {
                    rule = promotions.lookup(store,candidates,filter.quantity());
                    trace.add(rule.isPresent() ? "活动核验 · 有适用活动" : "活动核验 · 无适用活动");
                } catch (ResponseStatusException ex) {
                    if (ex.getStatusCode()!=HttpStatus.SERVICE_UNAVAILABLE) throw ex;
                    activityUnavailable = true;
                    trace.add("活动查询失败 · 使用已核实普通价");
                }
                if (remainingMillis(deadline)<=0) return limited(trace);
                continue;
            }

            List<Offer> checked;
            try {
                checked = catalog.check(store, candidates, next==Check.STOCK, remainingMillis(deadline));
            } catch (ResponseStatusException ex) {
                if (ex.getStatusCode()==HttpStatus.GATEWAY_TIMEOUT) {
                    trace.add("库存查询超时");
                    return stop("stock_unavailable","库存暂无法确认，请稍后再查或请店员核实。",trace);
                }
                if (ex.getStatusCode()!=HttpStatus.SERVICE_UNAVAILABLE) throw ex;
                trace.add("库存查询失败");
                return stop("stock_unavailable","库存暂无法确认，请稍后重新查询。",trace);
            }
            if (remainingMillis(deadline)<=0) return limited(trace);
            if (next==Check.STOCK) {
                rows = checked.stream().filter(row -> row.packs()>=filter.quantity()).toList();
                inStock = rows;
            } else if (checkActivity) {
                // A regular total over budget may still qualify after the promotion check.
                rows = checked;
            } else {
                rows = checked.stream().filter(row -> within(row.price(),filter.budget())
                    && within(total(row,filter.quantity()),filter.totalBudget())).toList();
            }
            trace.add(label(next) + " · " + checked.size() + " 款中有 " + rows.size() + " 款通过");
            if (rows.isEmpty()) {
                String reason = "候选商品的价格超出当前预算。";
                if (next==Check.STOCK) {
                    int maximum = checked.stream().mapToInt(Offer::packs).max().orElse(0);
                    reason = "需要同款 " + filter.quantity() + " 包，候选商品最多仅有 " + maximum + " 包库存。";
                    if (!checkActivity && checked.size()==1)
                        reason += "按普通价计，这些商品合计 " + total(checked.getFirst(),filter.quantity()).toPlainString() + " 元。";
                }
                return stop("empty", reason + "要调整条件吗？", trace);
            }
            candidates = rows.stream().map(Offer::sku).toList();
        }
        if (checkActivity) return promotionReply(filter,inStock,rule,activityUnavailable,trace);
        // A later price check must not replace a freshly verified quantity with the startup snapshot.
        var eligibleSkus = Set.copyOf(candidates);
        rows = inStock.stream().filter(row -> eligibleSkus.contains(row.sku()) && within(row.price(),filter.budget())
            && within(total(row,filter.quantity()),filter.totalBudget())).toList();
        if (rows.isEmpty()) return stop("empty","候选商品的价格超出当前预算。",trace);
        Map<String,BigDecimal> totals = new LinkedHashMap<>();
        for (Offer row : rows) totals.put(row.sku(), total(row,filter.quantity()));
        trace.add("完成 · 已核实购买数量及合计");
        return new Guide.Reply("products","本店有 " + rows.size() + " 款可按同款 "
            + filter.quantity() + " 包购买。", rows,List.of(),filter.quantity(),totals,trace);
    }

    private static Guide.Reply promotionReply(Filter filter, List<Offer> inStock,
                                              Optional<Promotions.Rule> rule, boolean unavailable, List<String> trace) {
        List<Offer> matches = new ArrayList<>();
        Map<String,BigDecimal> totals = new LinkedHashMap<>();
        Map<String,Quote> quotes = new LinkedHashMap<>();
        BigDecimal lowestPayable = null;
        for (Offer row : inStock) {
            BigDecimal price = row.price();
            BigDecimal quantity = BigDecimal.valueOf(filter.quantity());
            BigDecimal regular = price.multiply(quantity);
            var applicable = rule.filter(r -> r.sku().equals(row.sku()));
            BigDecimal discount = applicable.map(r -> r.discount().min(regular)).orElse(BigDecimal.ZERO);
            BigDecimal payable = regular.subtract(discount);
            lowestPayable = lowestPayable==null ? payable : lowestPayable.min(payable);
            boolean fits = within(payable,filter.totalBudget())
                && (filter.budget()==null || payable.compareTo(filter.budget().multiply(quantity))<=0);
            if (fits) {
                matches.add(row);
                totals.put(row.sku(),payable);
            }
            if (fits || unavailable) {
                quotes.put(row.sku(),new Quote(row.name(),regular,applicable.map(Promotions.Rule::title).orElse(null),
                    unavailable ? null : discount,unavailable ? null : payable,fits));
            }
        }
        String message;
        if (unavailable) {
            message = "优惠待确认。按已核实的普通价，有 " + matches.size() + " 款符合当前购买条件。";
        } else {
            message = matches.isEmpty() ? "本店核验活动后没有符合当前预算的有货商品。"
                : "本店核验活动后有 " + matches.size() + " 款有货商品符合当前购买条件。";
        }
        if (!unavailable && matches.isEmpty() && lowestPayable!=null && filter.totalBudget()!=null
                && lowestPayable.compareTo(filter.totalBudget())>0) {
            message += "同款 " + filter.quantity() + " 包最低合计 " + lowestPayable.toPlainString()
                + " 元，超出总预算 " + lowestPayable.subtract(filter.totalBudget()).toPlainString() + " 元。需要调整预算吗？";
        }
        trace.add("完成 · 复核购买数量及预算");
        return new Guide.Reply(matches.isEmpty() ? "empty" : "products",message,matches,List.of(),
            filter.quantity(),totals,trace,quotes);
    }

    private static BigDecimal total(Offer row, int quantity) {
        return row.price().multiply(BigDecimal.valueOf(quantity));
    }

    private static boolean within(BigDecimal value, BigDecimal limit) {
        return limit==null || value.compareTo(limit)<=0;
    }

    private static long remainingMillis(long deadline) {
        return TimeUnit.NANOSECONDS.toMillis(deadline-System.nanoTime());
    }

    private static String label(Check check) {
        return switch (check) {
            case PRICE -> "价格核验";
            case STOCK -> "库存核验";
            case PROMOTION -> "活动核验";
        };
    }

    private static Guide.Reply limited(List<String> trace) {
        return stop("planning_limit","已达到本轮步骤或耗时上限，核验未完成。请重试。",trace);
    }

    private static Guide.Reply stop(String type,String text,List<String> trace) {
        trace.add("停止 · " + text);
        return new Guide.Reply(type,text,List.of(),List.of(),null,Map.of(),trace);
    }
}
