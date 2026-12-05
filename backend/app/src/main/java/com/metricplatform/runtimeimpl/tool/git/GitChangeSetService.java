package com.metricplatform.runtimeimpl.tool.git;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import com.metricplatform.runtimeimpl.git.GitChangeSet;
import com.metricplatform.runtimeimpl.git.GitChangeSet.FileChange;
import com.metricplatform.runtimeimpl.git.GitChangeSet.Status;
import com.metricplatform.runtimeimpl.persistence.service.GitChangeSetStore;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 在会话串行执行约束下管理草稿；只有 commit 会写入远端。 */
@Service
@RequiredArgsConstructor
public class GitChangeSetService {
    private final GitChangeSetStore store;

    Map<String, Object> begin(String session, GitRepository repository, String branch) {
        GitRepository.Snapshot snapshot = repository.snapshot(branch);
        GitChangeSet existing = store.find(repository.userId(), session).orElse(null);
        if (existing != null && existing.getStatus() != Status.COMMITTED) {
            if (!existing.getRepository().equals(snapshot.target.repository()) || !existing.getBranch().equals(snapshot.target.branch())) {
                throw failure("ACTIVE_CHANGE_SET", "当前会话已有其他仓库或分支的修改集，请先提交或放弃草稿。");
            }
            return describe(existing);
        }
        GitChangeSet changes = new GitChangeSet();
        changes.setId(UUID.randomUUID().toString());
        changes.setSessionId(session);
        changes.setRepository(snapshot.target.repository());
        changes.setBranch(snapshot.target.branch());
        changes.setBaseCommitSha(snapshot.sha);
        store.save(repository.userId(), changes);
        return describe(changes);
    }

    Map<String, Object> edit(String session, GitRepository repository, String path, String operation, String oldText, String newText) {
        GitChangeSet changes = draft(session, repository);
        requirePath(path);
        GitRepository.Snapshot view = repository.snapshot(changes.getRepository(), changes.getBranch());
        String current = view.content(path);
        String updated;
        if ("create".equals(operation)) {
            if (current != null) throw failure("FILE_EXISTS", "文件已经存在，请使用 replace。");
            view.requireParentDirectories(path);
            // Gitea 批量写入按提交前的树校验父路径，不能在同一批中把文件转换为目录。
            base(changes, repository).requireParentDirectories(path);
            requireText(newText);
            updated = newText;
        } else if ("replace".equals(operation)) {
            if (current == null) throw failure("NOT_FOUND", "文件不存在，请先读取或创建文件。");
            requireText(newText);
            if (oldText == null || oldText.isEmpty()) throw failure("INVALID_ARGUMENT", "oldText 不能为空。");
            int at = current.indexOf(oldText);
            if (at < 0 || current.indexOf(oldText, at + 1) >= 0) {
                throw failure("REPLACE_NOT_UNIQUE", "oldText 必须在当前文件中恰好出现一次，请重新读取并提供足够上下文。");
            }
            updated = current.substring(0, at) + newText + current.substring(at + oldText.length());
        } else if ("delete".equals(operation)) {
            if (current == null) throw failure("NOT_FOUND", "文件不存在。");
            updated = null;
        } else {
            throw failure("INVALID_ARGUMENT", "operation 只支持 create、replace、delete。");
        }
        FileChange previous = changes.getFiles().get(path);
        if (previous == null) {
            GitRepository.Snapshot base = base(changes, repository);
            GiteaClient.Entry entry = base.findFile(path);
            previous = new FileChange(entry == null ? null : entry.sha(), current, current);
        }
        if (Objects.equals(previous.originalContent(), updated)) changes.getFiles().remove(path);
        else changes.getFiles().put(path, new FileChange(previous.originalBlobSha(), previous.originalContent(), updated));
        store.save(repository.userId(), changes);
        return describe(changes);
    }

    Map<String, Object> diff(String session, GitRepository repository, String path) {
        GitChangeSet changes = current(session, repository);
        if (path != null) requirePath(path);
        Map<String, Object> result = describe(changes);
        List<Map<String, Object>> diffs = new ArrayList<>();
        changes.getFiles().forEach((name, change) -> {
            if (path == null || path.equals(name)) {
                String text = unifiedDiff(name, change);
                boolean truncated = text.length() > GitText.PAGE_BYTES;
                diffs.add(Map.of("path", name, "operation", change.operation(), "diff",
                        truncated ? text.substring(0, GitText.PAGE_BYTES) : text, "truncated", truncated));
            }
        });
        result.put("diffs", diffs);
        return result;
    }

    Map<String, Object> discard(String session, GitRepository repository, String path) {
        GitChangeSet changes = draft(session, repository);
        if (path == null) {
            store.delete(repository.userId(), session);
            repository.refresh(changes.getRepository(), changes.getBranch());
            return Map.of("message", "已放弃草稿，远端未改变。");
        }
        requirePath(path);
        changes.getFiles().remove(path);
        store.save(repository.userId(), changes);
        return describe(changes);
    }

