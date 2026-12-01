package com.yu.babycare.agent;

import java.util.List;

/** Customer constraints only. Prices, candidate handles and model messages expire after the turn. */
public record ShoppingState(Consent substitute, Consent mix, String minimumBrand, int minimumPacks,
                            String pending, List<String> pendingSkus, String lastOperation) {
    public enum Consent { UNKNOWN, YES, NO }
    public ShoppingState {
        substitute = substitute == null ? Consent.UNKNOWN : substitute;
        mix = mix == null ? Consent.UNKNOWN : mix;
        pendingSkus = pendingSkus == null ? List.of() : List.copyOf(pendingSkus);
    }
    static ShoppingState empty() {
        return new ShoppingState(null,null,null,0,null,null,null);
    }
    ShoppingState end(String operation, String reason, List<String> displayed) {
        return new ShoppingState(substitute,mix,minimumBrand,minimumPacks,reason,displayed,operation);
    }
}
