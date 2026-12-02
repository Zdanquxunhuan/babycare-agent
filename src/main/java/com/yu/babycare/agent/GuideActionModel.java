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

/**
 * 语言模型的一次“决策调用”封装 / Wrapper around a single "decision call" to the language model.
 *
 * <p>本类把通义千问（DashScope）包装成一个受控的工具调用器：给定一段对话历史和一组工具，
 * 让模型返回“下一步要做哪一个工具调用”（而不是自由文本）。它是 {@link GuideOperationLoop}
 * 的操作大脑，导购循环每一轮都通过 {@link #next} 向模型要“下一个动作”。
 * This class wraps Qwen (DashScope) as a controlled tool caller: given a conversation history and a
 * set of tools, it asks the model to answer "which tool to call next" instead of free text. It is
 * the decision brain of {@link GuideOperationLoop}; every loop round calls {@link #next} to obtain
 * the model's next action.
 *
 * <p>关键设计 / Key decisions:
 * <ul>
 *   <li>{@code temperature=0}：同一输入尽量得到同一动作，便于复现与测试。
 *       {@code temperature=0} keeps actions reproducible for a given input, easing tests.</li>
 *   <li>{@code enableThinking=false}：关闭思考链，降低延迟与抖动。
 *       {@code enableThinking=false} disables the reasoning chain to cut latency and variance.</li>
 *   <li>异步 + 超时：{@link #next} 用 {@link CompletableFuture} 等待，超时即中断，避免线程被模型拖死。
 *       Async + timeout: {@link #next} waits on a {@link CompletableFuture} and interrupts on
 *       timeout so a slow model cannot pin the thread.</li>
 *   <li>密钥为空时 {@code model=null}：构造成功但不发请求，{@link #next} 抛 503，方便无密钥环境启动。
 *       A blank key leaves {@code model=null}: construction still succeeds, but {@link #next}
 *       throws 503, allowing the app to boot without a key.</li>
 * </ul>
 */
@Component
class GuideActionModel {
    /**
     * 暴露给模型的四个工具 / The four tools exposed to the model.
     *
     * <p>模型只能从这四项里选一个，把“自由发挥”限制在受控动作内：
     * 重新列列表、核验某一款、展示已核验结果、请求澄清。参数 schema 用
     * {@code additionalProperties(false)} 锁死，防止模型多传字段。
     * The model may only pick one of these four, bounding its freedom to controlled actions:
     * list again, verify one item, present the verified result, or ask to clarify. Each schema
     * uses {@code additionalProperties(false)} to reject extra fields from the model.
     */
    private static final List<ToolSpecification> TOOLS = List.of(
        // 重新按合并条件查询整张列表；条件与上轮相同也要重新发起，保证每轮数据都来自工具。 / Re-query the whole list under merged conditions, even when unchanged, so each turn's data comes from a tool.
        tool("list_products", "按本轮合并条件重新查本店整张列表", JsonObjectSchema.builder()),
        // 核验“已展示列表”中的某一款；phrase 是指代原话，position 是序号（当前款可省略）。 / Verify one shown item; phrase is the referring wording and position the 1-based ordinal (omittable for the current item).
        tool("verify_item", "核验已展示的一款。提供指代原话，序号从1开始；当前款可省略序号",
            JsonObjectSchema.builder().addStringProperty("phrase").addIntegerProperty("position").required("phrase")),
        // 展示本轮核验结果；必须回传工具返回的 resultId，防止模型编造。 / Present this turn's verified result; must echo the tool-provided resultId to prevent fabrication.
        tool("present", "展示本轮已核验的结果，只引用工具返回的结果编号",
            JsonObjectSchema.builder().addStringProperty("resultId").required("resultId")),
        // 用户明确指向单款却无法唯一定位时请求澄清，禁止模型猜序号。 / Request clarification when the user clearly points at one item that cannot be uniquely located; the model must not guess an ordinal.
        tool("clarify_item", "用户明确指向单款，但列表不能唯一定位，请求澄清", JsonObjectSchema.builder())
    );

    /** 真正持有模型实例；密钥为空时为 {@code null} / the real model instance; {@code null} when no API key is configured. */
    private final QwenChatModel model;

    /**
     * Spring 使用的构造器 / Spring-used constructor.
     *
     * <p>从配置读取密钥与模型名，baseUrl 固定为阿里云 DashScope 公共端点。
     * 缺少密钥时仍会构造成功（{@code model=null}），把失败推迟到真正的调用点。
     * Reads the key and model name from configuration; the baseUrl is fixed to the public
     * DashScope endpoint. A missing key still constructs successfully ({@code model=null}),
     * deferring failure to the actual call site.
     *
     * @param key  密钥，通常来自环境变量 {@code DASHSCOPE_API_KEY} / key, usually from {@code DASHSCOPE_API_KEY}
     * @param name 模型名，如 qwen-plus / model name such as qwen-plus
     */
    @Autowired
    GuideActionModel(@Value("${DASHSCOPE_API_KEY:}") String key, @Value("${babycare.model-name}") String name) {
        this(key, name, "https://dashscope.aliyuncs.com/api/v1");
    }

