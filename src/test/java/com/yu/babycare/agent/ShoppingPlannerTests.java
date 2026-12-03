package com.yu.babycare.agent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.yu.babycare.GuideHttpTestClient;
import com.yu.babycare.agent.LanguageModel.*;
import com.yu.babycare.catalog.Catalog.BrandChoice;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.*;
import dev.langchain4j.model.chat.response.ChatResponse;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;

@ActiveProfiles("default")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "babycare.demo-password=guide-test",
            "babycare.ops-password=ops-test",
            "BABYCARE_DIRECT_REVIEW_PASSWORD=direct-review-test",
            "BABYCARE_FRANCHISE_REVIEW_PASSWORD=franchise-review-test",
            "spring.datasource.url=jdbc:h2:mem:shopping;MODE=PostgreSQL"
        })
class ShoppingPlannerTests extends GuideHttpTestClient {
    @MockitoBean LanguageModel router;
    @MockitoBean ShoppingBrain brain;
    @TempDir static Path temp;
    final Queue<Function<JsonNode, ToolExecutionRequest>> steps = new ArrayDeque<>();

    @DynamicPropertySource
    static void inventory(DynamicPropertyRegistry r) {
        r.add("babycare.stock-source", () -> temp.resolve("inventory.json").toString());
    }

    @BeforeEach
    void start() throws Exception {
        var fixture = json.readTree(Files.readString(Path.of("fixtures/catalog-demo.json")));
        for (var row : fixture.path("products"))
            if (row.path("sku").asString().equals("DEMO-008"))
                for (var price : row.path("store_offers"))
                    if (price.path("store_id").asString().equals("STORE-01"))
                        ((tools.jackson.databind.node.ObjectNode) price).put("available_packs", 1);
        Files.writeString(temp.resolve("inventory.json"), json.writeValueAsString(fixture));
        login("direct");
        when(brain.next(
                        anyList(),
                        anyLong(),
                        any(),
                        any()))
                .thenAnswer(
                        call -> {
                            List<ChatMessage> history = call.getArgument(0);
                            JsonNode observation =
                                    history.getLast() instanceof ToolExecutionResultMessage m
                                            ? json.readTree(m.text())
                                            : null;
                            return ChatResponse.builder()
                                    .aiMessage(AiMessage.from(steps.remove().apply(observation)))
                                    .build();
                        });
    }

    @AfterEach
    void complete() {
        assertTrue(steps.isEmpty());
    }

    ToolExecutionRequest action(String name, Map<String, ?> args) {
        return ToolExecutionRequest.builder()
                .id(UUID.randomUUID().toString())
                .name(name)
                .arguments(json.writeValueAsString(args))
                .build();
    }

    void route(Plan parsed) {
        when(router.interpret(anyString(), eq("STORE-01"), any(), anySet(), anyLong()))
                .thenReturn(parsed);
    }

    Plan plan(
            Intent intent,
            Set<String> brands,
            BigDecimal cap,
            BrandChoice choice,
            BasketEdit edit) {
        return new Plan(
                intent, null, "纸尿裤", "L", null, true, brands, null, null, null, null, 2, cap, null,
                false, null, null, choice, edit);
    }

    void compare(String question, Map<String, ?> edit, boolean both) {
        steps.add(
                o ->
                        action(
                                "SEARCH_PRODUCTS",
                                Map.of(
                                        "operation",
                                        "COMPARE",
                                        "evidence",
                                        question,
                                        "change",
                                        edit)));
        steps.add(
                o -> {
                    var candidates = o.path("result").path("candidates");
                    String a =
                            candidates.propertyNames().stream()
                                    .filter(s -> s.endsWith("DEMO-003"))
                                    .findFirst()
                                    .orElseThrow();
                    String b =
                            candidates.propertyNames().stream()
                                    .filter(s -> s.endsWith("DEMO-008"))
                                    .findFirst()
                                    .orElseThrow();
                    var pair =
                            Map.of(
                                    "lines",
                                    List.of(
                                            Map.of("candidate", b, "packs", 1),
                                            Map.of("candidate", a, "packs", 1)));
                    var single = Map.of("lines", List.of(Map.of("candidate", a, "packs", 2)));
                    return action(
                            "QUOTE_CANDIDATES",
                            Map.of("baskets", both ? List.of(single, pair) : List.of(pair)));
                });
        steps.add(
                o ->
                        action(
                                "FINALIZE",
                                Map.of(
                                        "results",
                                        o.path("result").path("quotes").propertyNames())));
    }

