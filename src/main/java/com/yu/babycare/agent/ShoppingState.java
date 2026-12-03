package com.yu.babycare.agent;

import java.util.List;
import java.util.Map;

/**
 * Customer constraints only. Prices, candidate handles and model messages expire after the turn.
 */
public record ShoppingState(
        Consent substitute,
        Consent mix,
        String minimumBrand,
        int minimumPacks,
        String pending,
        List<String> pendingSkus,
        String lastOperation,
        List<Map<String, Integer>> previousBaskets) {
    public ShoppingState(
            Consent substitute,
            Consent mix,
            String minimumBrand,
            int minimumPacks,
            String pending,
            List<String> pendingSkus,
            String lastOperation) {
        this(
                substitute,
                mix,
                minimumBrand,
                minimumPacks,
                pending,
                pendingSkus,
                lastOperation,
                List.of());
    }

    public enum Consent {
        UNKNOWN,
        YES,
        NO
    }

    public ShoppingState {
        substitute = substitute == null ? Consent.UNKNOWN : substitute;
        mix = mix == null ? Consent.UNKNOWN : mix;
        previousBaskets =
                previousBaskets == null
                        ? List.of()
                        : previousBaskets.stream().map(Map::copyOf).toList();
        pendingSkus = pendingSkus == null ? List.of() : List.copyOf(pendingSkus);
    }

    static ShoppingState empty() {
        return new ShoppingState(null, null, null, 0, null, null, null);
    }

    /** 只改同意位、保留最低保留，并丢弃本轮临时字段 / Change consent only, keep the minimum-retention fields and drop this turn's transient fields. */
    ShoppingState withConsent(Consent substitute, Consent mix) {
        return new ShoppingState(
                substitute, mix, minimumBrand, minimumPacks, null, null, null);
    }

    ShoppingState end(
            String operation,
            String reason,
            List<String> displayed,
            List<Map<String, Integer>> baskets) {
        return new ShoppingState(
                substitute, mix, minimumBrand, minimumPacks, reason, displayed, operation, baskets);
    }
}
