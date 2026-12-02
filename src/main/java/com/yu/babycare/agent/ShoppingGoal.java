package com.yu.babycare.agent;

import static com.yu.babycare.agent.ShoppingState.Consent.*;

import com.yu.babycare.agent.LanguageModel.*;
import com.yu.babycare.catalog.Catalog.*;

import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;

/** One immutable reduction of the router's proposed slots per turn. */
record ShoppingGoal(
        Filter filter, ShoppingState state, Set<String> namedBrands, boolean namedComparison) {
    static final class Invalid extends RuntimeException {
        Invalid(String reason) {
            super(reason);
        }
    }

    static void require(boolean valid, String error) {
        if (!valid) throw new Invalid(error);
    }

    static boolean cited(String question, String evidence) {
        if (evidence == null || evidence.isBlank()) return false;
        String normalized = question.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        return normalized.contains(evidence.replaceAll("\\s+", "").toLowerCase(Locale.ROOT));
    }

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

    private static boolean permitsSubstitution(String question, String evidence) {
        if (deniesSubstitution(question)
                || question.matches(".*(可以吗|可以么|行吗|行么|能不能|可不可以|换牌吗|换牌么).*")) return false;
        return evidence.matches(".*(换牌|替代|别的牌|其他牌|其它牌|别的品牌|其他品牌|品牌不限|不限品牌).*")
                && evidence.matches(".*(可以|同意|接受|愿意|允许|也行|都行|没问题|不限).*");
    }

    private static boolean deniesSubstitution(String text) {
        return text.matches(".*(不换牌|不能换牌|不要换牌|不许换牌|不同意换|不接受替代|不接受其他|只能换尺码|只接受原牌).*");
    }

    private static boolean deniesMix(String text) {
        return text.matches(".*(不混|不能混|不许混|不要混|不想混|不同意混|禁止混|只能同款).*");
    }

    private static boolean permitsMix(String question, String evidence) {
        if (deniesMix(question) || question.matches(".*(可以吗|可以么|行吗|行么|能不能|可不可以|混牌吗|混搭吗).*"))
            return false;
        return evidence.matches(".*(混牌|混搭|搭配|搭着|各一包|另一包.*(换|其他|别的)).*");
    }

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