    @Test
    void comparesAndCarriesMinimumAcrossRelativeBudget() throws Exception {
        String first = "两包 L 码纸尿裤，一共最多220元，最好绒朵，换牌、混牌都可以";
        route(
                plan(
                        Intent.PRODUCT,
                        Set.of("绒朵"),
                        new BigDecimal("220"),
                        BrandChoice.ALLOW_ALTERNATIVE,
                        null));
        compare(first, Map.of("mix", "YES", "substitute", "YES", "evidence", "换牌、混牌都可以"), true);
        var result = ask(first);
        assertEquals("basket_comparison", result.path("type").asString(), result::toString);
        assertTrue(result.path("text").asString().contains("相差 13 元"));
        String keep = "必须留一包绒朵";
        route(plan(Intent.PRODUCT, null, null, null, null));
        compare(keep, Map.of("minimumBrand", "绒朵", "minimumPacks", 1, "evidence", keep), false);
        assertTrue(ask(keep).path("text").asString().contains("超预算 5 元"));
        var delta = new BasketEdit(null, BigDecimal.TEN, null);
        route(plan(Intent.CONTINUE_BASKET, null, null, null, delta));
        steps.add(
                o ->
                        action(
                                "SEARCH_PRODUCTS",
                                Map.of("operation", "COMPARE", "evidence", "再加10块")));
        steps.add(
                o -> {
                    var refs = o.path("result").path("candidates").propertyNames();
                    var lines =
                            refs.stream()
                                    .filter(s -> s.endsWith("DEMO-003") || s.endsWith("DEMO-008"))
                                    .map(s -> Map.of("candidate", s, "packs", 1))
                                    .toList();
                    return action(
                            "QUOTE_CANDIDATES", Map.of("baskets", List.of(Map.of("lines", lines))));
                });
        steps.add(
                o ->
                        action(
                                "FINALIZE",
                                Map.of(
                                        "results",
                                        o.path("result").path("quotes").propertyNames())));
        assertTrue(ask("那最多再加10块").path("text").asString().contains("预算余 5 元"));
    }

    @Test
    void recoversARefinedListAfterTwoInvalidModelActions() throws Exception {
        var p =
                new Plan(
                        Intent.PRODUCT,
                        null,
                        "纸尿裤",
                        null,
                        null,
                        true,
                        null,
                        null,
                        null,
                        null,
                        null,
                        2,
                        null,
                        null,
                        false,
                        null,
                        null,
                        null,
                        null);
        route(p);
        steps.add(
                o ->
                        action(
                                "SEARCH_PRODUCTS",
                                Map.of("operation", "REFINE_LIST", "evidence", "两包")));
        steps.add(
                o ->
                        action(
                                "FINALIZE",
                                Map.of(
                                        "results",
                                        List.of(o.path("result").path("resultId").asString()))));
        ask("买两包纸尿裤");
        route(plan(Intent.PRODUCT, null, null, null, null));
        for (int i = 0; i < 2; i++)
            steps.add(
                    o ->
                            action(
                                    "CHECK_STOCK",
                                    Map.of(
                                            "operation",
                                            "SELECT_ITEM",
                                            "evidence",
                                            "L码",
                                            "phrase",
                                            "L码")));
        var reply = ask("要L码的");
        assertEquals("products", reply.path("type").asString());
        assertEquals(2, reply.path("quantity").asInt());
        assertEquals(3, reply.path("products").size()); // the test fixture has one pack of DEMO-008
        assertTrue(reply.path("trace").toString().contains("执行器收束"));
    }

