package dev.tool;

import dev.tool.git.GitRepository;
import org.springframework.ai.chat.model.ToolContext;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 随一次 Agent 调用传递，供该轮工具共享快照及待提交附件。 */
public final class ToolTurn {
    public static final String KEY = ToolTurn.class.getName();
    public record Artifact(UUID id, String filename, byte[] content) { }

    private final UUID sessionId;
    private final GitRepository repository;
    private final List<Artifact> artifacts = new ArrayList<>();

    public ToolTurn(UUID sessionId, GitRepository repository) {
        this.sessionId = sessionId;
        this.repository = repository;
    }

    public static ToolTurn from(ToolContext context) {
        if (context != null && context.getContext().get(KEY) instanceof ToolTurn turn) return turn;
        throw new IllegalStateException("工具执行缺少本轮上下文");
    }

    public UUID sessionId() { return sessionId; }
    public GitRepository repository() { return repository; }
    public synchronized void addArtifact(Artifact file) { artifacts.add(file); }
    public synchronized List<Artifact> artifacts() { return List.copyOf(artifacts); }
}
