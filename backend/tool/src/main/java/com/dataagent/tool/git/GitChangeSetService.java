package com.dataagent.tool.git;

import com.dataagent.model.git.GitChangeSetResponse;
import com.dataagent.model.git.GitChangedFile;
import com.dataagent.model.git.GitCommitResult;
import com.dataagent.model.git.GitDiffEntry;
import com.dataagent.model.git.GitDiffResponse;
import com.dataagent.model.git.GitDiscardMessage;
import com.dataagent.model.git.GitDiscardResponse;
import com.dataagent.model.git.GitRepositoryBranch;
import com.dataagent.model.git.GitRepositoryException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitFileChange;
import com.dataagent.model.git.GitChangeSetStatus;
import com.dataagent.model.git.GitChangeSetRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 在会话串行执行约束下管理草稿；只有 commit 会写入远端。 */
@Service
@RequiredArgsConstructor
public class GitChangeSetService {
    private final GitChangeSetRepository changeSetRepository;

    /** 复用当前会话未完成的变更集，保留首次编辑时选定的基准版本。 */
    GitChangeSetResponse begin(String sessionId, GitRepository repository) {
        GitRepositorySnapshot snapshot = repository.snapshot();
        GitChangeSet existing = changeSetRepository.find(repository.userId(), sessionId).orElse(null);
        if (existing != null && existing.getStatus() != GitChangeSetStatus.COMMITTED) {
            return describe(existing);
        }
        GitChangeSet changeSet = new GitChangeSet();
        changeSet.setChangeSetId(UUID.randomUUID().toString());
        changeSet.setSessionId(sessionId);
        changeSet.setRepositoryName(snapshot.target.repositoryName());
        changeSet.setBranchName(snapshot.target.branchName());
        changeSet.setBaseCommitSha(snapshot.baseCommitSha);
        changeSetRepository.save(repository.userId(), changeSet);
        return describe(changeSet);
    }

    GitChangeSetResponse edit(String sessionId, GitRepository repository, String path, String operation, String oldText, String newText) {
        requirePath(path);
        if ("create".equals(operation) || "replace".equals(operation)) {
            requireEditText(operation, oldText, newText);
        }
        GitChangeSet changeSet = draft(sessionId, repository.userId());
        GitRepositorySnapshot draftSnapshot = repository.snapshot();
        String currentContent = draftSnapshot.content(path);
        String updatedContent;
        if ("create".equals(operation)) {
            if (currentContent != null) throw failure("FILE_EXISTS", "文件已经存在，请使用 replace。");
            draftSnapshot.requireParentDirectories(path);
            // Gitea 批量写入按提交前的树校验父路径，不能在同一批中把文件转换为目录。
            base(changeSet, repository).requireParentDirectories(path);
            updatedContent = newText;
        } else if ("replace".equals(operation)) {
            if (currentContent == null) throw failure("NOT_FOUND", "文件不存在，请先读取或创建文件。");
            int matchStartIndex = currentContent.indexOf(oldText);
            if (matchStartIndex < 0 || currentContent.indexOf(oldText, matchStartIndex + 1) >= 0) {
                throw failure("REPLACE_NOT_UNIQUE", "oldText 必须在当前文件中恰好出现一次，请重新读取并提供足够上下文。");
            }
            updatedContent = currentContent.substring(0, matchStartIndex) + newText + currentContent.substring(matchStartIndex + oldText.length());
        } else if ("delete".equals(operation)) {
            if (currentContent == null) throw failure("NOT_FOUND", "文件不存在。");
            updatedContent = null;
        } else {
            throw failure("INVALID_ARGUMENT", "operation 只支持 create、replace、delete。");
        }
        GitFileChange previous = changeSet.getFileChangesByPath().get(path);
        if (previous == null) {
            GitRepositorySnapshot baseSnapshot = base(changeSet, repository);
            GitTreeEntry entry = baseSnapshot.findFile(path);
            previous = new GitFileChange(entry == null ? null : entry.objectSha(), currentContent, currentContent);
        }
        if (Objects.equals(previous.originalContent(), updatedContent)) changeSet.getFileChangesByPath().remove(path);
        else changeSet.getFileChangesByPath().put(path, new GitFileChange(previous.originalBlobSha(), previous.originalContent(), updatedContent));
        changeSetRepository.save(repository.userId(), changeSet);
        return describe(changeSet);
    }