    @Test
    void unrelatedStockCheckPreservesVerifiedBasketAtStepLimit() throws Exception {
        String question = "两包L码纸尿裤，最好绒朵，换牌、混牌都可以";
        route(plan(Intent.PRODUCT, Set.of("绒朵"), null, BrandChoice.ALLOW_ALTERNATIVE, null));
        steps.add(
                o ->
                        action(
                                "SEARCH_PRODUCTS",
                                Map.of(
                                        "operation",
                                        "COMPARE",
                                        "evidence",
                                        question,
                                        "change",
                                        Map.of(
                                                "mix",
                                                "YES",
                                                "substitute",
                                                "YES",
                                                "evidence",
                                                "换牌、混牌都可以"))));
        var unrelated = new java.util.concurrent.atomic.AtomicReference<String>();
        var refsBySku = new java.util.concurrent.atomic.AtomicReference<Map<String, String>>();
        steps.add(
                o -> {
                    var refs = o.path("result").path("candidates").propertyNames();
                    unrelated.set(
                            refs.stream()
                                    .filter(ref -> ref.endsWith("DEMO-013"))
                                    .findFirst()
                                    .orElseThrow());
                    var bySku = new HashMap<String, String>();
                    for (String ref : refs) bySku.put(ref.substring(ref.indexOf('-') + 1), ref);
                    refsBySku.set(bySku);
                    String single =
                            refs.stream()
                                    .filter(ref -> ref.endsWith("DEMO-003"))
                                    .findFirst()
                                    .orElseThrow();
                    return action(
                            "QUOTE_CANDIDATES",
                            Map.of(
                                    "baskets",
                                    List.of(
                                            Map.of(
                                                    "lines",
                                                    List.of(
                                                            Map.of(
                                                                    "candidate",
                                                                    single,
                                                                    "packs",
                                                                    2))))));
                });
        steps.add(o -> action("CHECK_STOCK", Map.of("candidate", unrelated.get())));
        // 用 4 次互不依赖的库存核验填满 7 步预算，验证收束仍保留已核验报价。
        // Fill the 7-step budget with independent stock checks; wrap-up must keep the verified quote.
        for (String sku : List.of("DEMO-008", "DEMO-018", "DEMO-023"))
            steps.add(
                    o ->
                            action(
                                    "CHECK_STOCK",
                                    Map.of("candidate", refsBySku.get().get(sku))));
        var reply = ask(question);
        assertEquals("basket_comparison", reply.path("type").asString());
        assertTrue(reply.path("text").asString().contains("212 元"));
        assertTrue(reply.path("trace").toString().contains("执行器收束"));
    }

    @Test
    void omittedBrandRequiresClarificationBeforeShowingProducts() throws Exception {
        route(plan(Intent.PRODUCT, null, null, null, null));
        steps.add(
                o ->
                        action(
                                "SEARCH_PRODUCTS",
                                Map.of("operation", "REFINE_LIST", "evidence", "绒朵")));
        steps.add(
                o -> {
                    assertEquals("UNRESOLVED_BRAND", o.path("result").path("error").asString());
                    return action("ASK_CLARIFICATION", Map.of("reason", "UNRESOLVED_BRAND"));
                });
        var reply = ask("两包L码纸尿裤，只看绒朵");
        assertEquals("clarify", reply.path("type").asString());
        assertTrue(reply.path("products").isEmpty());
    }

    @Test
    void cannotTurnARefusalIntoConsentByQuotingPartOfIt() {
        var plan = plan(Intent.PRODUCT, Set.of("绒朵"), null, BrandChoice.PREFER_ORIGINAL, null);
        var ctx = new Context(com.yu.babycare.catalog.Catalog.Filter.empty(), null);
        String question = "绒朵不够就算了，不要混牌";
        var goal = ShoppingGoal.from(question, ctx, plan, Set.of("绒朵"));
        var edit = new ShoppingBrain.BrandEdit(null, ShoppingState.Consent.YES, null, null, "混牌");
        assertThrows(ShoppingGoal.Invalid.class, () -> goal.edit(edit, question));
        assertEquals(ShoppingState.Consent.NO, goal.state().mix());
    }

