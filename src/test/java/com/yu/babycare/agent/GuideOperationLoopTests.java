package com.yu.babycare.agent;

import com.sun.net.httpserver.HttpServer;
import com.yu.babycare.GuideHttpTestClient;
import com.yu.babycare.agent.LanguageModel.*;
import java.io.IOException;
import java.math.BigDecimal;
import com.yu.babycare.catalog.Catalog.BrandChoice;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Function;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ActiveProfiles("default")
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties={"babycare.demo-password=guide-test","babycare.planner.stores=off",
        "spring.datasource.url=jdbc:h2:mem:guide-loop-test;MODE=PostgreSQL"})
class GuideOperationLoopTests extends GuideHttpTestClient {
    @MockitoBean LanguageModel router;
    @TestBean GuideActionModel actionModel;
    @TestBean java.time.Clock storeClock;
    static java.time.Clock storeClock() {
        return java.time.Clock.fixed(java.time.Instant.parse("2026-12-01T01:00:00Z"),java.time.ZoneId.of("Asia/Shanghai"));
    }
    @Autowired JdbcTemplate db;
    @MockitoSpyBean GuideOperationLoop loop;
    @TempDir static Path directory;

    @DynamicPropertySource static void isolatedStock(DynamicPropertyRegistry properties) {
        properties.add("babycare.stock-source", () -> directory.resolve("inventory.json").toString());
        properties.add("babycare.stock-delay-file", () -> directory.resolve("slow").toString());
        properties.add("babycare.promotion-fault-file", () -> directory.resolve("promotion-offline").toString());
        properties.add("babycare.stock-timeout", () -> "400ms");
    }

    // The real LangChain4j/DashScope adapter talks to this loopback endpoint; only model decisions are scripted.
    private static HttpServer server;
    private static final ObjectMapper WIRE = new ObjectMapper();
    private static final Queue<Function<JsonNode, Map<String,Object>>> answers = new ConcurrentLinkedQueue<>();
    private static final Queue<Throwable> wireErrors = new ConcurrentLinkedQueue<>();
    private static final List<String> L2 = List.of("DEMO-003", "DEMO-008", "DEMO-013", "DEMO-018");