    GitDiffResponse diff(String sessionId, UUID userId, String path) {
        GitChangeSet changeSet = current(sessionId, userId);
        if (path != null) requirePath(path);
        List<GitDiffEntry> diffs = new ArrayList<>();
        changeSet.getFileChangesByPath().forEach((name, change) -> {
            if (path == null || path.equals(name)) {
                String text = unifiedDiff(name, change);
                boolean truncated = text.length() > GitText.MAX_TEXT_CHARS;
                diffs.add(new GitDiffEntry(name, change.operation(),
                        truncated ? text.substring(0, GitText.MAX_TEXT_CHARS) : text, truncated));
            }
        });
        return new GitDiffResponse(describe(changeSet), diffs);
    }

    GitDiscardResponse discard(GitToolContext gitToolContext, String path) {
        GitChangeSet changeSet = draft(gitToolContext.sessionId(), gitToolContext.userId());
        if (path == null) {
            changeSetRepository.delete(gitToolContext.userId(), gitToolContext.sessionId());
            gitToolContext.refresh();
            return new GitDiscardMessage("已放弃草稿，远端未改变。");
        }
        requirePath(path);
        changeSet.getFileChangesByPath().remove(path);
        changeSetRepository.save(gitToolContext.userId(), changeSet);
        return describe(changeSet);
    }

    /**
     * 将整个草稿提交到远端。重复调用时，已确认成功的提交直接返回原结果，
     * 结果未知的提交只按变更集 ID 查询远端，避免重复创建 Git 提交。
     */
    GitChangeSetResponse commit(String sessionId, GitRepository repository, String commitMessage) {
        GitChangeSet changeSet = current(sessionId, repository.userId());
        if (changeSet.getStatus() == GitChangeSetStatus.COMMITTED) {
            repository.useCommit(changeSet.getCommittedCommitSha());
            return describe(changeSet);
        }
        repository.requireRepository(changeSet.getRepositoryName());
        GitCommitResult result;
        if (changeSet.getStatus() == GitChangeSetStatus.SUBMITTING) {
            result = repository.client().findCommit(changeSet);
            if (result == null) throw failure("COMMIT_UNKNOWN", "提交结果待确认，草稿已冻结；稍后再次调用 git_commit 查询，不会重复提交。");
        } else {
            if (changeSet.getFileChangesByPath().isEmpty()) throw failure("NO_CHANGES", "没有需要提交的修改。");
            if (commitMessage == null || commitMessage.isBlank()) throw failure("INVALID_ARGUMENT", "提交说明不能为空。");
            changeSet.setCommitMessage(commitMessage.strip() + "\n\nAgent-Change-Set: " + changeSet.getChangeSetId());
            // 先持久化 SUBMITTING 冻结草稿，即使远端已提交但响应丢失，也能在下次调用时核对结果。
            changeSet.setStatus(GitChangeSetStatus.SUBMITTING);
            changeSetRepository.save(repository.userId(), changeSet);
            try {
                result = repository.client().commit(changeSet);
            } catch (GitRepositoryException failure) {
                // 只有远端明确拒绝提交时，才允许继续编辑和重新提交。
                if ("COMMIT_REJECTED".equals(failure.code())) {
                    changeSet.setStatus(GitChangeSetStatus.DRAFT);
                    changeSetRepository.save(repository.userId(), changeSet);
                }
                throw failure;
            }
        }
        changeSet.setCommittedCommitSha(result.commitSha());
        changeSet.setCommitUrl(result.commitUrl());
        changeSet.setStatus(GitChangeSetStatus.COMMITTED);
        changeSetRepository.save(repository.userId(), changeSet);
        repository.useCommit(result.commitSha());
        return describe(changeSet);
    }

    private GitChangeSet current(String sessionId, UUID userId) {
        return changeSetRepository.find(userId, sessionId).orElseThrow(() -> failure("NO_CHANGE_SET", "请先用 git_begin_edit 开始代码修改集。"));
    }

    private GitChangeSet draft(String sessionId, UUID userId) {
        GitChangeSet changeSet = current(sessionId, userId);
        if (changeSet.getStatus() != GitChangeSetStatus.DRAFT) {
            throw failure("CHANGE_SET_FROZEN", "当前修改集为 " + changeSet.getStatus() + "；SUBMITTING 时请用 git_commit 确认结果，COMMITTED 后用 git_begin_edit 开始新修改。");
        }
        return changeSet;
    }

