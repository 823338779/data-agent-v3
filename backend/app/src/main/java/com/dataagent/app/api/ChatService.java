package com.dataagent.app.api;

import com.dataagent.app.account.AccountService;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.api.ChatConfigResponse;
import com.dataagent.model.api.ChatRequest;
import com.dataagent.model.api.ChatToolDescriptor;
import com.dataagent.model.config.ChatProperties;
import com.dataagent.model.persistence.ConversationSummary;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.persistence.ConversationStore;
import com.dataagent.runtime.workflow.WorkflowStarter;
import com.dataagent.tool.git.GitToolContext;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.http.HttpStatus;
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
public class ChatService {

    /** 供配置端点生成公开模型配置的服务端设置。 */
    private final ChatProperties properties;

    /** 应用业务工具的公开目录，不包含运行专用控制工具。 */
    private final List<ToolCallback> tools;

    /** 在多次提问间共享的持久化会话历史。 */
    private final ConversationStore conversationStore;
    private final AccountService accountService;
    private final ReactAgent chatAgent;
    private final WorkflowStarter workflowStarter;
    private final TransactionTemplate transactionTemplate;

    public ChatService(ChatProperties properties, ConversationStore conversationStore, List<ToolCallback> tools,
            AccountService accountService, ReactAgent chatAgent, WorkflowStarter workflowStarter,
            TransactionTemplate transactionTemplate) {
        this.properties = properties;
        this.conversationStore = conversationStore;
        this.tools = tools.stream().sorted(Comparator.comparing(tool -> tool.getToolDefinition().name())).toList();
        this.accountService = accountService;
        this.chatAgent = chatAgent;
        this.workflowStarter = workflowStarter;
        this.transactionTemplate = transactionTemplate;
    }

    public ChatConfigResponse configuration() {
        ChatProperties.ModelEndpoint chatEndpoint = this.properties.chatEndpoint();
        boolean configured = this.chatAgent != null;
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
                chatEndpoint.baseUrl(), this.properties.getMaxIterations(), List.copyOf(missingEnvironmentVariables),
                tools.stream().map(ToolCallback::getToolDefinition)
                        .map(tool -> new ChatToolDescriptor(tool.name(), tool.description())).toList());
    }

    public Flux<AgentEvent> stream(AccountIdentity identity, ChatRequest request) {
        if (chatAgent == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "尚未配置对话模型，请检查服务端配置中的 provider、模型名和密钥后重启。");
        }
        String sessionId = request.getSessionId();
        String message = request.getMessage();
        // 第一步：在短事务内锁定账号、读取本轮工具凭据并登记 Run，避免后台线程读到未提交的记录。
        AdmittedRun admitted = transactionTemplate.execute(status -> {
            UUID userId = identity.userId();
            accountService.lock(userId);
            AccountToolContext account = accountService.toolContext(userId);
            Map<String, Object> toolContextValues = GitToolContext.forTurn(account, sessionId);
            RunStartContext start = conversationStore.begin(identity, sessionId, new UserMessage(message),
                    request.getQuestionReply());
            return new AdmittedRun(toolContextValues, start);
        });
        // 第二步：受理事务已提交，按是否领取工作流分别启动普通聊天或工作流恢复事件流。
        if (admitted.runStartContext().getWorkflowBinding() == null) {
            return runAsync(eventConsumer -> chatAgent.runChat(
                    identity, message, sessionId, admitted.toolContextValues(), request.getQuestionReply(),
                    admitted.runStartContext(), eventConsumer));
        } else {
            return runAsync(eventConsumer -> workflowStarter.resume(
                    identity, sessionId, message, admitted.toolContextValues(), admitted.runStartContext(), eventConsumer));
        }
    }

    /** 统一的异步 SSE 事件流外壳：Run 由后台任务驱动，结束时统一关闭事件流。 */
    private static Flux<AgentEvent> runAsync(Consumer<Consumer<AgentEvent>> task) {
        Sinks.Many<AgentEvent> eventSink = Sinks.many().unicast().onBackpressureBuffer();
        Schedulers.boundedElastic().schedule(() -> {
            try {
                task.accept(eventSink::tryEmitNext);
            } finally {
                eventSink.tryEmitComplete();
            }
        });
        return eventSink.asFlux();
    }

    private record AdmittedRun(Map<String, Object> toolContextValues, RunStartContext runStartContext) {}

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