    static GuideActionModel actionModel() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/services/aigc/text-generation/generation", exchange -> {
            try (exchange) {
                try {
                    var body = WIRE.readTree(exchange.getRequestBody());
                    assertTrue(body.path("parameters").path("tools").size() >= 3);
                    var next = answers.remove().apply(body.path("input").path("messages"));
                    var response = Map.of("request_id",UUID.randomUUID().toString(),
                        "output", Map.of("choices", List.of(Map.of("finish_reason","tool_calls","message",
                            Map.of("role","assistant","content","","tool_calls",List.of(next))))),
                        "usage", Map.of("input_tokens",20,"output_tokens",10,"total_tokens",30));
                    byte[] bytes = WIRE.writeValueAsBytes(response);
                    exchange.getResponseHeaders().set("Content-Type","application/json");
                    exchange.sendResponseHeaders(200,bytes.length);
                    exchange.getResponseBody().write(bytes);
                } catch (Throwable failure) {
                    wireErrors.add(failure);
                    exchange.sendResponseHeaders(500,-1);
                }
            }
        });
        server.start();
        return new GuideActionModel("test-only","qwen-plus","http://127.0.0.1:"+server.getAddress().getPort()+"/api/v1");
    }

    @BeforeEach void startChat() throws Exception {
        Files.deleteIfExists(directory.resolve("slow"));
        Files.deleteIfExists(directory.resolve("promotion-offline"));
        Files.copy(Path.of("fixtures/catalog-demo.json"), directory.resolve("inventory.json"), StandardCopyOption.REPLACE_EXISTING);
        answers.clear();
        wireErrors.clear();
        login("direct");
    }
    @AfterEach void allCallsMatched() {
        assertNull(wireErrors.peek(), () -> String.valueOf(wireErrors.peek()));
        assertTrue(answers.isEmpty(), "program ended before the scripted model response");
    }
    @AfterAll static void stopEndpoint() {
        if (server != null) server.stop(0);
    }

    private static Map<String,Object> call(String name, Map<String,Object> args) {
        return Map.of("type","function","id",UUID.randomUUID().toString(),"function",
            Map.of("name",name,"arguments",WIRE.writeValueAsString(args)));
    }
    private static JsonNode observed(JsonNode messages, String action) {
        var tool = messages.path(messages.size()-1);
        var request = messages.path(messages.size()-2).path("tool_calls").path(0);
        assertEquals("tool", tool.path("role").asString());
        assertEquals(action, request.path("function").path("name").asString());
        assertEquals(request.path("id").asString(), tool.path("tool_call_id").asString());
        return WIRE.readTree(tool.path("content").asString());
    }
    private void action(String name, Map<String,Object> args) {
        answers.add(messages -> call(name,args));
    }
    private void present(String action) {
        answers.add(messages -> call("present", Map.of("resultId",observed(messages,action).path("resultId").asString())));
    }
    private void list() { action("list_products",Map.of()); present("list_products"); }
    private void select(String phrase, int position) {
        action("verify_item",Map.of("phrase",phrase,"position",position));
        present("verify_item");
    }
    private Plan plan(String size,Integer quantity,Reference reference) {
        return new Plan(Intent.PRODUCT,null,"纸尿裤",size,null,null,null,null,null,null,null,quantity,null,null,false,reference);
    }
    private void route(Plan p) {
        when(router.interpret(anyString(),eq("STORE-01"),any(),anySet(),anyLong())).thenReturn(p);
    }
    private List<String> skus(JsonNode reply) {
        return reply.path("products").valueStream().map(p -> p.path("sku").asString()).toList();
    }
    private void assertL2(JsonNode reply) {
        assertEquals("products",reply.path("type").asString());
        assertEquals(L2,skus(reply));
        assertEquals(2,reply.path("quantity").asInt());
        assertEquals(List.of(212,238,264,290),L2.stream().map(sku -> reply.path("totals").path(sku).asInt()).toList());
    }

    @Test void listRepairReadsToolErrorAndSelectionUsesTheUpdatedOrder() throws Exception {
        route(plan(null,2,null));
        list();
        assertEquals(22,skus(ask("买两包纸尿裤")).size());
        route(plan("L",null,new Reference(ReferenceKind.CURRENT,null)));
        action("verify_item", Map.of("phrase","要 L 码的"));
        answers.add(messages -> {
            assertEquals("NO_RESOLVABLE_ITEM",observed(messages,"verify_item").path("error").asString());
            return call("list_products",Map.of());
        });
        present("list_products");
        var reply = ask("要 L 码的");
        assertL2(reply);
        assertTrue(reply.path("trace").toString().contains("模型答复"));
        route(plan(null,null,new Reference(ReferenceKind.POSITION,2)));
        select("第二款",2);
        var second = ask("第二款呢？");
        assertEquals(List.of("DEMO-008"),skus(second));
        assertEquals(238,second.path("totals").path("DEMO-008").asInt());
        select("第三款",3);
        assertEquals(List.of("DEMO-013"),skus(ask("第三款呢？")));
    }

    @Test void realAmbiguityKeepsListAcrossClarification() throws Exception {
        route(plan("L",2,null)); list(); assertL2(ask("列出本店 L 码纸尿裤，同款两包，按普通价算。"));
        route(plan(null,null,new Reference(ReferenceKind.CURRENT,null)));
        action("clarify_item",Map.of());
        assertTrue(ask("就它吧。").path("text").asString().contains("第几款"));
        select("第二个",2);
        assertEquals(List.of("DEMO-008"),skus(ask("从上数第二个。")));
    }

    @Test void oldPendingQuestionCanBeAbandonedEvenWhenSizeDidNotChange() throws Exception {
        // Reproduce the old branch with the same interpretation, store, HTTP client and checkpoint.
        doReturn(Long.MAX_VALUE).when(loop).deadline(any());
        when(router.interpret(anyString(),eq("STORE-01"),any(),anySet())).thenReturn(plan(null,2,null));
        assertEquals(22,skus(ask("买两包纸尿裤")).size());
        when(router.interpret(anyString(),eq("STORE-01"),any(),anySet()))
            .thenReturn(plan("L",null,new Reference(ReferenceKind.CURRENT,null)));
        assertEquals("clarify",ask("要 L 码的").path("type").asString());
        var saved = json.readTree(db.queryForObject("SELECT context_json FROM bc_chat_checkpoint WHERE chat_id=?",String.class,chat));
        assertEquals("L",saved.path("conditions").path("size").asString());
        assertEquals(22,saved.path("displayedSkus").size());
        assertTrue(saved.path("pendingQuestion").asString().contains("第几款"));
        doCallRealMethod().when(loop).deadline(any());
        route(plan("L",2,new Reference(ReferenceKind.CURRENT,null)));
        list();
        assertL2(ask("我的意思是买两包 L 码纸尿裤，不限制品牌。"));
        select("第二款",2);
        assertEquals(List.of("DEMO-008"),skus(ask("第二款呢？")));
    }

    @Test void selectedItemReadsChangedInventoryAndTimeoutPreservesDisplay() throws Exception {
        route(plan("L",2,null)); list(); assertL2(ask("列出本店 L 码纸尿裤，同款两包，按普通价算。"));
        route(plan(null,null,null));
        select("绒朵那款",2);
        assertEquals(238,ask("绒朵那款还能拿两包吗？").path("totals").path("DEMO-008").asInt());
        changePacks(1);
        select("绒朵那款",2);
        var shortfall = ask("绒朵那款还能拿两包吗？");
        assertEquals("empty",shortfall.path("type").asString());
        assertTrue(shortfall.path("text").asString().contains("1 包库存"));
        Files.createFile(directory.resolve("slow"));
        select("绒朵那款",2);
        var failure = ask("绒朵那款还能拿两包吗？");
        assertEquals("stock_unavailable",failure.path("type").asString());
        assertTrue(skus(failure).isEmpty());
        Files.delete(directory.resolve("slow"));
        select("第三款",3);
        assertEquals(List.of("DEMO-013"),skus(ask("第三款呢？")));
    }

    private void changePacks(int packs) throws IOException {
        var file = directory.resolve("inventory.json");
        var inventory = json.readTree(file.toFile());
        var row = inventory.path("products").valueStream().filter(p -> p.path("sku").asString().equals("DEMO-008"))
            .findFirst().orElseThrow().path("store_offers").valueStream()
            .filter(o -> o.path("store_id").asString().equals("STORE-01")).findFirst().orElseThrow();
        ((tools.jackson.databind.node.ObjectNode)row).put("available_packs",packs);
        Files.writeString(file,json.writeValueAsString(inventory));
    }

    private Plan preferred() {
        return new Plan(Intent.PRODUCT,null,"纸尿裤","L",null,null,Set.of("绒朵"),null,null,null,null,2,
            BigDecimal.valueOf(220),Scope.TOTAL,null,null,null,BrandChoice.PREFER_ORIGINAL);
    }

    private Plan basketTurn(Intent intent, String consent, Integer delta) {
        return new Plan(intent,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,null,
            new BasketEdit(consent,delta==null ? null : BigDecimal.valueOf(delta),null));
    }

    private void pairActions() {
        action("inspect_original",Map.of());
        answers.add(messages -> {
            var observation=observed(messages,"inspect_original");
            assertEquals("NEED_PAIR",observation.path("status").asString());
            assertEquals("DEMO-008",observation.path("original").path("sku").asString());
            return call("quote_pair",Map.of());
        });
        present("quote_pair");
    }

    @Test void preferredStockAndAuthorizedPairHaveDifferentPrices() throws Exception {
        route(preferred());
        action("inspect_original",Map.of()); present("inspect_original");
        assertEquals(218,ask("两包L码纸尿裤总共220元，最好绒朵").path("basketQuote").path("total").asInt());
        changePacks(1);
        action("inspect_original",Map.of()); present("inspect_original");
        var shortage=ask("两包L码纸尿裤总共220元，最好绒朵");
        assertEquals("clarify",shortage.path("type").asString());
        assertTrue(shortage.path("text").asString().contains("是否保留一包"));
        route(basketTurn(Intent.MIXED_BASKET,"另一包可以换牌子",null));
        pairActions();
        var over=ask("留一包绒朵，另一包可以换牌子");
        assertEquals("basket_over_budget",over.path("type").asString());
        var quote=over.path("basketQuote");
        assertFalse(quote.path("withinBudget").asBoolean());
        assertEquals(-5,quote.path("remaining").asInt());
        assertEquals(List.of("DEMO-008","DEMO-003"),quote.path("lines").valueStream()
            .map(l -> l.path("item").path("sku").asString()).toList());
        assertTrue(quote.path("lines").valueStream().allMatch(l -> l.path("quantity").asInt()==1
            && l.path("discount").intValue()==0));
        route(basketTurn(Intent.CONTINUE_BASKET,null,10));
        pairActions();
        var ok=ask("那最多再加 10 块");
        assertEquals("basket",ok.path("type").asString());
        assertEquals(225,ok.path("basketQuote").path("total").asInt());
        assertEquals(230,ok.path("basketQuote").path("budget").asInt());
        assertEquals(5,ok.path("basketQuote").path("remaining").asInt());
        // A fresh source timeout cannot replay the price from the checkpoint.
        Files.createFile(directory.resolve("slow"));
        route(basketTurn(Intent.CONTINUE_BASKET,null,null));
        action("inspect_original",Map.of());
        var unknown=ask("按刚才的方案再核实一次");
        assertEquals("stock_unavailable",unknown.path("type").asString());
        assertTrue(unknown.path("basketQuote").isNull() || unknown.path("basketQuote").isMissingNode());
    }

    @Test void unavailablePromotionAndUngroundedConsent() throws Exception {
        route(preferred());
        Files.createFile(directory.resolve("promotion-offline"));
        action("inspect_original",Map.of()); present("inspect_original");
        var ordinary=ask("最好绒朵，要两包L码纸尿裤，总共220元");
        assertEquals(238,ordinary.path("basketQuote").path("total").asInt());
        assertEquals("普通价，优惠待确认",ordinary.path("basketQuote").path("priceBasis").asString());
        route(basketTurn(Intent.MIXED_BASKET,"我确认混搭",null));
        assertEquals("clarify",ask("混搭是什么意思？").path("type").asString());
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="BABYCARE_BROWSER_TEST",matches="1")
    void verifyMixedBasketThroughGuidePage() throws Exception {
        changePacks(1);
        when(router.interpret(anyString(),eq("STORE-01"),any(),anySet(),anyLong())).thenReturn(
            preferred(), basketTurn(Intent.MIXED_BASKET,"另一包可以换牌子",null),
            basketTurn(Intent.CONTINUE_BASKET,null,10));
        action("inspect_original",Map.of()); present("inspect_original");
        pairActions(); pairActions();
        var runner=new ProcessBuilder("node","src/test/browser/mixed-basket.cjs").inheritIO();
        runner.environment().put("BABYCARE_URL","http://127.0.0.1:"+port);
        runner.environment().put("BABYCARE_DEMO_PASSWORD","guide-test");
        assertEquals(0,runner.start().waitFor());
    }

    @Test void forgedEvidenceAndForeignStoresCannotProduceQuotes() throws Exception {
        route(plan("L",2,null));
        action("present",Map.of("resultId","previous-turn"));
        action("list_products",Map.of("store","STORE-02"));
        assertEquals("planning_limit",ask("买两包 L 码纸尿裤").path("type").asString());
        assertEquals("access_denied",ask("改查加盟店的").path("type").asString());
        verify(router,times(1)).interpret(anyString(),anyString(),any(),anySet(),anyLong());
    }
}