    @Test
    void askingAboutSubstitutionDoesNotAuthorizeIt() {
        var ctx = new Context(com.yu.babycare.catalog.Catalog.Filter.empty(), null);
        var proposed =
                plan(Intent.PRODUCT, Set.of("绒朵"), null, BrandChoice.ALLOW_ALTERNATIVE, null);
        String question = "绒朵没货可以换牌吗";
        var goal = ShoppingGoal.from(question, ctx, proposed, Set.of("绒朵"));
        assertNotEquals(ShoppingState.Consent.YES, goal.state().substitute());
        assertThrows(
                ShoppingGoal.Invalid.class,
                () ->
                        goal.edit(
                                new ShoppingBrain.BrandEdit(
                                        ShoppingState.Consent.YES, null, null, null, "可以换牌"),
                                question));
    }

    @Test
    void brandMinimumMustMatchTheRetainedPacksRatherThanTheTotal() {
        var ctx = new Context(com.yu.babycare.catalog.Catalog.Filter.empty(), null);
        var plan = plan(Intent.PRODUCT, Set.of("绒朵"), null, BrandChoice.PREFER_ORIGINAL, null);
        String question = "总共两包，必须留一包绒朵";
        var goal = ShoppingGoal.from(question, ctx, plan, Set.of("绒朵"));
        assertThrows(
                ShoppingGoal.Invalid.class,
                () ->
                        goal.edit(
                                new ShoppingBrain.BrandEdit(null, null, "绒朵", 2, question),
                                question));
        assertEquals(
                1,
                goal.edit(new ShoppingBrain.BrandEdit(null, null, "绒朵", 1, question), question)
                        .state()
                        .minimumPacks());
    }

    @Test
    void recoversFromWrongReferenceAndRejectsForeignQuote() throws Exception {
        route(plan(Intent.PRODUCT, null, null, null, null));
        steps.add(
                o ->
                        action(
                                "CHECK_STOCK",
                                Map.of(
                                        "operation",
                                        "SELECT_ITEM",
                                        "evidence",
                                        "L码",
                                        "phrase",
                                        "L码")));
        steps.add(
                o -> {
                    assertEquals("NO_RESOLVABLE_ITEM", o.path("result").path("error").asString());
                    return action(
                            "SEARCH_PRODUCTS",
                            Map.of(
                                    "operation",
                                    "REFINE_LIST",
                                    "working",
                                    Map.of(
                                            "goal",
                                            "筛选",
                                            "observation",
                                            o.path("observation").asString())));
                });
        steps.add(
                o ->
                        action(
                                "FINALIZE",
                                Map.of(
                                        "results",
                                        List.of(o.path("result").path("resultId").asString()))));
        var reply = ask("买两包L码纸尿裤");
        assertEquals(2, reply.path("quantity").asInt());
        assertEquals(3, reply.path("products").size());
        steps.add(
                o ->
                        action(
                                "FINALIZE",
                                Map.of(
                                        "operation",
                                        "COMPARE",
                                        "evidence",
                                        "上次",
                                        "results",
                                        List.of("old/Q0"))));
        steps.add(o -> action("FINALIZE", Map.of("results", List.of("old/Q0"))));
        assertEquals("planning_limit", ask("上次的呢").path("type").asString());
    }

    private static Plan tailoredPlan(
            Intent intent,
            Integer quantity,
            BigDecimal budget,
            BigDecimal totalBudget,
            Scope scope,
            BasketEdit basket) {
        return new Plan(
                intent, null, "纸尿裤", "L", budget, true, null, null, null, null, null, quantity,
                totalBudget, scope, false, null, null, null, basket);
    }

    @Test
    void nonPositivePackCountAsksForAPositiveIntegerBeforeTheLoop() throws Exception {
        route(tailoredPlan(Intent.PRODUCT, 0, null, null, null, null));
        var reply = ask("买0包L码纸尿裤");
        assertEquals("clarify", reply.path("type").asString(), reply::toString);
        assertTrue(reply.path("text").asString().contains("大于零"), reply::toString);
        verify(brain, never())
                .next(
                        anyList(),
                        anyLong(),
                        any(),
                        any());
    }