    /**
     * 可注入 baseUrl 的构造器，便于测试指向本地/模拟端点 / Constructor allowing a custom baseUrl for tests against local or fake endpoints.
     *
     * @param key     密钥；空白即视为未配置 / key; blank means unconfigured
     * @param name    模型名 / model name
     * @param baseUrl 服务地址 / service base URL
     */
    GuideActionModel(String key, String name, String baseUrl) {
        // 无密钥则保持 null，避免用空密钥发起必定失败的请求。 / No key means null, avoiding doomed requests with an empty key.
        model = key.isBlank() ? null : QwenChatModel.builder().apiKey(key).modelName(name)
            .baseUrl(baseUrl).temperature(0f) // 温度 0：确定性优先 / temperature 0 for determinism
            .defaultRequestParameters(QwenChatRequestParameters.builder().enableThinking(false).build()).build(); // 关闭思考链降延迟 / disable thinking chain to cut latency
    }

    /**
     * 构造一个工具声明 / Build one tool declaration.
     *
     * @param name        工具名 / tool name
     * @param description 给模型看的说明，直接影响模型能否选对动作 / description shown to the model; it directly affects action selection
     * @param schema      参数 schema 构造器 / parameter schema builder
     * @return 完整的 {@link ToolSpecification} / the assembled specification
     */
    static ToolSpecification tool(String name, String description, JsonObjectSchema.Builder schema) {
        // additionalProperties(false)：禁止模型传入未声明字段。 / Reject undeclared fields from the model.
        return ToolSpecification.builder().name(name).description(description)
            .parameters(schema.additionalProperties(false).build()).build();
    }

    /**
     * 用默认四工具集调用模型 / Call the model with the default four-tool set.
     *
     * @param history   完整对话历史（系统提示、用户数据、历史工具结果）/ full chat history
     * @param timeoutMs 超时毫秒 / timeout in milliseconds
     * @return 模型的回复（通常带一个工具调用请求）/ the model's reply, usually carrying one tool request
     * @throws TimeoutException 超时 / on timeout
     */
    AiMessage next(List<ChatMessage> history, long timeoutMs) throws TimeoutException {
        return next(history, TOOLS, timeoutMs);
    }

    /**
     * 用指定工具集调用模型，带超时保护 / Call the model with a given tool set, guarded by a timeout.
     *
     * <p>流程 / Flow:
     * <ol>
     *   <li>未配置模型直接 503 / no model configured means 503</li>
     *   <li>异步发起请求，按 {@code timeoutMs} 等待 / start async request and wait up to {@code timeoutMs}</li>
     *   <li>超时原样抛 {@link TimeoutException}，由上层决定是收束还是放弃 / propagate {@link TimeoutException}; the caller decides to wrap up or abort</li>
     *   <li>中断或其他异常统一转为 503，避免泄露底层细节 / interruption or other errors map to 503 to avoid leaking internals</li>
     *   <li>{@code finally} 中取消未完成的未来，释放后台线程 / cancel the unfinished future in {@code finally} to release the worker</li>
     * </ol>
     *
     * @param history   对话历史 / chat history
     * @param tools     允许的工具集 / allowed tool set
     * @param timeoutMs 超时毫秒 / timeout in milliseconds
     * @return 模型回复 / the model reply
     * @throws TimeoutException 等待超时 / when the wait times out
     */
    AiMessage next(List<ChatMessage> history, List<ToolSpecification> tools, long timeoutMs) throws TimeoutException {
        return complete(history, tools, timeoutMs).aiMessage();
    }

    ChatResponse complete(List<ChatMessage> history, List<ToolSpecification> tools, long timeoutMs) throws TimeoutException {
        // 没有可用模型时不发请求，直接让上层收到 503。 / Fail fast with 503 when no model is available.
        if (model == null) throw unavailable();
        var request = ChatRequest.builder().messages(history).toolSpecifications(tools).build();
        CompletableFuture<ChatResponse> pending = null;
        try {
            pending = model.chatAsync(request);
            // 只在超时窗口内等待；到期抛 TimeoutException。 / Wait only within the timeout window; throw TimeoutException when it expires.
            return pending.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            // 超时是“可预期”的收束信号，原样上抛交给循环处理。 / Timeout is an expected wrap-up signal; rethrow for the loop to handle.
            throw ex;
        } catch (InterruptedException ex) {
            // 恢复中断标记，避免吞掉线程中断状态。 / Restore the interrupt flag so the thread's interrupted state is not swallowed.
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (ExecutionException | RuntimeException ex) {
            // 底层异常统一成 503，屏蔽供应商细节。 / Normalize underlying faults into 503, hiding vendor internals.
            throw unavailable();
        } finally {
            // 请求仍在跑就取消，防止后台线程继续占用。 / Cancel a still-running request so the background thread is not held.
            if (pending != null && !pending.isDone()) pending.cancel(true);
        }
    }

    /** 统一的“服务不可用”异常 / The shared "service unavailable" exception. */
    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "导购决策服务暂不可用，请稍后重试。");
    }
}
