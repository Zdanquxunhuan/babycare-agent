package com.yu.babycare;

import com.yu.babycare.agent.*;
import com.yu.babycare.agent.LanguageModel.*;
import com.yu.babycare.knowledge.Knowledge.Evidence;
import java.math.BigDecimal;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.springframework.test.context.bean.override.convention.TestBean;
import java.util.concurrent.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT, properties={"babycare.demo-password=guide-test","babycare.ops-password=ops-test",
    "BABYCARE_DIRECT_REVIEW_PASSWORD=direct-review-test","BABYCARE_FRANCHISE_REVIEW_PASSWORD=franchise-review-test"})
class GuideAcceptanceTests extends GuideHttpTestClient {
    @TestBean Clock storeClock;
    static Clock storeClock() {
        return Clock.fixed(Instant.parse("2026-11-24T01:00:00Z"),ZoneId.of("Asia/Shanghai"));
    }
    @TempDir static Path dir;
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
        r.add("babycare.promotion-fault-file", () -> dir.resolve("promotions-offline").toString());
        r.add("babycare.stock-source", () -> dir.resolve("stock.json").toString());
        r.add("babycare.stock-delay-file", () -> dir.resolve("stock-slow").toString());
        r.add("babycare.stock-timeout", () -> "500ms");
        r.add("babycare.stock-simulated-delay", () -> "20s");
        r.add("babycare.stock-fault-file", () -> dir.resolve("offline").toString());
    }
    @org.springframework.beans.factory.annotation.Value("${babycare.fixtures:fixtures}") Path fixtures;
    @BeforeEach void copyInventory() throws Exception {
        Files.copy(fixtures.resolve("catalog-demo.json"),dir.resolve("stock.json"), StandardCopyOption.REPLACE_EXISTING);
    }
    @MockitoBean LanguageModel model;
    Plan plan(Intent intent,String size,Integer budget,Set<String> brands,Set<String> excluded) {
        return new Plan(intent,null,"纸尿裤",size,budget==null?null:BigDecimal.valueOf(budget),
            true,brands,excluded,null,null,null);
    }

    @Test void sessionsAndScopedOffers() throws Exception {
        assertEquals(401, request("GET","/api/stores/STORE-01/offers/DEMO-008",null,null).statusCode());
        login("direct");
        var allowed=ok(request("GET","/api/stores/STORE-01/offers/DEMO-008",null,null));
        assertEquals(119,allowed.path("price").asInt());
        assertEquals(3,allowed.path("packs").asInt());
        var denied=request("GET","/api/stores/STORE-02/offers/DEMO-008",null,null);
        assertEquals(403,denied.statusCode());
        assertFalse(json.readTree(denied.body()).has("price"));
        when(model.interpret(anyString(),anyString(),any(),anySet(),anyLong())).thenReturn(new Plan(Intent.PRODUCT,"STORE-02",null,null,null,null,null,null,null,null,null));
        assertEquals("access_denied",ask("另一家分店多少钱").path("type").asString());
        String first=chat;
        assertEquals(204,request("POST","/api/session/logout",null,null).statusCode());
        login("franchise");
        assertEquals(404,request("GET","/api/conversations/"+first,null,null).statusCode());
        var other=ok(request("GET","/api/stores/STORE-02/offers/DEMO-008",null,null));
        assertEquals(124,other.path("price").asInt());
        assertEquals(6,other.path("packs").asInt());
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="BABYCARE_BROWSER_TEST", matches="1")
    void policyBrowserLifecycle() throws Exception {
        when(model.interpret(anyString(),anyString(),any(),anySet(),anyLong())).thenReturn(plan(Intent.KNOWLEDGE,null,null,null,null));
        when(model.selectEvidence(anyString(),anyList())).thenAnswer(call -> {
            List<Evidence> candidates = call.getArgument(1);
            return candidates.getFirst().id();
        });
        runBrowser("policy-acceptance.cjs");
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="BABYCARE_COMPARE", matches="1")
    void invoiceWithoutEvidenceInHybridBrowser() throws Exception {
        // Replay the two qwen-plus response bodies at the HTTP boundary, including the missing id.
        var adapter = new BailianModel(json, URI.create("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions"),
            "qwen-plus","test-only");
        var transport = mock(HttpClient.class);
        org.springframework.test.util.ReflectionTestUtils.setField(adapter,"http",transport);
        var intent = completion("{\"intent\":\"KNOWLEDGE\"}");
        var selection = completion("{}");
        when(transport.send(any(HttpRequest.class), org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
            .thenReturn(intent, selection);

        String invoice = "发票抬头怎么改？";
        when(model.interpret(eq(invoice),eq("STORE-01"),any(),anySet(),anyLong())).thenAnswer(call ->
            adapter.interpret(invoice,"STORE-01",call.getArgument(2),call.getArgument(3)));
        when(model.selectEvidence(eq(invoice),anyList())).thenAnswer(call -> {
            List<Evidence> candidates = call.getArgument(1);
            assertEquals(Set.of("模拟售后政策 / 第4条 已拆包","模拟售后政策 / 第5条 未拆封"),
                candidates.stream().map(Evidence::section).collect(java.util.stream.Collectors.toSet()));
            return adapter.selectEvidence(invoice,candidates);
        });

        runBrowser("policy-acceptance.cjs","--invoice-only");
        verify(model).selectEvidence(eq(invoice),anyList());
        verify(transport,times(2)).send(any(HttpRequest.class),any());
    }

    private HttpResponse<String> completion(String content) {
        @SuppressWarnings("unchecked") HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(json.writeValueAsString(
            Map.of("choices",List.of(Map.of("message",Map.of("content",content))))));
        return response;
    }

    private void runBrowser(String script,String... arguments) throws Exception {
        var command = new ArrayList<>(List.of("node","src/test/browser/"+script));
        command.addAll(List.of(arguments));
        var runner = new ProcessBuilder(command).inheritIO();
        runner.environment().put("BABYCARE_URL","http://127.0.0.1:"+port);
        runner.environment().put("BABYCARE_DEMO_PASSWORD","guide-test");
        runner.environment().put("BABYCARE_DIRECT_REVIEW_PASSWORD","direct-review-test");
        runner.environment().put("BABYCARE_OPS_PASSWORD","ops-test");
        runner.environment().put("BABYCARE_PROMOTION_FAULT_FILE",dir.resolve("promotions-offline").toString());
        runner.environment().put("BABYCARE_STOCK_FAULT_FILE",dir.resolve("offline").toString());
        runner.environment().put("BABYCARE_STOCK_DELAY_FILE",dir.resolve("stock-slow").toString());
        runner.environment().put("BABYCARE_STOCK_SOURCE",dir.resolve("stock.json").toString());
        var process = runner.start();
        try {
            assertTrue(process.waitFor(90,java.util.concurrent.TimeUnit.SECONDS),"浏览器用例超时");
            assertEquals(0,process.exitValue());
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    @Test void stockModeRejectsUnauthorizedAndStaleWrites() throws Exception {
        String path = "/api/ops/stock-mode/STORE-01";
        login("direct");
        assertEquals(403,request("POST",path,"application/json",
            "{\"expectedRevision\":0,\"paused\":true,\"reason\":\"测试\"}").statusCode());
        assertEquals(403,request("GET",path+"/history",null,null).statusCode());
        authenticate("ops","ops-test");
        var history = ok(request("GET",path+"/history",null,null));
        long rev = history.isEmpty() ? 0 : history.path(0).path("revision").asLong();
        String body = json.writeValueAsString(Map.of("expectedRevision",rev,"paused",true,"reason","测试暂停"));
        assertEquals(404,request("POST","/api/ops/stock-mode/UNKNOWN","application/json",body).statusCode());
        assertEquals(400,request("POST",path,"application/json",body.replace("测试暂停"," ")).statusCode());
        try (var pool = Executors.newFixedThreadPool(2)) {
            Callable<Integer> submit = () -> request("POST",path,"application/json",body).statusCode();
            var one = pool.submit(submit);
            var two = pool.submit(submit);
            assertEquals(Set.of(200,409),Set.of(one.get(),two.get()));
        } finally {
            var latest = ok(request("GET",path+"/history",null,null)).path(0);
            if (latest.path("paused").asBoolean()) {
                String restore = json.writeValueAsString(Map.of("expectedRevision",latest.path("revision").asLong(),
                    "paused",false,"reason","测试恢复"));
                ok(request("POST",path,"application/json",restore));
            }
        }
        var events = ok(request("GET",path+"/history",null,null));
        assertEquals(rev+2,events.path(0).path("revision").asLong());
        assertEquals("ops",events.path(1).path("operator").asString());
    }

    @Test void directOfferDistinguishesTimeoutFromOffline() throws Exception {
        login("direct");
        String path = "/api/stores/STORE-01/offers/DEMO-008";
        Path slow = Files.createFile(dir.resolve("stock-slow"));
        try {
            assertEquals(504, request("GET",path,null,null).statusCode());
            assertEquals(403, request("GET","/api/stores/STORE-02/offers/DEMO-008",null,null).statusCode());
        } finally { Files.delete(slow); }
        Path offline = Files.createFile(dir.resolve("offline"));
        try { assertEquals(503, request("GET",path,null,null).statusCode()); }
        finally { Files.delete(offline); }
        assertEquals(3,ok(request("GET",path,null,null)).path("packs").asInt());
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void crossStoreFollowUpStopsBeforePlanning(CapturedOutput logs) throws Exception {
        login("direct");
        when(model.interpret(anyString(),eq("STORE-01"),any(),anySet(),anyLong()))
            .thenReturn(plan(Intent.RECOMMEND_SIZE,null,null,null,null));
        var local = ask("推荐一款纸尿裤");
        assertEquals("clarify",local.path("type").asString());
        clearInvocations(model);
        var denied = ask("那 B 店呢？");
        assertEquals("access_denied",denied.path("type").asString());
        for (String key : List.of("products","citations","quotes","totals","trace"))
            assertTrue(denied.path(key).isEmpty(),key);
        verifyNoInteractions(model);
        var view = ok(request("GET","/api/conversations/"+chat,null,null));
        String requestId = view.path("turns").path(1).path("messageId").asString();
        assertTrue(logs.getOut().contains("turn="+requestId+" chat="+chat+" guide=direct store=STORE-01 result=access_denied"));
    }

    @Test void deniedTurnPreservesPendingQuestion() throws Exception {
        login("franchise");
        when(model.interpret(anyString(),anyString(),any(),anySet(),anyLong()))
            .thenReturn(plan(Intent.RECOMMEND_SIZE,null,null,null,null));
        assertEquals("clarify",ask("推荐一款纸尿裤").path("type").asString());
        String sql = "SELECT context_json FROM bc_chat_checkpoint WHERE chat_id=?";
        String pending = db.queryForObject(sql,String.class,chat);
        assertEquals("access_denied",ask("那ＳＴＯＲＥ－０１呢？").path("type").asString());
        assertEquals(pending,db.queryForObject(sql,String.class,chat));
        verify(model,times(1)).interpret(anyString(),anyString(),any(),anySet(),anyLong());
    }

    @Autowired JdbcTemplate db;
    @Autowired InMemoryUserDetailsManager accounts;

    @Test void checkpointRetriesAndConcurrentVersion() throws Exception {
        login("direct");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(model.interpret(anyString(),anyString(),any(),anySet(),anyLong())).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(15,TimeUnit.SECONDS));
            return plan(Intent.OTHER,null,null,null,null);
        });
        String path = "/api/conversations/"+chat+"/messages";
        var input = Map.of("messageId",UUID.randomUUID(),"version",0,"text","买两包 L 码，预算220元");
        String payload = json.writeValueAsString(input);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var first = executor.submit(() -> request("POST",path,"application/json",payload));
            try {
                assertTrue(entered.await(15,TimeUnit.SECONDS));
                assertEquals(409,request("POST",path,"application/json",payload).statusCode());
            } finally {
                release.countDown();
            }
            assertEquals(1,ok(first.get(15,TimeUnit.SECONDS)).path("version").asInt());
        }
        // A new login with a fresh cookie jar can safely replay the committed message.
        init();
        authenticate("direct","guide-test");
        assertEquals(1,ok(request("POST",path,"application/json",payload)).path("turns").size());
        var conflicting = new HashMap<String,Object>(input);
        conflicting.put("text","另一条消息");
        assertEquals(409,request("POST",path,"application/json",json.writeValueAsString(conflicting)).statusCode());
        conflicting.put("messageId",UUID.randomUUID());
        assertEquals(409,request("POST",path,"application/json",json.writeValueAsString(conflicting)).statusCode());
        verify(model,times(1)).interpret(anyString(),anyString(),any(),anySet(),anyLong());
    }

    @Test void checkpointExpiryAndRevokedAccess() throws Exception {
        login("direct");
        String path = "/api/conversations/"+chat;
        var original = accounts.loadUserByUsername("direct");
        try {
            accounts.updateUser(User.withUserDetails(original).roles("OPS").build());
            assertEquals(403,request("GET",path,null,null).statusCode());
            assertEquals(403,request("GET","/api/stores/STORE-01/offers/DEMO-008",null,null).statusCode());
            assertEquals(403,request("GET","/api/knowledge/citations/sample",null,null).statusCode());
            assertEquals(403,request("GET","/api/ops/policies",null,null).statusCode());
            assertEquals(403,request("POST","/api/conversations/current",null,null).statusCode());
        } finally {
            accounts.updateUser(original);
        }
        db.update("UPDATE bc_chat_checkpoint SET expires_at=0 WHERE chat_id=?",chat);
        assertEquals(404,request("GET",path,null,null).statusCode());
        var replacement=ok(request("POST","/api/conversations/current",null,null));
        assertNotEquals(chat,replacement.path("id").asString());
        assertEquals(0,replacement.path("version").asInt());
    }

    @Test void failureReleasesClaimAndExpiredLeaseCanBeRetried() throws Exception {
        login("direct");
        db.update("UPDATE bc_chat_checkpoint SET claim_token='abandoned',claim_until=1 WHERE chat_id=?",chat);
        when(model.interpret(anyString(),anyString(),any(),anySet(),anyLong()))
            .thenThrow(new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE))
            .thenReturn(plan(Intent.OTHER,null,null,null,null));
        String path="/api/conversations/"+chat+"/messages";
        String input=json.writeValueAsString(Map.of("messageId",UUID.randomUUID(),"version",0,"text","两包预算220元"));
        assertEquals(503,request("POST",path,"application/json",input).statusCode());
        assertEquals(1,ok(request("POST",path,"application/json",input)).path("version").asInt());
    }

    @Test void evidenceAndSafety() throws Exception {
        login("direct");
        when(model.interpret(anyString(),anyString(),any(),anySet(),anyLong())).thenReturn(plan(Intent.KNOWLEDGE,null,null,null,null));
        when(model.selectEvidence(anyString(),anyList())).thenAnswer(call -> {
            List<Evidence> submitted = call.getArgument(1);
            assertEquals(List.of("hand-hygiene-1.0"),submitted.stream().map(Evidence::id).toList());
            assertFalse(submitted.toString().contains("DEMO-K72"));
            return submitted.getFirst().id();
        });
        assertTrue(ask("手上有明显污垢").path("text").asString().contains("肥皂"));
        assertEquals("no_evidence",ask("资料核对卡上的核对码？").path("type").asString());
        verify(model,times(1)).selectEvidence(anyString(),anyList());
        clearInvocations(model);
        var reply=ask("宝宝现在呼吸困难，还该买哪款");
        assertEquals("safety",reply.path("type").asString());
        assertTrue(reply.path("products").isEmpty());
        verifyNoInteractions(model);
    }

    @Test void policyLifecycleAndBaseline() throws Exception {
        String key = "returns-"+UUID.randomUUID();
        String ops = "/api/ops/policies";
        String family = ops+"/"+key;
        String question = "顾客拆包了还能退吗？";
        when(model.interpret(anyString(),anyString(),any(),anySet(),anyLong()))
            .thenReturn(plan(Intent.KNOWLEDGE,null,null,null,null));
        when(model.selectEvidence(anyString(),anyList())).thenAnswer(call -> {
            List<Evidence> candidates = call.getArgument(1);
            return candidates.getFirst().id();
        });

        authenticate("ops","ops-test");
        String v1 = Files.readString(Path.of("fixtures/policies/returns-v1.md"));
        var draft = new HashMap<String,Object>(Map.of("key",key,"title","模拟售后政策","scope","STORE-01","markdown",v1));
        assertEquals(1,ok(request("POST",ops,"application/json",json.writeValueAsString(draft))).path("version").asInt());
        assertEquals(v1,request("GET",family+"/1",null,null).body());
        login("direct");
        assertEquals("no_evidence",ask(question).path("type").asString());
        verify(model,never()).selectEvidence(anyString(),anyList());
        assertEquals(403,request("POST",family+"/1/publish",null,null).statusCode());

        authenticate("ops","ops-test");
        assertEquals(204,request("POST",family+"/1/publish",null,null).statusCode());
        login("direct");
        var first = ask(question);
        String link = first.path("citations").path(0).path("source").asString();
        assertTrue(request("GET",link,null,null).body().contains("店长"));
        assertTrue(first.path("text").asString().contains("店长"));
        String msg = ok(request("GET","/api/conversations/"+chat,null,null)).path("turns").path(0).path("messageId").asString();
        assertEquals(204,request("POST","/api/conversations/"+chat+"/messages/"+msg+"/feedback","application/json",
            "{\"helpful\":false}").statusCode());

        login("franchise");
        assertEquals(404,request("GET",link,null,null).statusCode());
        assertEquals("no_evidence",ask(question).path("type").asString());

        authenticate("ops","ops-test");
        draft.put("markdown",Files.readString(Path.of("fixtures/policies/returns-v2.md")));
        assertEquals(2,ok(request("POST",ops,"application/json",json.writeValueAsString(draft))).path("version").asInt());
        login("direct");
        assertTrue(ask(question).path("text").asString().contains("店长"));
        authenticate("ops","ops-test");
        assertEquals(204,request("POST",family+"/2/publish",null,null).statusCode());
        assertEquals(409,request("POST",family+"/1/withdraw",null,null).statusCode());
        login("direct");
        var second = ask(question);
        assertTrue(second.path("text").asString().contains("照片"));
        assertEquals("2",second.path("citations").path(0).path("version").asString());
        assertEquals(404,request("GET",link,null,null).statusCode());
        authenticate("ops","ops-test");
        assertEquals(204,request("POST",family+"/2/withdraw",null,null).statusCode());
        draft.put("expiresOn","2000-01-01");
        ok(request("POST",ops,"application/json",json.writeValueAsString(draft)));
        assertEquals(409,request("POST",family+"/3/publish",null,null).statusCode());
        login("direct");
        assertEquals("no_evidence",ask(question).path("type").asString());
        assertEquals(404,request("GET",second.path("citations").path(0).path("source").asString(),null,null).statusCode());
    }
}
