package com.dataagent.app.api;

import com.dataagent.app.PostgresConversationStore;
import com.dataagent.app.account.AccountService;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.api.ChatConfigResponse;
import com.dataagent.model.api.ChatRequest;
import com.dataagent.model.config.ChatProperties;
import com.dataagent.model.config.ModelEndpoint;
import com.dataagent.model.persistence.ConversationSummary;
import com.dataagent.runtime.agent.ChatRuntime;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.tool.git.GitToolContext;
import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import tools.jackson.databind.node.ObjectNode;

/**
 * 对话服务入口：负责配置查询、历史读取、短事务受理与异步流式调度。
 */
@Service
@DependsOnDatabaseInitialization
@RequiredArgsConstructor
public class ChatService {

    /** 供配置端点生成公开模型配置的服务端设置。 */
    private final ChatProperties properties;

    /** 在多次提问间共享的持久化会话历史。 */
    private final PostgresConversationStore conversationStore;
    private final AccountService accountService;
    private final ChatRuntime runtime;
    private final TransactionTemplate transactionTemplate;

    @PostConstruct
    void interruptPreviousRuns() {
        conversationStore.interruptActive();
    }

    public ChatConfigResponse configuration() {
        ModelEndpoint chatEndpoint = this.properties.chatEndpoint();
        boolean configured = runtime.configured();
        List<String> missingEnvironmentVariables = new ArrayList<>();
        if (!configured) {
            if (!StringUtils.hasText(chatEndpoint.apiKey())) {
                missingEnvironmentVariables.add("openrouter".equals(this.properties.getProvider()) ? "OPENROUTER_API_KEY" : "APP_CHAT_APIKEY");
            }
            if (!StringUtils.hasText(chatEndpoint.model())) {
                missingEnvironmentVariables.add("APP_CHAT_MODEL");
            }
        }
        return new ChatConfigResponse(configured,
                StringUtils.hasText(chatEndpoint.model()) ? chatEndpoint.model() : null,
                List.copyOf(missingEnvironmentVariables));
    }

    public Flux<AgentEvent> stream(AccountIdentity identity, ChatRequest request) {
        if (!runtime.configured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "尚未配置对话模型，请检查服务端配置中的 provider、模型名和密钥后重启。");
        }
        String sessionId = request.getSessionId();
        String message = request.getMessage();
        // 第一步：在短事务内锁定账号、读取本轮工具凭据并登记 Run，避免后台线程读到未提交的记录。
        Sinks.Many<AgentEvent> eventSink = Sinks.many().unicast().onBackpressureBuffer();
        RunExecution run = transactionTemplate.execute(status -> {
            UUID userId = identity.userId();
            accountService.lock(userId);
            AccountToolContext account = accountService.toolContext(userId);
            RunExecution admitted = new RunExecution(identity, sessionId, UUID.randomUUID().toString(),
                    GitToolContext.forTurn(account, sessionId), eventSink::tryEmitNext, conversationStore);
            conversationStore.begin(admitted, new UserMessage(message), request.getQuestionReply());
            return admitted;
        });
        // 受理事务提交后，才在后台驱动对话或恢复工作流。
        Schedulers.boundedElastic().schedule(() -> {
            try {
                runtime.run(run, message, request.getQuestionReply());
            } finally {
                eventSink.tryEmitComplete();
            }
        });
        return eventSink.asFlux();
    }

    public List<ConversationSummary> recent(AccountIdentity identity) {
        return this.conversationStore.recent(identity);
    }

    public Optional<ObjectNode> history(AccountIdentity identity, String sessionId) {
        return this.conversationStore.snapshot(identity, sessionId).map(ConversationViewMapper::from);
    }

    public void rename(AccountIdentity identity, String sessionId, String title) {
        this.conversationStore.rename(identity, sessionId, title);
    }

    public void clearMemory(AccountIdentity identity, String sessionId) {
        this.conversationStore.clear(identity, sessionId);
    }
}
