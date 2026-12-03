package com.yu.babycare.agent;

import com.yu.babycare.catalog.Catalog;
import com.yu.babycare.catalog.StoreStockMode;

import tools.jackson.databind.ObjectMapper;

/**
 * 工具执行上下文 / Execution context shared by tools.
 *
 * <p>把一轮内所有工具需要的依赖与状态收在一处：本轮状态、句柄登记、门店目录、核价器、
 * 同款核验、库存模式、追踪与 JSON。工具之间不互相持有引用。
 * Collects what every tool needs for one turn: turn state, handle registry, store catalog,
 * quote engine, same-SKU verification, stock mode, tracing and JSON. Tools do not hold each
 * other.
 */
final class ToolContext {
    final TurnState state;
    final HandleRegistry registry;
    final Catalog catalog;
    final ShoppingQuotes quotes;
    final PurchasePlanner purchases;
    final StoreStockMode mode;
    final TurnTracer tracer;
    final ObjectMapper json;

    ToolContext(
            TurnState state,
            HandleRegistry registry,
            Catalog catalog,
            ShoppingQuotes quotes,
            PurchasePlanner purchases,
            StoreStockMode mode,
            TurnTracer tracer,
            ObjectMapper json) {
        this.state = state;
        this.registry = registry;
        this.catalog = catalog;
        this.quotes = quotes;
        this.purchases = purchases;
        this.mode = mode;
        this.tracer = tracer;
        this.json = json;
    }

    long remaining() {
        return state.remaining();
    }
}
