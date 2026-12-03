package com.yu.babycare.agent;

import com.yu.babycare.GuideHttpTestClient;
import com.yu.babycare.catalog.Catalog.Filter;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.JsonNode;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ActiveProfiles("default")
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties={"babycare.demo-password=guide-test","babycare.guide-loop.stores=STORE-01","babycare.planner.stores=off",
        "spring.datasource.url=jdbc:h2:mem:live-guide-loop;MODE=PostgreSQL"})
@EnabledIfEnvironmentVariable(named="BABYCARE_LIVE_LOOP", matches="1")
class LiveGuideOperationLoopTests extends GuideHttpTestClient {
    @MockitoSpyBean GuideActionModel actionModel;
    @Autowired JdbcTemplate db;

    @BeforeEach void prepare() throws Exception { login("direct"); }

    private void assertL2(JsonNode reply) {
        var expected = List.of("DEMO-003","DEMO-008","DEMO-013","DEMO-018");
        assertEquals(expected,reply.path("products").valueStream().map(p -> p.path("sku").asString()).toList(),reply::toString);
        assertEquals(2,reply.path("quantity").asInt());
        assertEquals(List.of(212,238,264,290),expected.stream().map(s -> reply.path("totals").path(s).asInt()).toList());
    }

    @RepeatedTest(3) void qwenDecidesAfterForcedWrongItem() throws Exception {
        assertEquals(22,ask("买两包纸尿裤").path("products").size());
        var wrong = ToolExecutionRequest.builder().id("injected-current").name("verify_item")
            .arguments("{\"phrase\":\"要 L 码的\"}").build();
        doReturn(AiMessage.from(wrong)).doCallRealMethod().when(actionModel).next(anyList(),anyLong());
        var reply = ask("要 L 码的");
        assertL2(reply);
        String trace = reply.path("trace").toString();
        assertTrue(trace.contains("NO_RESOLVABLE_ITEM") && trace.contains("模型工具 · list_products")
            && trace.contains("模型答复 · present") && !trace.contains("执行器收束"), trace);
    }

    @RepeatedTest(3) void qwenResumesOldPendingSelection() throws Exception {
        var skus = ask("买两包纸尿裤").path("products").valueStream().map(p -> p.path("sku").asString()).toList();
        assertEquals(22, skus.size());
        var old = new LanguageModel.Context(new Filter("纸尿裤","L",null,false,Set.of(),Set.of(),2,null,null,false),
            "请确认是列表中的第几款，可选第 1 至 22 款。",skus);
        db.update("UPDATE bc_chat_checkpoint SET context_json=? WHERE chat_id=?",json.writeValueAsString(old),chat);
        assertL2(ask("我的意思是买两包 L 码纸尿裤，不限制品牌。"));
        var second = ask("第二款呢？");
        assertEquals(1,second.path("products").size());
        assertEquals("DEMO-008",second.path("products").path(0).path("sku").asString());
        assertEquals(238,second.path("totals").path("DEMO-008").asInt());
    }
}
