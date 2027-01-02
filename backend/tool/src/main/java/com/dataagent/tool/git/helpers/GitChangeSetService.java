package com.dataagent.tool.git.helpers;

import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSetRepository;
import com.dataagent.model.git.GitChangeSetResponse;
import com.dataagent.model.git.GitChangeSetStatus;
import com.dataagent.model.git.GitChangedFile;
import com.dataagent.model.git.GitCommitResult;
import com.dataagent.model.git.GitCreateArguments;
import com.dataagent.model.git.GitDeleteArguments;
import com.dataagent.model.git.GitDiffEntry;
import com.dataagent.model.git.GitDiffResponse;
import com.dataagent.model.git.GitDiscardMessage;
import com.dataagent.model.git.GitDiscardResponse;
import com.dataagent.model.git.GitEditArguments;
import com.dataagent.model.git.GitFileChange;
import com.dataagent.model.git.GitRepositoryException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.UnaryOperator;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 在会话串行执行约束下管理草稿；只有 commit 会写入远端。 */
@Service
@RequiredArgsConstructor
public class GitChangeSetService {
    private final GitChangeSetRepository changeSetRepository;
    private final GiteaClient gitea;

    private GitChangeSet activeDraft(GitToolContext turn) {
        return changeSetRepository.find(turn.userId(), turn.sessionId())
                .filter(change -> change.getStatus() != GitChangeSetStatus.COMMITTED).orElse(null);
    }

    public GitRepositorySnapshot snapshot(GitToolContext turn) {
        GitChangeSet draft = activeDraft(turn);
        if (draft == null) return turn.base(gitea, null);
        return new GitRepositorySnapshot(turn.base(gitea, draft.getBaseCommitSha()), draft.getFileChangesByPath());
    }

    /** 首次编辑成功后，草稿和文件改动一起保存。 */
    private static GitChangeSet newDraft(String sessionId, GitRepositorySnapshot snapshot) {
        GitChangeSet changeSet = new GitChangeSet();
        changeSet.setChangeSetId(UUID.randomUUID().toString());
        changeSet.setSessionId(sessionId);
        changeSet.setRepositoryName(snapshot.target.repositoryName());
        changeSet.setBranchName(snapshot.target.branchName());
        changeSet.setBaseCommitSha(snapshot.baseCommitSha);
        return changeSet;
    }

    public GitChangeSetResponse create(GitToolContext turn, GitCreateArguments input) {
        requirePath(input.path());
        if (input.content() == null) {
            throw new GitRepositoryException("INVALID_ARGUMENT", "请提供完整文件内容，空文件传空字符串。", List.of("content"));
        }
        GitText.validate(input.content().getBytes(StandardCharsets.UTF_8));
        GitChangeSet draft = editableDraft(turn);
        GitRepositorySnapshot base = turn.base(gitea, draft.getBaseCommitSha());
        GitRepositorySnapshot snapshot = new GitRepositorySnapshot(base, draft.getFileChangesByPath());
        if (snapshot.findFile(input.path()) != null) throw failure("FILE_EXISTS", "文件已经存在，请使用 git_edit。");
        snapshot.requireParentDirectories(input.path());
        // Gitea 批量写入按提交前的树校验父路径，不能在同一批中把文件转换为目录。
        base.requireParentDirectories(input.path());
        return saveFile(turn, draft, input.path(), new GitFileChange(null, null, input.content()));
    }

    public GitChangeSetResponse edit(GitToolContext turn, GitEditArguments input) {
        requirePath(input.path());
        if (input.edits() == null || input.edits().isEmpty()) {
            throw new GitRepositoryException("INVALID_ARGUMENT", "请提供至少一项行编辑。", List.of("edits"));
        }
        return changeExistingFile(turn, input.path(), content -> GitLineEditor.apply(content, input.edits()));
    }

    public GitChangeSetResponse delete(GitToolContext turn, GitDeleteArguments input) {
        requirePath(input.path());
        return changeExistingFile(turn, input.path(), content -> null);
    }

    private GitChangeSet editableDraft(GitToolContext turn) {
        GitChangeSet draft = activeDraft(turn);
        if (draft == null) return newDraft(turn.sessionId(), turn.base(gitea, null));
        requireEditable(draft);
        return draft;
    }

    private GitChangeSetResponse changeExistingFile(GitToolContext turn, String path, UnaryOperator<String> change) {
        GitChangeSet draft = editableDraft(turn);
        GitRepositorySnapshot base = turn.base(gitea, draft.getBaseCommitSha());
        GitRepositorySnapshot snapshot = new GitRepositorySnapshot(base, draft.getFileChangesByPath());
        GitTreeEntry entry = snapshot.findFile(path);
        if (entry == null) throw failure("NOT_FOUND", "文件不存在，请核对路径或使用 git_create 新建文件。");
        String content = snapshot.content(entry);
        return saveFile(turn, draft, path, new GitFileChange(entry.objectSha(), content, change.apply(content)));
    }