    @Test
    void invalidBudgetAsksForANonNegativeAmountBeforeTheLoop() throws Exception {
        route(tailoredPlan(Intent.PRODUCT, 2, null, new BigDecimal("-1"), Scope.TOTAL, null));
        var reply = ask("两包L码纸尿裤，总预算-1元");
        assertEquals("clarify", reply.path("type").asString(), reply::toString);
        assertTrue(reply.path("text").asString().contains("非负"), reply::toString);
        verify(brain, never())
                .next(
                        anyList(),
                        anyLong(),
                        any(),
                        any());
    }

    @Test
    void extraBudgetWithoutABaseTotalAsksForTheOriginalBudget() throws Exception {
        route(
                tailoredPlan(
                        Intent.CONTINUE_BASKET,
                        2,
                        null,
                        null,
                        null,
                        new BasketEdit(null, BigDecimal.TEN, null)));
        var reply = ask("两包L码纸尿裤，再加10块");
        assertEquals("clarify", reply.path("type").asString(), reply::toString);
        assertTrue(reply.path("text").asString().contains("原来的总预算"), reply::toString);
        verify(brain, never())
                .next(
                        anyList(),
                        anyLong(),
                        any(),
                        any());
    }

    @Test
    void missingFieldNoteIsCarriedWithPlannerResults() throws Exception {
        route(missingFieldPlan(Intent.PRODUCT, 2, "柔软度"));
        steps.add(
                o ->
                        action(
                                "SEARCH_PRODUCTS",
                                Map.of("operation", "REFINE_LIST", "evidence", "L码")));
        steps.add(
                o ->
                        action(
                                "FINALIZE",
                                Map.of(
                                        "results",
                                        List.of(o.path("result").path("resultId").asString()))));
        var reply = ask("两包L码纸尿裤，柔软度怎么样");
        assertEquals("products", reply.path("type").asString(), reply::toString);
        assertTrue(
                reply.path("text").asString().contains("现有资料缺少可核实的“柔软度”信息"),
                reply::toString);
        // 缺失属性不再挡在规划器外：本轮应由工具循环处理，而不是回落到旧路径。
        verify(brain, times(2))
                .next(
                        anyList(),
                        anyLong(),
                        any(),
                        any());
    }

    @Test
    void missingFieldNoteSkipsClarifications() throws Exception {
        route(missingFieldPlan(Intent.PRODUCT, null, "柔软度"));
        steps.add(
                o ->
                        action(
                                "ASK_CLARIFICATION",
                                Map.of(
                                        "operation",
                                        "ASK",
                                        "evidence",
                                        "柔软度怎么样",
                                        "reason",
                                        "MISSING_QUANTITY")));
        var reply = ask("纸尿裤柔软度怎么样");
        assertEquals("clarify", reply.path("type").asString(), reply::toString);
        assertFalse(reply.path("text").asString().contains("现有资料缺少"), reply::toString);
    }

    private static Plan missingFieldPlan(Intent intent, Integer quantity, String missingField) {
        return new Plan(
                intent, null, "纸尿裤", "L", null, true, null, null, null, null, missingField,
                quantity, null, null, false, null, null, null, null);
    }

