package com.yu.babycare.agent;

import static com.yu.babycare.agent.ShoppingState.Consent.*;

import com.yu.babycare.agent.LanguageModel.*;
import com.yu.babycare.catalog.Catalog.*;

import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 一轮对话的“目标归约”结果 / One immutable reduction of the router's proposed slots per turn.
 *
 * <p>把路由计划、历史条件和顾客原话合并成三样东西：检索条件 {@link Filter}、跨轮顾客约束
 * {@link ShoppingState}、以及本轮点名的品牌。它不查库、不调模型，只做纯函数式的合并与校验，
 * 因此可以单独测试。
 * Merges the routing plan, previous conditions and raw question into three things: the search
 * {@link Filter}, cross-turn customer constraints {@link ShoppingState}, and the brands named this
 * turn. It performs no I/O and no model calls, only pure merging and validation, so it is easy to
 * test in isolation.
 *
 * @param filter          合并后的检索条件 / merged search filter
 * @param state           跨轮顾客约束（换牌、混牌、最低保留）/ cross-turn customer constraints
 * @param namedBrands     本轮原话点名的品牌 / brands named in this turn's raw question
 * @param namedComparison 是否属于“点名两个品牌做比较”/ whether the customer named two brands to compare
 */
record ShoppingGoal(
        Filter filter, ShoppingState state, Set<String> namedBrands, boolean namedComparison) {
    /** 归约或校验失败；错误码会直接反馈给模型或变成追问 / Reduction or validation failure; the code is fed back to the model or becomes a clarification. */
    static final class Invalid extends RuntimeException {
        Invalid(String reason) {
            super(reason);
        }
    }

    /** 断言失败即抛 {@link Invalid}，调用方用错误码决定纠正还是收束 / Assert or throw {@link Invalid}; callers use the code to correct or stop. */
    static void require(boolean valid, String error) {
        if (!valid) throw new Invalid(error);
    }

    /**
     * 证据是否逐字出现在原话里 / Whether the evidence appears literally in the question.
     *
     * <p>忽略空白和大小写，但不做同义改写；这是“授权只能来自原话”的第一道闸门。
     * Whitespace and case are ignored, but no paraphrase is accepted; this is the first gate for
     * "consent may only come from the raw question".
     */
    static boolean cited(String question, String evidence) {
        if (evidence == null || evidence.isBlank()) return false;
        String normalized = question.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        return normalized.contains(evidence.replaceAll("\\s+", "").toLowerCase(Locale.ROOT));
    }

    /**
     * 把路由计划归约成本轮目标 / Reduce the routing plan into this turn's goal.
     *
     * <p>处理顺序：合并条件 → “各一包”补包数 → 判断是否重置状态 → 校验金额 → 处理追加预算 →
     * 从原话识别换牌/混牌/拒绝 → 产出不可变目标。
     * Order: merge conditions, fill "one pack each", decide whether to reset state, validate
     * amounts, apply extra budget, infer consent/refusal from the raw question, then build the
     * immutable goal.
     */
    static ShoppingGoal from(String question, Context context, Plan plan, Set<String> named) {
        Filter f = Guide.merge(context.conditions(), plan, question);
        if (f.quantity() == null
                && plan.intent() == Intent.COMPARE
                && named.size() >= 2
                && question.matches(".*(各[一1]包|一包.{1,16}[加和与＋].{0,8}一包).*")) {
            f =
                    new Filter(
                            f.category(),
                            f.size(),
                            f.budget(),
                            f.inStock(),
                            f.brands(),
                            f.excluded(),
                            2,
                            f.totalBudget(),
                            f.pendingBudget(),
                            f.promotions(),
                            f.selectedSku(),
                            f.brandChoice());
        }
        // 品类/尺码/品牌变了，或明确要求清空品牌，就丢掉上一轮的授权状态，避免旧授权污染新条件。
        // If category, size or brands changed, or brands were explicitly cleared, drop last turn's consent state.
        boolean reset =
                !Objects.equals(f.category(), context.conditions().category())
                        || !Objects.equals(f.size(), context.conditions().size())
                        || !f.brands().equals(context.conditions().brands())
                        || (plan.clear() != null && plan.clear().contains("brands"));
        ShoppingState state =
                reset || context.shopping() == null ? ShoppingState.empty() : context.shopping();
        require(f.quantity() == null || f.quantity() > 0, "MISSING_QUANTITY");
        require(
                !Guide.invalidAmount(f.budget()) && !Guide.invalidAmount(f.totalBudget()),
                "BUDGET_SCOPE");
        BigDecimal extra = plan.basket() == null ? null : plan.basket().extraTotal();
        if (extra != null) {
            BigDecimal old = context.conditions().totalBudget();
            require(
                    old != null
                            && plan.totalBudget() == null
                            && plan.budget() == null
                            && !Guide.invalidAmount(extra)
                            && !Guide.invalidAmount(old.add(extra)),
                    "BUDGET_SCOPE");
            f = copy(f, f.brands(), f.brandChoice(), old.add(extra), null);
        }
        // “保留/留一包/至少”才算保留原牌；单纯说“最好某牌”只是偏好，会重置为无授权。
        // Only "keep/retain/at least" counts as retention; a mere preference resets consent.
        if ((plan.brandChoice() == BrandChoice.REQUIRE_ORIGINAL
                        && !question.matches(".*(保留|留一包|至少).*"))
                || plan.brandChoice() == BrandChoice.SIZE_ONLY)
            state = new ShoppingState(NO, NO, null, 0, null, null, null);
        if (plan.brandChoice() == BrandChoice.ALLOW_ALTERNATIVE
                && permitsSubstitution(question, question))
            state =
                    new ShoppingState(
                            YES,
                            state.mix(),
                            state.minimumBrand(),
                            state.minimumPacks(),
                            null,
                            null,
                            null);
        // 明确拒绝优先于模型给出的同意：原话说“不换牌”，就覆盖任何 YES。
        // Explicit refusal overrides model consent: "no substitution" beats any YES.
        if (deniesSubstitution(question))
            state =
                    new ShoppingState(
                            NO,
                            state.mix(),
                            state.minimumBrand(),
                            state.minimumPacks(),
                            null,
                            null,
                            null);
        if (deniesMix(question))
            state =
                    new ShoppingState(
                            state.substitute(),
                            NO,
                            state.minimumBrand(),
                            state.minimumPacks(),
                            null,
                            null,
                            null);
        return new ShoppingGoal(
                f, state, named, plan.intent() == Intent.COMPARE && named.size() >= 2);
    }

    /**
     * 应用模型提出的品牌条件增量 / Apply the model's proposed brand-edit delta.
     *
     * <p>这是全类最敏感的方法：任何换牌/混牌同意都必须有原话证据；最低保留包数必须能在
     * 原话里匹配到“留/至少 N 包”的字面表达。校验不过就抛错，绝不“先信模型再说”。
     * This is the most sensitive method: every substitute/mix consent needs literal evidence, and
     * a minimum retention must match a literal "keep/at least N packs" phrase. Failures throw;
     * the model is never trusted first.
     */
    ShoppingGoal edit(ShoppingBrain.BrandEdit edit, String question) {
        if (edit == null) return this;
        require(cited(question, edit.evidence()), "INVALID_CONSENT_EVIDENCE");
        String minimum = state.minimumBrand();
        int count = state.minimumPacks();
        var choice = filter.brandChoice();
        var mix = edit.mix() == null ? state.mix() : edit.mix();
        var substitute = edit.substitute() == null ? state.substitute() : edit.substitute();
        if (edit.mix() == YES && state.mix() != YES)
            require(permitsMix(question, edit.evidence()), "MIX_CONSENT_NEEDS_LITERAL_PERMISSION");
        if (edit.substitute() == YES && state.substitute() != YES)
            require(
                    permitsSubstitution(question, edit.evidence()),
                    "SUBSTITUTE_CONSENT_NEEDS_LITERAL_PERMISSION");
        if (edit.minimumPacks() != null || edit.minimumBrand() != null) {
            require(edit.minimumBrand() != null, "INVALID_BRAND_MINIMUM");
            var quantity =
                    Pattern.compile(
                                    "(?:至少|保留|留|必须有|起码)(?:要|买|有|带|保留|留)?\\s*(?:"
                                            + Pattern.quote(edit.minimumBrand())
                                            + "\\s*)?([0-9一二两三四五六七八九十]+)\\s*包")
                            .matcher(edit.evidence());
            require(
                    edit.minimumPacks() != null
                            && quantity.find()
                            && Guide.position(quantity.group(1)) == edit.minimumPacks(),
                    "MINIMUM_NEEDS_RETENTION_EVIDENCE");
            require(
                    edit.minimumBrand() != null
                            && namedBrands.contains(edit.minimumBrand())
                            && edit.evidence().contains(edit.minimumBrand())
                            && edit.minimumPacks() >= 1
                            && !filter.excluded().contains(edit.minimumBrand()),
                    "INVALID_BRAND_MINIMUM");
            count = edit.minimumPacks();
            require(
                    filter.quantity() == null || count <= filter.quantity(),
                    "CONFLICTING_CONDITIONS");
            minimum = edit.minimumBrand();
            // The old router has no per-basket minimum. A literal retention requirement narrows
            // the basket without converting the rest of the basket into an all-brand restriction.
            if (choice == BrandChoice.REQUIRE_ORIGINAL
                    && edit.evidence().matches(".*(至少|留|保留).*")
                    && !question.matches(".*(都要|全要|全部|只能|只要).*"))
                choice = BrandChoice.PREFER_ORIGINAL;
        }
        if (choice == BrandChoice.REQUIRE_ORIGINAL || choice == BrandChoice.SIZE_ONLY) {
            mix = NO;
            substitute = NO;
        }
        var updated =
                new ShoppingState(
                        substitute,
                        mix,
                        minimum,
                        count,
                        state.pending(),
                        state.pendingSkus(),
                        state.lastOperation());
        return new ShoppingGoal(
                copy(filter, filter.brands(), choice, filter.totalBudget(), filter.selectedSku()),
                updated,
                namedBrands,
                namedComparison);
    }

    /** 原话是否明确允许整单换牌；反问句和拒绝句一律不算 / Whether the raw text explicitly allows substitution; questions and refusals do not count. */
    private static boolean permitsSubstitution(String question, String evidence) {
        if (deniesSubstitution(question)
                || question.matches(".*(可以吗|可以么|行吗|行么|能不能|可不可以|换牌吗|换牌么).*")) return false;
        return evidence.matches(".*(换牌|替代|别的牌|其他牌|其它牌|别的品牌|其他品牌|品牌不限|不限品牌).*")
                && evidence.matches(".*(可以|同意|接受|愿意|允许|也行|都行|没问题|不限).*");
    }

    /** 原话是否明确拒绝换牌 / Whether the raw text explicitly refuses substitution. */
    private static boolean deniesSubstitution(String text) {
        return text.matches(".*(不换牌|不能换牌|不要换牌|不许换牌|不同意换|不接受替代|不接受其他|只能换尺码|只接受原牌).*");
    }

    /** 原话是否明确拒绝混牌 / Whether the raw text explicitly refuses mixing brands. */
    private static boolean deniesMix(String text) {
        return text.matches(".*(不混|不能混|不许混|不要混|不想混|不同意混|禁止混|只能同款).*");
    }

    /** 原话是否明确允许混牌；反问句和拒绝句一律不算 / Whether the raw text explicitly allows mixing; questions and refusals do not count. */
    private static boolean permitsMix(String question, String evidence) {
        if (deniesMix(question) || question.matches(".*(可以吗|可以么|行吗|行么|能不能|可不可以|混牌吗|混搭吗).*"))
            return false;
        return evidence.matches(".*(混牌|混搭|搭配|搭着|各一包|另一包.*(换|其他|别的)).*");
    }

    /** 复制筛选条件但替换品牌集合/品牌选择/总预算/选中款，避免可变对象泄漏 / Copy a filter while replacing selected fields, avoiding mutable aliasing. */
    static Filter copy(
            Filter f, Set<String> brands, BrandChoice choice, BigDecimal total, String sku) {
        return new Filter(
                f.category(),
                f.size(),
                f.budget(),
                f.inStock(),
                brands,
                f.excluded(),
                f.quantity(),
                total,
                f.pendingBudget(),
                f.promotions(),
                sku,
                choice);
    }

    /**
     * 生成查询候选时使用的条件 / Build the filter used when searching candidates.
     *
     * <p>比较场景下，如果顾客允许替代/混牌且不是点名比较，就临时去掉品牌限制，让替代品牌进入候选；
     * 原品牌限定和“只换尺码”则保持品牌过滤。
     * In comparisons, when substitution/mix is allowed and this is not a named comparison, the brand
     * restriction is temporarily dropped so alternatives can enter the candidate set. Original-only
     * and size-only requests keep the brand filter.
     */
    Filter candidates(boolean compare) {
        boolean originalOnly =
                filter.brandChoice() == BrandChoice.REQUIRE_ORIGINAL
                        || filter.brandChoice() == BrandChoice.SIZE_ONLY;
        boolean expand =
                compare
                        && !originalOnly
                        && !namedComparison
                        && (filter.brandChoice() != null
                                || state.minimumBrand() != null
                                || state.mix() == YES
                                || state.substitute() == YES);
        return copy(
                filter,
                expand ? Set.of() : filter.brands(),
                filter.brandChoice(),
                filter.totalBudget(),
                null);
    }
}