    private GitChangeSetResponse saveFile(GitToolContext turn, GitChangeSet draft, String path, GitFileChange change) {
        GitFileChange previous = draft.getFileChangesByPath().get(path);
        if (previous != null) {
            change = new GitFileChange(previous.originalBlobSha(), previous.originalContent(), change.currentContent());
        }
        if (Objects.equals(change.originalContent(), change.currentContent())) {
            draft.getFileChangesByPath().remove(path);
        } else {
            draft.getFileChangesByPath().put(path, change);
        }
        changeSetRepository.save(turn.userId(), draft);
        return describe(draft);
    }

    public GitDiffResponse diff(GitToolContext turn, String path) {
        GitChangeSet changeSet = current(turn);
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

    public GitDiscardResponse discard(GitToolContext turn, String path) {
        GitChangeSet changeSet = current(turn);
        requireEditable(changeSet);
        if (path == null) {
            changeSetRepository.delete(turn.userId(), turn.sessionId());
            turn.refresh();
            return new GitDiscardMessage("已放弃草稿，远端未改变。");
        }
        requirePath(path);
        changeSet.getFileChangesByPath().remove(path);
        changeSetRepository.save(turn.userId(), changeSet);
        return describe(changeSet);
    }

    /**
     * 将整个草稿提交到远端。重复调用时，已确认成功的提交直接返回原结果，
     * 结果未知的提交只按变更集 ID 查询远端，避免重复创建 Git 提交。
     */
    public GitChangeSetResponse commit(GitToolContext turn, String commitMessage) {
        GitChangeSet changeSet = current(turn);
        if (changeSet.getStatus() == GitChangeSetStatus.COMMITTED) {
            turn.base(gitea, changeSet.getCommittedCommitSha());
            return describe(changeSet);
        }
        GiteaClient client = gitea.forAccount(turn.account, changeSet.getRepositoryName());
        GitCommitResult result;
        if (changeSet.getStatus() == GitChangeSetStatus.SUBMITTING) {
            result = client.findCommit(changeSet);
            if (result == null) throw failure("COMMIT_UNKNOWN", "提交结果待确认，草稿已冻结；稍后再次调用 git_commit 查询，不会重复提交。");
        } else {
            if (changeSet.getFileChangesByPath().isEmpty()) throw failure("NO_CHANGES", "没有需要提交的修改。");
            if (commitMessage == null || commitMessage.isBlank()) throw failure("INVALID_ARGUMENT", "提交说明不能为空。");
            changeSet.setCommitMessage(commitMessage.strip() + "\n\nAgent-Change-Set: " + changeSet.getChangeSetId());
            // 先持久化 SUBMITTING 冻结草稿，即使远端已提交但响应丢失，也能在下次调用时核对结果。
            changeSet.setStatus(GitChangeSetStatus.SUBMITTING);
            changeSetRepository.save(turn.userId(), changeSet);
            try {
                result = client.commit(changeSet);
            } catch (GitRepositoryException failure) {
                // 只有远端明确拒绝提交时，才允许继续编辑和重新提交。
                if ("COMMIT_REJECTED".equals(failure.code())) {
                    changeSet.setStatus(GitChangeSetStatus.DRAFT);
                    changeSetRepository.save(turn.userId(), changeSet);
                }
                throw failure;
            }
        }
        changeSet.setCommittedCommitSha(result.commitSha());
        changeSet.setCommitUrl(result.commitUrl());
        changeSet.setStatus(GitChangeSetStatus.COMMITTED);
        changeSetRepository.save(turn.userId(), changeSet);
        turn.base(gitea, result.commitSha());
        return describe(changeSet);
    }

    private GitChangeSet current(GitToolContext turn) {
        return changeSetRepository.find(turn.userId(), turn.sessionId())
                .orElseThrow(() -> failure("NO_CHANGE_SET", "当前没有修改集，请先用 git_create、git_edit 或 git_delete 修改文件。"));
    }

    private static void requireEditable(GitChangeSet changeSet) {
        if (changeSet.getStatus() != GitChangeSetStatus.DRAFT) {
            throw failure("CHANGE_SET_FROZEN", changeSet.getStatus() == GitChangeSetStatus.SUBMITTING
                    ? "提交结果待确认，草稿已冻结，请用 git_commit 查询结果。"
                    : "修改集已提交，无法撤销。再次修改文件可创建新草稿。");
        }
    }

    private static GitChangeSetResponse describe(GitChangeSet changeSet) {
        List<GitChangedFile> files = changeSet.getFileChangesByPath().entrySet().stream()
                .map(entry -> new GitChangedFile(entry.getKey(), entry.getValue().operation())).toList();
        return new GitChangeSetResponse(changeSet.getChangeSetId(), changeSet.getRepositoryName(),
                changeSet.getBranchName(), changeSet.getBaseCommitSha(), changeSet.getStatus(), files,
                changeSet.getCommittedCommitSha(), changeSet.getCommitUrl());
    }

    private static void requirePath(String path) {
        if (path == null || !GitTreeEntry.validPath(path)
                || Arrays.stream(path.split("/")).anyMatch(part -> ".git".equalsIgnoreCase(part))) {
            throw failure("INVALID_PATH", "请使用仓库相对文件路径，不可使用 .git 保留路径。");
        }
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
