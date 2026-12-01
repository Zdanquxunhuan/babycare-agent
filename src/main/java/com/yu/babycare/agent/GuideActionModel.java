package com.yu.babycare.agent;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.community.model.dashscope.QwenChatModel;
import dev.langchain4j.community.model.dashscope.QwenChatRequestParameters;
import dev.langchain4j.data.message.*;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import java.util.List;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
class GuideActionModel {
    private static final List<ToolSpecification> TOOLS = List.of(
        tool("list_products", "按本轮合并条件重新查本店整张列表", JsonObjectSchema.builder()),
        tool("verify_item", "核验已展示的一款。提供指代原话，序号从1开始；当前款可省略序号",
            JsonObjectSchema.builder().addStringProperty("phrase").addIntegerProperty("position").required("phrase")),
        tool("present", "展示本轮已核验的结果，只引用工具返回的结果编号",
            JsonObjectSchema.builder().addStringProperty("resultId").required("resultId")),
        tool("clarify_item", "用户明确指向单款，但列表不能唯一定位，请求澄清", JsonObjectSchema.builder())
    );

    private final QwenChatModel model;

    @Autowired
    GuideActionModel(@Value("${DASHSCOPE_API_KEY:}") String key, @Value("${babycare.model-name}") String name) {
        this(key, name, "https://dashscope.aliyuncs.com/api/v1");
    }

    GuideActionModel(String key, String name, String baseUrl) {
        model = key.isBlank() ? null : QwenChatModel.builder().apiKey(key).modelName(name)
            .baseUrl(baseUrl).temperature(0f)
            .defaultRequestParameters(QwenChatRequestParameters.builder().enableThinking(false).build()).build();
    }

    static ToolSpecification tool(String name, String description, JsonObjectSchema.Builder schema) {
        return ToolSpecification.builder().name(name).description(description)
            .parameters(schema.additionalProperties(false).build()).build();
    }

    AiMessage next(List<ChatMessage> history, long timeoutMs) throws TimeoutException {
        return next(history, TOOLS, timeoutMs);
    }

    AiMessage next(List<ChatMessage> history, List<ToolSpecification> tools, long timeoutMs) throws TimeoutException {
        if (model == null) throw unavailable();
        var request = ChatRequest.builder().messages(history).toolSpecifications(tools).build();
        CompletableFuture<ChatResponse> pending = null;
        try {
            pending = model.chatAsync(request);
            return pending.get(timeoutMs, TimeUnit.MILLISECONDS).aiMessage();
        } catch (TimeoutException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (ExecutionException | RuntimeException ex) {
            throw unavailable();
        } finally {
            if (pending != null && !pending.isDone()) pending.cancel(true);
        }
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "导购决策服务暂不可用，请稍后重试。");
    }
}
