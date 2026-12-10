package com.dataagent.app.api;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.api.ChatConfigResponse;
import com.dataagent.model.api.ChatRequest;
import com.dataagent.model.api.ChatToolDescriptor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import com.dataagent.app.account.AccountService;
import com.dataagent.app.workflow.WorkflowChatRuntime;
import com.dataagent.model.account.AccountToolContext;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.dataagent.model.agent.AgentEvent;
import org.springframework.ai.tool.ToolCallback;
import java.util.Comparator;
import com.dataagent.tool.git.GitToolContext;
import com.dataagent.model.config.ChatProperties;
import com.dataagent.runtime.persistence.ConversationStore;
import com.dataagent.model.persistence.ConversationSummary;

import org.springframework.http.HttpStatus;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

import reactor.core.publisher.Flux;
import tools.jackson.databind.node.ObjectNode;

/**
 * 每次提问创建一个 Agent，跨请求的会话历史由 ConversationStore 保存。
 */
public class ChatService {

    /** 供配置端点生成公开模型配置的服务端设置。 */
    private final ChatProperties properties;

    /** 应用业务工具的公开目录，不包含运行专用控制工具。 */
    private final List<ToolCallback> tools;

    /** 在多次提问间共享的持久化会话历史。 */
    private final ConversationStore conversationStore;
    private final AccountService accountService;
    private final WorkflowChatRuntime workflows;

    public ChatService(ChatProperties properties, ConversationStore conversationStore, List<ToolCallback> tools,
            AccountService accountService, WorkflowChatRuntime workflows) {
        this.properties = properties;
        this.conversationStore = conversationStore;
        this.tools = tools.stream().sorted(Comparator.comparing(tool -> tool.getToolDefinition().name())).toList();
        this.accountService = accountService;
        this.workflows = workflows;
    }

    public ChatConfigResponse configuration() {
        ChatProperties.ModelEndpoint chatEndpoint = this.properties.chatEndpoint();
        List<String> missingEnvironmentVariables = new ArrayList<>();
        if (!workflows.configured()) {
            if (!StringUtils.hasText(chatEndpoint.apiKey())) {
                missingEnvironmentVariables.add("openrouter".equals(this.properties.getProvider()) ? "OPENROUTER_API_KEY" : "APP_CHAT_APIKEY");
            }
            if (!StringUtils.hasText(chatEndpoint.model())) {
                missingEnvironmentVariables.add("APP_CHAT_MODEL");
            }
        }
        return new ChatConfigResponse(workflows.configured(),
                StringUtils.hasText(chatEndpoint.model()) ? chatEndpoint.model() : null,
                chatEndpoint.baseUrl(), this.properties.getMaxIterations(), List.copyOf(missingEnvironmentVariables),
                tools.stream().map(ToolCallback::getToolDefinition)
                        .map(tool -> new ChatToolDescriptor(tool.name(), tool.description())).toList());
    }

    @Transactional
    public Flux<AgentEvent> stream(AccountIdentity identity, ChatRequest request) {
        if (!workflows.configured()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "尚未配置对话模型，请检查服务端配置中的 provider、模型名和密钥后重启。");
        }
        UUID userId = identity.userId();
        // 本次 Run 的工具上下文从已认证账号读取，不接受请求方指定的账号身份。
        accountService.lock(userId);
        AccountToolContext account = accountService.toolContext(userId);
        String sessionId = request.getSessionId();
        Map<String, Object> toolContextValues = GitToolContext.forTurn(account, sessionId);
        // 工作流入口统一受理普通聊天、澄清回复和已暂停工作流的回复。
        return workflows.stream(identity, sessionId, request.getMessage(), request.getQuestionReply(),
                toolContextValues, ChatService::afterAdmissionCommit);
    }

    private static void afterAdmissionCommit(Runnable start) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            start.run();
            return;
        }
        // 受理事务提交后才启动异步执行，避免模型或工具读到尚未提交的 Run。
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                start.run();
            }
        });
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
