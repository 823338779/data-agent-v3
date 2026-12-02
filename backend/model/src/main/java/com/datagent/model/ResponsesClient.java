package com.datagent.model;

import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.core.Timeout;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIServiceException;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import okhttp3.Interceptor;
import okhttp3.Response;
import okio.AsyncTimeout;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.model.MessageAggregator;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.responses.OpenAiResponsesChatModel;
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions;
import org.springframework.ai.openai.responses.OpenAiResponsesException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** 单次无状态 Responses 请求。SDK 负责 HTTP、SSE 分帧及事件解码。 */
@Component
public class ResponsesClient implements ModelClient, AutoCloseable {
    private static final String TYPE = "type", NAME = "name", ARGUMENTS = "arguments", CALL_ID = "call_id";
    private static final String FUNCTION_CALL = "function_call", OUTPUT = "output", CONTENT = "content";
    private static final String MESSAGE = "message", MAX_OUTPUT_TOKENS = "max_output_tokens";
    private static final String ROLE = "role", MODEL = "model", STREAM = "stream", INPUT = "input";
    private static final String INSTRUCTIONS = "instructions", TOOLS = "tools", FUNCTION_OUTPUT = "function_call_output";
    private static final String STORE = "store", INCLUDE = "include", ENCRYPTED_REASONING = "reasoning.encrypted_content";
    private static final String AUTHORIZATION = "Authorization";
    /** 共用一个 SDK 连接池，重试由知道哪些正文已经交付的 AgentRunner 决定。 */
    private final OpenAIClient client;
    /** Spring AI 的无状态 Responses 模型，每次订阅只发起一次模型请求。 */
    private final OpenAiResponsesChatModel model;
    /** 预算和网络请求共用的 JSON 映射器。 */
    private final ObjectMapper json;

    public ResponsesClient(ObjectMapper json, @Value("${agent.model.endpoint}") URI endpoint,
            @Value("${agent.model.token}") String token, @Value("${agent.model.timeout}") Duration timeout) {
        this.json = json;
        OpenAIOkHttpClient.Builder builder = OpenAIOkHttpClient.builder().baseUrl(endpoint.toString()).apiKey(token)
                .followRedirects(false).maxRetries(0)
                .timeout(Timeout.builder().connect(timeout).write(timeout).read(Duration.ZERO).request(Duration.ZERO).build())
                .addInterceptor(chain -> startResponse(chain, endpoint, timeout));
        if (token.isBlank()) builder.removeHeaders(AUTHORIZATION);
        this.client = builder.build();
        this.model = OpenAiResponsesChatModel.builder().openAiClient(client).openAiClientAsync(client.async()).build();
    }

    /** 配置给出完整 URL。首字节期限覆盖请求和等待响应体，之后的长流可以继续读取。 */
    private static Response startResponse(Interceptor.Chain chain, URI endpoint, Duration timeout) throws IOException {
        AsyncTimeout deadline = new AsyncTimeout() {
            @Override protected void timedOut() { chain.call().cancel(); }
        };
        deadline.timeout(timeout.toNanos(), TimeUnit.NANOSECONDS);
        deadline.enter();
        Response response = null;
        try {
            response = chain.proceed(chain.request().newBuilder().url(endpoint.toURL()).build());
            if (response.isSuccessful()) response.peekBody(1);
            if (deadline.exit()) throw new SocketTimeoutException("模型请求超时");
            return response;
        } catch (IOException failure) {
            if (response != null) response.close();
            if (deadline.exit()) throw new SocketTimeoutException("模型请求超时");
            throw failure;
        } finally {
            deadline.exit();
        }
    }

    @Override
    public ModelReply complete(ModelRequest request, Consumer<String> onText) {
        // 完整输入投影还用于预算预检；传给框架的扩展字段保留同轮推理与工具关联。
        Map<String, Object> fields = json.convertValue(Map.of(INPUT, input(request), TOOLS, request.tools()),
                new TypeReference<>() {});
        OpenAiResponsesChatOptions options = OpenAiResponsesChatOptions.builder()
                .model(request.model()).maxOutputTokens(request.maxOutputTokens() > 0 ? request.maxOutputTokens() : null)
                .extraBody(fields).build();
        Prompt prompt = new Prompt(new SystemMessage(request.system()), options);
        ResponsesResult result = new ResponsesResult(json, request);
        try {
            new MessageAggregator().aggregate(model.stream(prompt)
                    .onErrorMap(CompletionException.class, Throwable::getCause)
                    .doOnNext(chunk -> result.receive(chunk, onText)),
                    result::finish).blockLast();
            return result.reply();
        } catch (OpenAiResponsesException failure) {
            throw new IllegalStateException("模型服务生成失败，错误码：" + failure.getCode(), failure);
        } catch (OpenAIIoException failure) {
            throw new InterruptedResponse(failure.getCause() instanceof SocketTimeoutException
                    ? "模型请求超时" : "模型连接中断", failure);
        } catch (OpenAIServiceException failure) {
            throw new IllegalStateException("模型服务返回 HTTP " + failure.statusCode(), failure);
        }
    }

    @Override
    public void close() {
        client.close();
    }

    /** 与框架的无状态请求保持一致，供上下文服务预估请求字节数。 */
    public static Map<String, Object> wireRequest(ModelRequest request) {
        Map<String, Object> payload = new LinkedHashMap<>(Map.of(MODEL, request.model(), INSTRUCTIONS, request.system(),
                INPUT, input(request), TOOLS, request.tools(), STREAM, true, STORE, false, INCLUDE, List.of(ENCRYPTED_REASONING)));
        if (request.maxOutputTokens() > 0) payload.put(MAX_OUTPUT_TOKENS, request.maxOutputTokens());
        return payload;
    }

    private static List<Object> input(ModelRequest request) {
        // 每次发送完整的无状态输入。推理项只在同一工具链回传，保留端点给出的标识和加密内容。
        List<Object> input = new ArrayList<>();
        for (int i = 0; i < request.messages().size(); i++) {
            Message message = request.messages().get(i);
            input.addAll(request.toolReasoning().getOrDefault(i, List.of()));
            if (Message.TOOL.equals(message.role())) {
                input.add(Map.of(TYPE, FUNCTION_OUTPUT, CALL_ID, message.toolCallId(), OUTPUT, message.content()));
                continue;
            }
            if (message.calls().isEmpty() || !message.content().isEmpty()) {
                input.add(Map.of(TYPE, MESSAGE, ROLE, message.role(), CONTENT, message.content()));
            }
            for (Message.ToolCall call : message.calls()) {
                input.add(Map.of(TYPE, FUNCTION_CALL, CALL_ID, call.id(), NAME, call.name(), ARGUMENTS, call.arguments()));
            }
        }
        return input;
    }
}
