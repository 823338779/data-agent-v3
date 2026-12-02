package com.datagent.model;

import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.core.Timeout;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import okhttp3.Interceptor;
import okhttp3.Response;
import okio.AsyncTimeout;
import org.springframework.ai.openai.responses.OpenAiResponsesChatModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class ResponsesModelConfiguration {
    @Bean(destroyMethod = "close")
    public OpenAIClient openAiClient(@Value("${agent.model.endpoint}") URI endpoint,
            @Value("${agent.model.token}") String token, @Value("${agent.model.timeout}") Duration timeout) {
        OpenAIOkHttpClient.Builder builder = OpenAIOkHttpClient.builder().baseUrl(endpoint.toString()).apiKey(token)
                .followRedirects(false).maxRetries(0)
                .timeout(Timeout.builder().connect(timeout).write(timeout).read(Duration.ZERO).request(Duration.ZERO).build())
                .addInterceptor(chain -> startResponse(chain, endpoint, timeout));
        if (token.isBlank()) builder.removeHeaders("Authorization");
        return builder.build();
    }

    @Bean
    public OpenAiResponsesChatModel responsesChatModel(OpenAIClient client) {
        return OpenAiResponsesChatModel.builder().openAiClient(client).openAiClientAsync(client.async()).build();
    }

    /** 使用配置的完整端点。首字节到达后解除期限，允许长时间读取流。 */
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
}