    private GitRepositorySnapshot base(GitChangeSet changeSet, GitRepository repository) {
        return new GitRepositorySnapshot(repository.client(), new GitRepositoryBranch(changeSet.getRepositoryName(), changeSet.getBranchName()), changeSet.getBaseCommitSha());
    }

    private static GitChangeSetResponse describe(GitChangeSet changeSet) {
        List<GitChangedFile> files = changeSet.getFileChangesByPath().entrySet().stream()
                .map(entry -> new GitChangedFile(entry.getKey(), entry.getValue().operation())).toList();
        return new GitChangeSetResponse(changeSet.getChangeSetId(), changeSet.getRepositoryName(),
                changeSet.getBranchName(), changeSet.getBaseCommitSha(), changeSet.getStatus(), files,
                changeSet.getCommittedCommitSha(), changeSet.getCommitUrl());
    }

    private static void requirePath(String path) {
        if (path == null || !GitRepository.validPath(path)
                || Arrays.stream(path.split("/")).anyMatch(part -> ".git".equalsIgnoreCase(part))) {
            throw failure("INVALID_PATH", "请使用仓库相对文件路径，不可使用 .git 保留路径。");
        }
    }

    private static void requireEditText(String operation, String oldText, String newText) {
        List<String> missing = new ArrayList<>();
        if ("replace".equals(operation) && (oldText == null || oldText.isEmpty())) missing.add("oldText");
        if (newText == null) missing.add("newText");
        if (!missing.isEmpty()) {
            String required = "create".equals(operation)
                    ? "newText 必须是完整文件内容，只有创建空文件时才传空字符串"
                    : "oldText 必须是唯一匹配的非空原文，newText 是替换后的片段，删除片段时传空字符串";
            throw new GitRepositoryException("INVALID_ARGUMENT",
                    "git_edit " + operation + " 缺少 " + String.join("、", missing) + "。" + required
                            + "。请保留原 path，补齐后再调用，不要换文件试探。", missing);
        }
        try {
            GitText.scan(new ByteArrayInputStream(newText.getBytes(StandardCharsets.UTF_8)), null, line -> {});
        } catch (IOException failure) { throw new IllegalStateException(failure); }
    }

    private static GitRepositoryException failure(String code, String commitMessage) {
        return new GitRepositoryException(code, commitMessage);
    }

    /** 用共同前后缀生成单个 unified diff hunk；保留换行差异及末行无换行标记。 */
    private static String unifiedDiff(String path, GitFileChange change) {
        List<String> originalLines = lines(change.originalContent()), updatedLines = lines(change.currentContent());
        int commonPrefixLineCount = 0, commonSuffixLineCount = 0;
        while (commonPrefixLineCount < Math.min(originalLines.size(), updatedLines.size()) && originalLines.get(commonPrefixLineCount).equals(updatedLines.get(commonPrefixLineCount))) commonPrefixLineCount++;
        while (commonSuffixLineCount < Math.min(originalLines.size(), updatedLines.size()) - commonPrefixLineCount
                && originalLines.get(originalLines.size() - commonSuffixLineCount - 1).equals(updatedLines.get(updatedLines.size() - commonSuffixLineCount - 1))) commonSuffixLineCount++;
        int start = Math.max(0, commonPrefixLineCount - 3);
        int oldEnd = Math.min(originalLines.size(), originalLines.size() - commonSuffixLineCount + 3);
        int newEnd = Math.min(updatedLines.size(), updatedLines.size() - commonSuffixLineCount + 3);
        StringBuilder diff = new StringBuilder("--- ").append(change.originalContent() == null ? "/dev/null" : "a/" + path)
                .append("\n+++ ").append(change.currentContent() == null ? "/dev/null" : "b/" + path)
                .append("\n@@ -").append(oldEnd == start ? start : start + 1).append(',').append(oldEnd - start)
                .append(" +").append(newEnd == start ? start : start + 1).append(',').append(newEnd - start).append(" @@\n");
        for (int i = start; i < commonPrefixLineCount; i++) diffLine(diff, ' ', originalLines.get(i));
        for (int i = commonPrefixLineCount; i < originalLines.size() - commonSuffixLineCount; i++) diffLine(diff, '-', originalLines.get(i));
        for (int i = commonPrefixLineCount; i < updatedLines.size() - commonSuffixLineCount; i++) diffLine(diff, '+', updatedLines.get(i));
        for (int i = originalLines.size() - commonSuffixLineCount; i < oldEnd; i++) diffLine(diff, ' ', originalLines.get(i));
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