    Map<String, Object> commit(String session, GitRepository repository, String message) {
        GitChangeSet changes = current(session, repository);
        if (changes.getStatus() == Status.COMMITTED) {
            repository.useCommit(changes.getRepository(), changes.getBranch(), changes.getCommittedSha());
            return describe(changes);
        }
        repository.requireRepository(changes.getRepository());
        GiteaClient.Commit result;
        if (changes.getStatus() == Status.SUBMITTING) {
            result = repository.client().findCommit(changes);
            if (result == null) throw failure("COMMIT_UNKNOWN", "提交结果待确认，草稿已冻结；稍后再次调用 git_commit 查询，不会重复提交。");
        } else {
            if (changes.getFiles().isEmpty()) throw failure("NO_CHANGES", "没有需要提交的修改。");
            if (message == null || message.isBlank()) throw failure("INVALID_ARGUMENT", "提交说明不能为空。");
            changes.setCommitMessage(message.strip() + "\n\nAgent-Change-Set: " + changes.getId());
            changes.setStatus(Status.SUBMITTING);
            store.save(repository.userId(), changes);
            try {
                result = repository.client().commit(changes);
            } catch (GitRepository.Failure failure) {
                if ("COMMIT_REJECTED".equals(failure.code)) {
                    changes.setStatus(Status.DRAFT);
                    store.save(repository.userId(), changes);
                }
                throw failure;
            }
        }
        changes.setCommittedSha(result.sha());
        changes.setCommitUrl(result.url());
        changes.setStatus(Status.COMMITTED);
        store.save(repository.userId(), changes);
        repository.useCommit(changes.getRepository(), changes.getBranch(), result.sha());
        return describe(changes);
    }

    private GitChangeSet current(String session, GitRepository repository) {
        return store.find(repository.userId(), session).orElseThrow(() -> failure("NO_CHANGE_SET", "请先用 git_begin_edit 指定仓库和已有分支。"));
    }

    private GitChangeSet draft(String session, GitRepository repository) {
        GitChangeSet changes = current(session, repository);
        if (changes.getStatus() != Status.DRAFT) {
            throw failure("CHANGE_SET_FROZEN", "当前修改集为 " + changes.getStatus() + "；SUBMITTING 时请用 git_commit 确认结果，COMMITTED 后用 git_begin_edit 开始新修改。");
        }
        return changes;
    }

    private GitRepository.Snapshot base(GitChangeSet changes, GitRepository repository) {
        return new GitRepository.Snapshot(repository.client(), new GitRepository.Target(changes.getRepository(), changes.getBranch()), changes.getBaseCommitSha());
    }

    private static Map<String, Object> describe(GitChangeSet changes) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("changeSetId", changes.getId());
        result.put("repository", changes.getRepository());
        result.put("branch", changes.getBranch());
        result.put("baseCommitSha", changes.getBaseCommitSha());
        result.put("status", changes.getStatus());
        result.put("files", changes.getFiles().entrySet().stream()
                .map(entry -> Map.of("path", entry.getKey(), "operation", entry.getValue().operation())).toList());
        result.put("committedSha", changes.getCommittedSha());
        result.put("commitUrl", changes.getCommitUrl());
        return result;
    }

    private static void requirePath(String path) {
        if (path == null || !GitRepository.validPath(path)
                || Arrays.stream(path.split("/")).anyMatch(part -> ".git".equalsIgnoreCase(part))) {
            throw failure("INVALID_PATH", "请使用仓库相对文件路径，不可使用 .git 保留路径。");
        }
    }

    private static void requireText(String text) {
        if (text == null) throw failure("INVALID_ARGUMENT", "请提供 newText，空字符串表示空内容。");
        try {
            GitText.scan(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), null, line -> {});
        } catch (IOException failure) { throw new IllegalStateException(failure); }
    }

    private static GitRepository.Failure failure(String code, String message) {
        return new GitRepository.Failure(code, message);
    }

    /** 用共同前后缀生成单个 unified diff hunk；保留换行差异及末行无换行标记。 */
    private static String unifiedDiff(String path, FileChange change) {
        List<String> before = lines(change.originalContent()), after = lines(change.currentContent());
        int prefix = 0, suffix = 0;
        while (prefix < Math.min(before.size(), after.size()) && before.get(prefix).equals(after.get(prefix))) prefix++;
        while (suffix < Math.min(before.size(), after.size()) - prefix
                && before.get(before.size() - suffix - 1).equals(after.get(after.size() - suffix - 1))) suffix++;
        int start = Math.max(0, prefix - 3);
        int oldEnd = Math.min(before.size(), before.size() - suffix + 3);
        int newEnd = Math.min(after.size(), after.size() - suffix + 3);
        StringBuilder diff = new StringBuilder("--- ").append(change.originalContent() == null ? "/dev/null" : "a/" + path)
                .append("\n+++ ").append(change.currentContent() == null ? "/dev/null" : "b/" + path)
                .append("\n@@ -").append(oldEnd == start ? start : start + 1).append(',').append(oldEnd - start)
                .append(" +").append(newEnd == start ? start : start + 1).append(',').append(newEnd - start).append(" @@\n");
        for (int i = start; i < prefix; i++) diffLine(diff, ' ', before.get(i));
        for (int i = prefix; i < before.size() - suffix; i++) diffLine(diff, '-', before.get(i));
        for (int i = prefix; i < after.size() - suffix; i++) diffLine(diff, '+', after.get(i));
        for (int i = before.size() - suffix; i < oldEnd; i++) diffLine(diff, ' ', before.get(i));
        return diff.toString();
    }

    private static List<String> lines(String text) {
        return text == null || text.isEmpty() ? List.of() : Arrays.asList(text.split("(?<=\n)", -1)).stream()
                .filter(line -> !line.isEmpty()).toList();
    }

    private static void diffLine(StringBuilder diff, char type, String line) {
        diff.append(type).append(line);
        if (!line.endsWith("\n")) diff.append("\n\\ No newline at end of file\n");
    }
}
