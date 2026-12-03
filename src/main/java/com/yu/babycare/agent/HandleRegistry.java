package com.yu.babycare.agent;

import com.yu.babycare.catalog.Catalog.Offer;

import java.util.*;

/**
 * 一轮内由服务端签发的引用 / Server-issued handles valid for one turn.
 *
 * <p>模型只能引用这里登记过的编号。候选、列表、报价与篮子组成都只活一轮；任何一次
 * 库存复读都会按 SKU 精确作废，绝不把上一轮价格带进本轮。
 * The model may only reference handles registered here. Candidates, lists, quotes and basket
 * compositions live for one turn only; any stock re-read invalidates them precisely by SKU so a
 * previous turn's price never leaks into this one.
 */
final class HandleRegistry {
    private final String prefix;
    private int resultNumber;
    /** 服务端签发的候选引用 → 本轮读到的报价快照 / issued candidate handle → offer snapshot read this turn. */
    final Map<String, Offer> candidates = new LinkedHashMap<>();
    /** 已签发的列表结果编号 → 可直接展示的结果 / issued list handle → presentable result. */
    final Map<String, Guide.Result> lists = new LinkedHashMap<>();
    /** 报价编号 → 篮子包含的 SKU 与包数，用于按 SKU 精确作废 / quote handle → SKUs and packs for precise invalidation. */
    final Map<String, Map<String, Integer>> compositions = new LinkedHashMap<>();
    /** 已签发的报价编号 → 核价结果 / issued quote handle → pricing result. */
    final Map<String, ShoppingQuotes.Quoted> offers = new LinkedHashMap<>();
    /** 同参数工具结果缓存，避免模型重复同一查询 / tool-result cache for identical arguments. */
    final Map<String, Object> cache = new HashMap<>();

    HandleRegistry(String turnId) {
        this.prefix = turnId.substring(0, 8);
    }

    String candidateRef(String sku) {
        return prefix + "-" + sku;
    }

    String nextListRef() {
        return prefix + "/L" + resultNumber++;
    }

    String nextQuoteRef() {
        return prefix + "/Q" + resultNumber++;
    }

    /** 本轮重新读到库存后，上一份报价即使曾经成功也不再可信。/ Once stock is re-read, earlier quotes are no longer trustworthy. */
    void invalidateResults() {
        offers.clear();
        compositions.clear();
        lists.clear();
        cache.clear();
    }

    /** 单个 SKU 的库存复读只作废包含它的篮子 / A single-SKU re-read invalidates only baskets containing it. */
    void invalidateStock(String sku) {
        compositions.entrySet().removeIf(entry -> entry.getValue().containsKey(sku));
        offers.keySet().retainAll(compositions.keySet());
        lists.clear();
        cache.clear();
    }
}