    private static Plan recommended(String size) {
        return new Plan(
                Intent.RECOMMEND_SIZE,
                null,
                "纸尿裤",
                size,
                null,
                true,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
    }

    @Test
    void recommendSizeWithoutSizeClarifiesBeforeTheLoop() throws Exception {
        route(recommended(null));
        var reply = ask("推荐一款纸尿裤");
        assertEquals("clarify", reply.path("type").asString(), reply::toString);
        assertTrue(reply.path("text").asString().contains("尺码"));
        verify(brain, never())
                .next(
                        anyList(),
                        anyLong(),
                        any(),
                        any());
    }

    @Test
    void recommendSizeWithSizeRunsThePlanner() throws Exception {
        route(recommended("L"));
        steps.add(
                o ->
                        action(
                                "SEARCH_PRODUCTS",
                                Map.of("operation", "REFINE_LIST", "evidence", "L码纸尿裤")));
        steps.add(
                o ->
                        action(
                                "FINALIZE",
                                Map.of(
                                        "results",
                                        List.of(o.path("result").path("resultId").asString()))));
        var reply = ask("推荐L码纸尿裤");
        assertEquals("products", reply.path("type").asString(), reply::toString);
        verify(brain, times(2))
                .next(
                        anyList(),
                        anyLong(),
                        any(),
                        any());
    }

    @Test
    void reviewDraftStaysLocalWhilePlannerIsEnabled() throws Exception {
        route(plan(Intent.PRODUCT, null, null, null, null));
        steps.add(
                o ->
                        action(
                                "SEARCH_PRODUCTS",
                                Map.of("operation", "REFINE_LIST", "evidence", "L码")));
        steps.add(
                o ->
                        action(
                                "FINALIZE",
                                Map.of(
                                        "results",
                                        List.of(o.path("result").path("resultId").asString()))));
        var listed = ask("买两包L码纸尿裤");
        assertEquals("products", listed.path("type").asString(), listed::toString);
        String second = listed.path("products").path(1).path("sku").asString();
        route(plan(Intent.REVIEW, null, null, null, null));
        var draft = ask("第二款申请售后");
        assertEquals("review_draft", draft.path("type").asString(), draft::toString);
        assertEquals(second, draft.path("reviewDraft").path("sku").asString());
        // REVIEW 在规划器分叉前处理：只有列表轮消耗模型决策，复核轮不进入工具循环。
        verify(brain, times(2))
                .next(
                        anyList(),
                        anyLong(),
                        any(),
                        any());
    }

    @Test
    void productAnswerMergesVisiblePolicyClause() throws Exception {
        authenticate("ops", "ops-test");
        String key = "policy-" + UUID.randomUUID();
        String family = "/api/ops/policies/" + key;
        ok(
                request(
                        "POST",
                        "/api/ops/policies",
                        "application/json",
                        json.writeValueAsString(
                                Map.of(
                                        "key",
                                        key,
                                        "title",
                                        "模拟售后政策",
                                        "scope",
                                        "STORE-01",
                                        "markdown",
                                        Files.readString(
                                                Path.of("fixtures/policies/returns-v2.md"))))));
        assertEquals(204, request("POST", family + "/1/publish", null, null).statusCode());
        login("direct");

        String question = "芽禾两包L码纸尿裤，拆了一包还能退吗？";
        route(
                new Plan(
                        Intent.PRODUCT_POLICY,
                        null,
                        "纸尿裤",
                        "L",
                        null,
                        true,
                        Set.of("芽禾"),
                        null,
                        null,
                        null,
                        null,
                        2,
                        null,
                        null,
                        false,
                        null,
                        "拆了一包还能退吗？",
                        BrandChoice.REQUIRE_ORIGINAL));
        when(router.selectEvidence(anyString(), anyList()))
                .thenAnswer(
                        call -> {
                            List<com.yu.babycare.knowledge.Knowledge.Evidence> hits =
                                    call.getArgument(1);
                            return hits.stream()
                                    .filter(e -> e.section().contains("已拆包"))
                                    .findFirst()
                                    .orElseThrow()
                                    .id();
                        });
        steps.add(
                o ->
                        action(
                                "SEARCH_PRODUCTS",
                                Map.of("operation", "REFINE_LIST", "evidence", question)));
        steps.add(
                o ->
                        action(
                                "FINALIZE",
                                Map.of(
                                        "results",
                                        List.of(o.path("result").path("resultId").asString()))));
        var reply = ask(question);
        assertEquals("products", reply.path("type").asString(), reply::toString);
        assertEquals(1, reply.path("citations").size(), reply::toString);
        assertTrue(reply.path("policyText").asString().contains("照片"), reply::toString);
    }

    @Test
    void humanReviewLifecycleIsConfirmedOnceAndStoreScoped() throws Exception {
        String listedQuestion = "芽禾两包L码纸尿裤多少钱";
        route(plan(Intent.PRODUCT, Set.of("芽禾"), null, BrandChoice.REQUIRE_ORIGINAL, null));
        steps.add(
                o ->
                        action(
                                "SEARCH_PRODUCTS",
                                Map.of(
                                        "operation",
                                        "REFINE_LIST",
                                        "evidence",
                                        listedQuestion)));
        steps.add(
                o ->
                        action(
                                "FINALIZE",
                                Map.of(
                                        "results",
                                        List.of(o.path("result").path("resultId").asString()))));
        var listed = ask(listedQuestion);
        assertEquals("products", listed.path("type").asString(), listed::toString);
        assertEquals("DEMO-003", listed.path("products").path(0).path("sku").asString());
        int total = listed.path("totals").path("DEMO-003").asInt();
        assertTrue(total > 0, listed::toString);

        route(plan(Intent.REVIEW, null, null, null, null));
        var draft = ask("帮我把这款的拆包问题交给售后");
        assertEquals("review_draft", draft.path("type").asString(), draft::toString);
        assertEquals("DEMO-003", draft.path("reviewDraft").path("sku").asString());
        assertEquals(total, draft.path("reviewDraft").path("quotedTotal").asInt());

        String source = "/api/conversations/" + chat;
        var view = ok(request("GET", source, null, null));
        assertEquals(0, view.path("reviews").size());
        String prefix = source + "/messages/";
        String confirm = prefix + view.path("turns").path(1).path("messageId").asString() + "/review";
        assertEquals(
                400,
                request(
                                "POST",
                                prefix + view.path("turns").path(0).path("messageId").asString() + "/review",
                                "application/json",
                                "{}")
                        .statusCode());
        assertEquals(
                409,
                request("POST", confirm, "application/json", "{\"evidenceId\":\"stale\"}")
                        .statusCode());
        String id;
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<String> submit =
                    () -> ok(request("POST", confirm, "application/json", "{}")).path("id").asString();
            var first = pool.submit(submit);
            var second = pool.submit(submit);
            id = first.get();
            assertEquals(id, second.get());
        }
        assertEquals(1, ok(request("GET", source, null, null)).path("reviews").size());
        String answerPath = "/api/reviewer/requests/" + id + "/answer";
        String body = json.writeValueAsString(Map.of("answer", "请补充包装批次和照片"));
        assertEquals(403, request("POST", answerPath, "application/json", body).statusCode());
        authenticate("franchise", "guide-test");
        assertEquals(404, request("GET", source, null, null).statusCode());
        assertEquals(404, request("POST", confirm, "application/json", "{}").statusCode());
        assertFalse(ok(request("GET", "/api/my-reviews", null, null)).toString().contains(id));
        authenticate("franchise-reviewer", "franchise-review-test");
        assertFalse(ok(request("GET", "/api/reviewer/requests", null, null)).toString().contains(id));
        assertEquals(404, request("POST", answerPath, "application/json", body).statusCode());
        authenticate("direct-reviewer", "direct-review-test");
        assertTrue(ok(request("GET", "/api/reviewer/requests", null, null)).toString().contains(id));
        assertEquals(204, request("POST", answerPath, "application/json", body).statusCode());
        assertEquals(204, request("POST", answerPath, "application/json", body).statusCode());
        assertEquals(
                409,
                request("POST", answerPath, "application/json", "{\"answer\":\"改答\"}").statusCode());
        assertFalse(ok(request("GET", "/api/reviewer/requests", null, null)).toString().contains(id));
        authenticate("direct", "guide-test");
        var completed = ok(request("GET", source, null, null)).path("reviews").path(0);
        assertEquals("ANSWERED", completed.path("status").asString());
        assertEquals("请补充包装批次和照片", completed.path("answer").asString());
        ok(request("POST", "/api/conversations", null, null));
        assertTrue(ok(request("GET", "/api/my-reviews", null, null)).toString().contains(id));
    }
}
