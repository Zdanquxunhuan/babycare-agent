package com.yu.babycare.agent;

import com.yu.babycare.catalog.Catalog.Filter;
import com.yu.babycare.knowledge.Knowledge.Evidence;
import com.yu.babycare.catalog.Catalog.BrandChoice;
import java.util.List;
import java.util.Set;
import java.math.BigDecimal;

public interface LanguageModel {
    enum Intent { PRODUCT, PRODUCT_POLICY, REVIEW, REVIEW_POLICY, RECOMMEND_SIZE, COMPARE, MIXED_BASKET, CONTINUE_BASKET, KNOWLEDGE, RISK, OTHER }
    enum Scope { UNIT, TOTAL }
    enum Check { PRICE, STOCK, PROMOTION }
    enum ReferenceKind { POSITION, CURRENT, NEW_LIST }
    record Reference(ReferenceKind kind, Integer position) {}
    record BasketEdit(String consentPhrase, BigDecimal extraTotal, String otherBrand) {}
    record BasketMemory(boolean mixed, String otherBrand, String secondSku) {}
    record Plan(Intent intent, String store, String category, String size, BigDecimal budget,
                Boolean inStock, Set<String> brands, Set<String> exclude, Set<String> allow,
                Set<String> clear, String missingField, Integer quantity, BigDecimal totalBudget, Scope scope,
                Boolean promotions, Reference reference, String policyQuestion, BrandChoice brandChoice, BasketEdit basket) {
        public Plan(Intent intent,String store,String category,String size,BigDecimal budget,Boolean inStock,
                    Set<String> brands,Set<String> exclude,Set<String> allow,Set<String> clear,String missingField,
                    Integer quantity,BigDecimal totalBudget,Scope scope,Boolean promotions,Reference reference,
                    String policyQuestion,BrandChoice brandChoice) {
            this(intent,store,category,size,budget,inStock,brands,exclude,allow,clear,missingField,quantity,totalBudget,
                scope,promotions,reference,policyQuestion,brandChoice,null);
        }
        public Plan(Intent intent,String store,String category,String size,BigDecimal budget,Boolean inStock,
                    Set<String> brands,Set<String> exclude,Set<String> allow,Set<String> clear,String missingField,
                    Integer quantity,BigDecimal totalBudget,Scope scope,Boolean promotions,Reference reference,String policyQuestion) {
            this(intent,store,category,size,budget,inStock,brands,exclude,allow,clear,missingField,quantity,totalBudget,
                scope,promotions,reference,policyQuestion,null);
        }
        public Plan(Intent intent, String store, String category, String size, BigDecimal budget,
                    Boolean inStock, Set<String> brands, Set<String> exclude, Set<String> allow,
                    Set<String> clear, String missingField, Integer quantity, BigDecimal totalBudget, Scope scope,
                    Boolean promotions, Reference reference) {
            this(intent,store,category,size,budget,inStock,brands,exclude,allow,clear,missingField,
                quantity,totalBudget,scope,promotions,reference,null);
        }
        public Plan(Intent intent, String store, String category, String size, BigDecimal budget,
                    Boolean inStock, Set<String> brands, Set<String> exclude, Set<String> allow,
                    Set<String> clear, String missingField, Integer quantity, BigDecimal totalBudget, Scope scope,
                    Boolean promotions) {
            this(intent,store,category,size,budget,inStock,brands,exclude,allow,clear,missingField,
                quantity,totalBudget,scope,promotions,null);
        }
        public Plan(Intent intent, String store, String category, String size, BigDecimal budget,
                    Boolean inStock, Set<String> brands, Set<String> exclude, Set<String> allow,
                    Set<String> clear, String missingField, Integer quantity, BigDecimal totalBudget, Scope scope) {
            this(intent,store,category,size,budget,inStock,brands,exclude,allow,clear,missingField,
                quantity,totalBudget,scope,null);
        }
        public Plan(Intent intent, String store, String category, String size, BigDecimal budget,
                    Boolean inStock, Set<String> brands, Set<String> exclude, Set<String> allow,
                    Set<String> clear, String missingField) {
            this(intent, store, category, size, budget, inStock, brands, exclude, allow, clear, missingField,
                null, null, null);
        }
    }
    record Context(Filter conditions, String pendingQuestion, List<String> displayedSkus, String reviewQuestion, BasketMemory basket, ShoppingState shopping) {
        public Context(Filter conditions,String pendingQuestion,List<String> displayedSkus,String reviewQuestion,BasketMemory basket) {
            this(conditions,pendingQuestion,displayedSkus,reviewQuestion,basket,null);
        }
        public Context(Filter conditions,String pendingQuestion,List<String> displayedSkus,String reviewQuestion) {
            this(conditions,pendingQuestion,displayedSkus,reviewQuestion,null);
        }
        public Context(Filter conditions,String pendingQuestion,List<String> displayedSkus) {
            this(conditions,pendingQuestion,displayedSkus,null);
        }
        public Context {
            displayedSkus = displayedSkus == null ? List.of() : List.copyOf(displayedSkus);
        }
        public Context(Filter conditions, String pendingQuestion) { this(conditions,pendingQuestion,List.of()); }
    }
    Plan interpret(String question, String store, Context context, Set<String> mentionedBrands);
    default Plan interpret(String question, String store, Context context, Set<String> mentionedBrands, long timeoutMs) {
        return interpret(question, store, context, mentionedBrands);
    }
    String selectEvidence(String question, List<Evidence> evidence);
    Check firstCheck(Filter conditions, int candidates, long remainingMillis);
}
