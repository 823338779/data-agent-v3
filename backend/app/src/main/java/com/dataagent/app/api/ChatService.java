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
import java.util.function.Supplier;
import com.dataagent.runtime.workflow.ChatWorkflow;
import com.dataagent.app.account.AccountService;
import com.dataagent.model.account.AccountToolContext;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.dataagent.model.agent.AgentEvent;
import com.dataagent.runtime.tool.executor.AgentToolCallingManager;
import com.dataagent.tool.git.GitRepository;
import com.dataagent.tool.git.GiteaClient;
import com.dataagent.tool.git.GiteaTool;
import com.dataagent.runtime.agent.hook.Hook;
import com.dataagent.runtime.agent.interceptor.Interceptor;
import com.dataagent.runtime.agent.interceptor.StreamingModelInterceptor;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.model.config.ChatProperties;
import com.dataagent.runtime.persistence.Saver;
import com.dataagent.model.persistence.ConversationSummary;
import com.dataagent.persistence.service.GitChangeSetStore;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.http.HttpStatus;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;

import reactor.core.publisher.Flux;
import tools.jackson.databind.node.ObjectNode;

/**
 * 每次提问创建一个 Agent，跨请求的会话历史由 Saver 保存。
 */
public class ChatService {

    /** 供配置端点生成公开模型配置的服务端设置。 */
    private final ChatProperties properties;

    /** 配置端点和聊天执行共用同一个工具管理器。 */
    private final AgentToolCallingManager agentToolCallingManager;

    /** 每次提问使用相同的模型和工具配置创建独立的 Agent。模型未配置时为空。 */
    private final Supplier<ReactAgent> agents;

    /** 在多次提问间共享的持久化会话历史。 */
    private final Saver saver;
    private final boolean workflowRegistered;
    private final AccountService accounts;

    private final GiteaClient gitea;
    private final GitChangeSetStore changes;

    public ChatService(ChatProperties properties, ChatModel model, Saver saver,
            AgentToolCallingManager agentToolCallingManager, List<Hook> hooks, List<Interceptor> interceptors,
            List<StreamingModelInterceptor> streamingInterceptors,
            GiteaClient gitea, GitChangeSetStore changes, AccountService accounts, ChatWorkflow workflow) {
        this.agentToolCallingManager = agentToolCallingManager;
        this.properties = properties;
        this.saver = saver;
        this.workflowRegistered = workflow != null;
        this.gitea = gitea;
        this.changes = changes;
        this.accounts = accounts;
        this.agents = model == null ? null : () -> new ReactAgent.Builder().name("runtime-assistant")
                .workflow(workflow)
                .model(model).saver(saver).agentToolCallingManager(agentToolCallingManager).hooks(hooks)
                .interceptors(interceptors).streamingInterceptors(streamingInterceptors)
                .maxIterations(properties.getMaxIterations())
                .systemPrompt("你是本平台的数据助手，帮助用户完成业务开发、数据查询和数据分析。\n"
                        + "本平台基于 dbt 的模型与语义层约定进行二次开发。业务模型和指标定义在 dbt 项目中维护，指标平台按环境发布资产并提供查询服务。").build();
    }

    public ChatConfigResponse configuration() {
        ChatProperties.ModelEndpoint chat = this.properties.chatEndpoint();
        List<String> missing = new ArrayList<>();
        if (this.agents == null) {
            if (!StringUtils.hasText(chat.apiKey())) {
                missing.add("openrouter".equals(this.properties.getProvider()) ? "OPENROUTER_API_KEY" : "APP_CHAT_APIKEY");
            }
            if (!StringUtils.hasText(chat.model())) {
                missing.add("APP_CHAT_MODEL");
            }
        }
        return new ChatConfigResponse(this.agents != null,
                StringUtils.hasText(chat.model()) ? chat.model() : null,
                chat.baseUrl(), this.properties.getMaxIterations(), List.copyOf(missing),
                agentToolCallingManager.toolDefinitions().stream()
                        .map(tool -> new ChatToolDescriptor(tool.name(), tool.description())).toList());
    }

    @Transactional
    public Flux<AgentEvent> stream(AccountIdentity identity, ChatRequest request) {
        if (this.agents == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "尚未配置对话模型，请检查服务端配置中的 provider、模型名和密钥后重启。");
        }
        UUID userId = identity.userId();
        accounts.lock(userId);
        AccountToolContext account = accounts.toolContext(userId);
        GitRepository repository = new GitRepository(gitea, account,
                () -> changes.find(userId, request.getSessionId()).orElse(null));
        return this.agents.get().stream(identity, request.getMessage(), request.getSessionId(),
                Map.of(AccountToolContext.KEY, account, GiteaTool.REPOSITORY_CONTEXT_KEY, repository),
                request.getFeedback(), ChatService::afterAdmissionCommit);
    }

    private static void afterAdmissionCommit(Runnable start) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            start.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                start.run();
            }
        });
    }

    public List<ConversationSummary> recent(AccountIdentity identity) {
        return this.saver.recent(identity);
    }

    public Optional<ObjectNode> history(AccountIdentity identity, String sessionId) {
        return this.saver.snapshot(identity, sessionId, workflowRegistered).map(ConversationViewMapper::from);
    }

    public void rename(AccountIdentity identity, String sessionId, String title) {
        this.saver.rename(identity, sessionId, title);
    }

    public void clearMemory(AccountIdentity identity, String sessionId) {
        this.saver.clear(identity, sessionId);
    }
}
