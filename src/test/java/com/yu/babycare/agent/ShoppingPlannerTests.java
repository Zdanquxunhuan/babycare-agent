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
import java.util.function.Function;

@ActiveProfiles("default")
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "babycare.demo-password=guide-test",
            "babycare.planner.stores=STORE-01",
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
                        anyBoolean(),
                        anyBoolean(),
                        anyBoolean(),
                        anyBoolean(),
                        anyBoolean()))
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
        steps.add(
                o -> {
                    var refs = o.path("result").path("candidates").propertyNames();
                    unrelated.set(
                            refs.stream()
                                    .filter(ref -> ref.endsWith("DEMO-013"))
                                    .findFirst()
                                    .orElseThrow());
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
}
