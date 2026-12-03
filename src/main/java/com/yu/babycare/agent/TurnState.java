package com.yu.babycare.agent;

import com.yu.babycare.agent.LanguageModel.*;
import com.yu.babycare.agent.ShoppingBrain.*;
import com.yu.babycare.auth.StoreSecurity.Store;
import com.yu.babycare.catalog.Catalog;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;

import org.slf4j.MDC;

import tools.jackson.databind.ObjectMapper;

import java.util.*;
import java.util.concurrent.TimeUnit;

/**
 * 一轮对话的可变状态 / Mutable state of one turn.
 *
 * <p>只保存“这一轮里会变的东西”：消息历史、当前目标、操作阶段、终态、预算计数和防重复集合。
 * 商品、库存、报价与结果编号在 {@link HandleRegistry}；跨轮只把约束写回
 * {@link ShoppingState}。
 * Holds only what changes inside one turn: message history, current goal, operation phase,
 * terminal state, budget counters and duplicate guards. Handles live in
 * {@link HandleRegistry}; across turns only constraints survive in {@link ShoppingState}.
 */
final class TurnState {
    final String question,
            id =
                    Optional.ofNullable(MDC.get("messageId"))
                            .orElseGet(() -> UUID.randomUUID().toString());
    final Store store;
    final Context context;
    final Set<String> unresolved;
    final boolean basketRequest;
    final boolean basicProduct;
    final DisplayReference reference;
    final List<ChatMessage> history = new ArrayList<>();
    final List<String> visibleTrace = new ArrayList<>();
    final long deadline;
    final Set<String> observations = new HashSet<>(),
            requests = new HashSet<>(),
            errors = new HashSet<>();
    ShoppingGoal goal;
    Operation operation;
    BrandEdit acceptedEdit;
    Guide.Result terminal;
    String pending;
    boolean reviewed;
    int calls = 1, tools, sequence;
    List<Map<String, Integer>> selectedBaskets = List.of();

    TurnState(
            String question,
            Store store,
            Context context,
            Plan plan,
            ShoppingGoal goal,
            long deadline,
            ObjectMapper json,
            Catalog catalog) {
        this.question = question;
        this.store = store;
        this.context = context;
        this.goal = goal;
        this.deadline = deadline;
        basketRequest =
                plan.intent() == Intent.MIXED_BASKET
                        || plan.intent() == Intent.CONTINUE_BASKET
                        || goal.namedComparison()
                        || (context.shopping() != null
                                && !context.shopping().previousBaskets().isEmpty()
                                && (question.contains("混")
                                        || question.contains("买法")
                                        || plan.basket() != null));
        basicProduct =
                (plan.intent() == Intent.PRODUCT
                                || plan.intent() == Intent.PRODUCT_POLICY
                                || plan.intent() == Intent.RECOMMEND_SIZE)
                        && plan.basket() == null
                        && !basketRequest;
        unresolved = new LinkedHashSet<>(goal.namedBrands());
        unresolved.removeAll(goal.filter().brands());
        unresolved.removeAll(goal.filter().excluded());
        if (plan.allow() != null) unresolved.removeAll(plan.allow());
        if (plan.basket() != null) unresolved.remove(plan.basket().otherBrand());
        var displayed = catalog.displayedProducts(store, context.displayedSkus());
        reference = new DisplayReference(question, displayed, context, plan);
        history.add(SystemMessage.from(ShoppingBrain.INSTRUCTIONS));
        history.add(
                UserMessage.from(
                        json.writeValueAsString(
                                Map.of(
                                        "原话",
                                        question,
                                        "本轮目标",
                                        goal.filter(),
                                        "约束",
                                        goal.state(),
                                        "解析建议",
                                        plan,
                                        "上轮追问",
                                        Objects.toString(context.pendingQuestion(), ""),
                                        "上轮展示顺序",
                                        context.displayedSkus(),
                                        "展示商品",
                                        displayed))));
    }

    /** 距本轮截止还剩多少毫秒 / Milliseconds left before the turn deadline. */
    long remaining() {
        return remainingMillis(deadline);
    }

    /**
     * 计算距截止时间还剩多少毫秒 / Milliseconds left before the deadline.
     *
     * <p>无期限时原样返回哨兵值；已过期则钳制到 0，避免出现负数。
     * Returns the sentinel when unbounded; clamps to 0 once expired to avoid negatives.
     *
     * @param deadline 截止时刻 / the deadline
     * @return 剩余毫秒或哨兵值 / remaining milliseconds or the sentinel
     */
    static long remainingMillis(long deadline) {
        return deadline == Long.MAX_VALUE ? Long.MAX_VALUE
            : Math.max(0, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
    }

    /** 从某个起点到现在的毫秒数 / Milliseconds elapsed since a start timestamp. */
    long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }
}
