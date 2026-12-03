package com.yu.babycare.agent;

import com.yu.babycare.agent.LanguageModel.*;
import com.yu.babycare.auth.StoreSecurity.Store;
import com.yu.babycare.catalog.Catalog;
import com.yu.babycare.catalog.Catalog.Filter;

import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * 售后复核定位：把已展示的一款变成复核草稿信号 / Locate a shown item for an after-sales review draft.
 *
 * <p>复核不重新检索、也不合并本轮条件，只在上一轮展示列表里定位一款。它只负责选出 SKU 并声明
 * {@code review_draft}；草稿内容（原问、诉求、报价）由会话层按历史补齐，写入与确认另在售后模块。
 * Review never re-queries or merges this turn's conditions; it only locates one item in the
 * previously shown list. It selects the SKU and signals {@code review_draft}; the conversation
 * layer fills the draft from history, and persistence/confirmation live in the after-sales module.
 */
@Component
final class ReviewLocator {
    private final Catalog catalog;

    ReviewLocator(Catalog catalog) {
        this.catalog = catalog;
    }

    /**
     * 生成复核草稿信号或定位追问 / Produce the review-draft signal or a location clarification.
     *
     * @param question  原话 / the question
     * @param store     当前门店 / the current store
     * @param context   上一轮上下文 / previous context
     * @param mentioned 原话提到的品牌 / brands mentioned
     * @param plan      本轮解析建议 / this turn's plan
     * @return {@code review_draft} 或 {@code clarify} 结果 / a {@code review_draft} or {@code clarify} result
     */
    Guide.Result answer(String question, Store store, Context context, Set<String> mentioned, Plan plan) {
        Filter previous = context.conditions();
        var displayed = context.displayedSkus();
        String selected = locate(question, context, mentioned, plan.reference());
        if (selected == null || !displayed.contains(selected))
            return Guide.clarifySelection(previous, displayed.size(), true);
        // 原话带品牌时，品牌还必须能唯一匹配本店一款，否则视为定位不清。
        // When a brand is mentioned, it must uniquely match one store item, else the target is unclear.
        if (!brandMatchesUniquely(store, mentioned, selected))
            return Guide.clarifySelection(previous, displayed.size(), true);
        return new Guide.Result(
                previous.select(selected),
                Guide.Reply.message("review_draft", "请核对复核草稿，确认后提交给本店售后。"));
    }

    /** 依次按本轮指代、上一轮选中、单款默认确定 SKU；无法唯一定位时返回 {@code null}。 / Resolve the SKU by reference, prior selection, then single item; null when ambiguous. */
    private String locate(String question, Context context, Set<String> mentioned, Reference parsed) {
        var displayed = context.displayedSkus();
        var reference = Guide.reference(question, parsed, mentioned, false);
        String selected = context.conditions().selectedSku();
        if (reference == null)
            return selected != null || displayed.size() != 1 ? selected : displayed.getFirst();
        return switch (reference.kind()) {
            case POSITION -> {
                Integer position = reference.position();
                yield position == null || position < 1 || position > displayed.size()
                        ? null
                        : displayed.get(position - 1);
            }
            case CURRENT -> {
                if (selected == null && displayed.size() == 1) selected = displayed.getFirst();
                yield selected;
            }
            case NEW_LIST -> null;
        };
    }

    /** 提及品牌是否唯一且属于本店 / Whether the mentioned brand is unique and present in this store. */
    private boolean brandMatchesUniquely(Store store, Set<String> mentioned, String selected) {
        if (mentioned.isEmpty()) return true;
        var brands = new Filter(null, null, null, false, mentioned, Set.of(), null, null, null, null, selected);
        return mentioned.size() == 1 && !catalog.search(store, brands).isEmpty();
    }
}
