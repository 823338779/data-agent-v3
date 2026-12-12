package com.dataagent.tool.git;

import com.dataagent.model.git.GitListData;
import com.dataagent.model.git.GitListEntry;
import com.dataagent.model.git.GitReadData;
import com.dataagent.model.git.GitSearchData;
import com.dataagent.model.git.GitSearchMatch;
import com.dataagent.model.git.GitSnapshotResponse;
import com.dataagent.model.git.GitRepositoryBranch;
import com.dataagent.model.git.GitRepositoryException;
import static com.dataagent.tool.git.GitRepository.scope;
import static com.dataagent.tool.git.GitRepository.unavailable;
import static com.dataagent.tool.git.GitRepository.invalid;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import com.dataagent.model.git.GitFileChange;

final class GitRepositorySnapshot {
    final String baseCommitSha;
    final GitRepositoryBranch target;
    private final GiteaClient giteaClient;
    private final GitTreeEntry root;
    private final Map<String, GitFileChange> fileChangesByPath;
    // 仅在本轮复用目录元数据；文件正文按需读取。
    private final Map<String, List<GitTreeEntry>> directoryEntriesByPath = new java.util.concurrent.ConcurrentHashMap<>();

    GitRepositorySnapshot(GiteaClient giteaClient, GitRepositoryBranch target, String commitSha) {
        this(giteaClient, target, commitSha, null);
    }

    GitRepositorySnapshot(GiteaClient giteaClient, GitRepositoryBranch target, String commitSha, Map<String, GitFileChange> fileChangesByPath) {
        this.giteaClient = giteaClient;
        this.fileChangesByPath = fileChangesByPath;
        baseCommitSha = commitSha;
        this.target = target;
        root = new GitTreeEntry("", "directory", commitSha);
    }

    private List<GitTreeEntry> children(GitTreeEntry directory, long deadlineNanos) {
        List<GitTreeEntry> original = directory.objectSha() == null ? List.of()
                : directoryEntriesByPath.computeIfAbsent(directory.path(), path -> giteaClient.children(target.repositoryName(), directory, deadlineNanos));
        if (fileChangesByPath == null || fileChangesByPath.isEmpty()) return original;
        Map<String, GitTreeEntry> entriesByPath = new LinkedHashMap<>();
        original.forEach(entry -> entriesByPath.put(entry.path(), entry));
        String prefix = directory.path().isEmpty() ? "" : directory.path() + "/";
        fileChangesByPath.forEach((path, change) -> {
            if (!path.startsWith(prefix)) return;
            String relative = path.substring(prefix.length());
            int slash = relative.indexOf('/');
            if (slash < 0) {
                if (change.currentContent() == null) entriesByPath.remove(path);
                else entriesByPath.put(path, new GitTreeEntry(path, "file", change.originalBlobSha()));
            } else if (change.currentContent() != null) {
                String parent = prefix + relative.substring(0, slash);
                entriesByPath.putIfAbsent(parent, new GitTreeEntry(parent, "directory", null));
            }
        });
        // Git 不保存空目录；删除最后一个文件时，查询视图也移除对应目录。
        entriesByPath.values().removeIf(entry -> entry.directory()
                && fileChangesByPath.keySet().stream().anyMatch(path -> path.startsWith(entry.path() + "/"))
                && children(entry, deadlineNanos).isEmpty());
        List<GitTreeEntry> result = new ArrayList<>(entriesByPath.values());
        result.sort(Comparator.comparing(entry -> entry.path() + (entry.directory() ? "/" : "")));
        return result;
    }

    GitTreeEntry findFile(String path) {
        try { return resolve(path, "file", GiteaClient.deadline()); }
        catch (GitRepositoryException failure) {
            if ("NOT_FOUND".equals(failure.code())) return null;
            throw failure;
        }
    }

    void requireParentDirectories(String path) {
        for (int slash = path.indexOf('/'); slash >= 0; slash = path.indexOf('/', slash + 1)) {
            try { resolve(path.substring(0, slash), "directory", GiteaClient.deadline()); }
            catch (GitRepositoryException failure) {
                if ("NOT_FOUND".equals(failure.code())) return;
                throw failure;
            }
        }
    }

    String content(String path) {
        GitTreeEntry entry = findFile(path);
        if (entry == null) return null;
        try (InputStream input = openFile(entry, GiteaClient.deadline())) {
            byte[] bytes = input.readAllBytes();
            // 复用读取工具的 UTF-8 文本规则，但保存完整原文及原始换行。
            GitText.scan(new ByteArrayInputStream(bytes), null, line -> {});
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException failure) { throw unavailable(); }
    }

    private InputStream openFile(GitTreeEntry entry, long deadlineNanos) {
        GitFileChange change = fileChangesByPath == null ? null : fileChangesByPath.get(entry.path());
        return change == null ? giteaClient.file(target.repositoryName(), baseCommitSha, entry.path(), deadlineNanos)
                : new ByteArrayInputStream(change.currentContent().getBytes(StandardCharsets.UTF_8));
    }

    private GitTreeEntry resolve(String path, String required, long deadlineNanos) {
        GitTreeEntry current = root;
        if (!path.isEmpty()) {
            String prefix = "";
            for (String part : path.split("/")) {
                String child = prefix + part;
                if (!current.directory()) throw missing();
                current = children(current, deadlineNanos).stream().filter(entry -> entry.path().equals(child))
                        .findFirst().orElseThrow(GitRepositorySnapshot::missing);
                prefix = child + "/";
            }
        }
        if ("unsupported".equals(current.type()) || required != null && !required.equals(current.type())) {
            throw new GitRepositoryException("WRONG_TYPE", "git_list 用于目录，git_read 用于普通文件。");
        }
        return current;
    }

    private static GitRepositoryException missing() {
        return new GitRepositoryException("NOT_FOUND", "路径不存在。用 git_search 按 target=path 搜文件名，或用 git_list 核对目录。");
    }

    GitSnapshotResponse<GitListData> list(String path, int offset) {
        GitResultPageAccumulator<GitListEntry> page = new GitResultPageAccumulator<>(offset, 50);
        long deadlineNanos = GiteaClient.deadline();
        GitTreeEntry directory = resolve(scope(path), "directory", deadlineNanos);
        for (GitTreeEntry entry : children(directory, deadlineNanos)) {
            if (!"unsupported".equals(entry.type())) {
                page.add(new GitListEntry(entry.path(), entry.type()), entry.path(), entry.type());
            }
            if (page.hasMore) break;
        }
        return result(new GitListData(page.items, page.nextOffset()));
    }

    GitSnapshotResponse<GitSearchData> search(String query, String target, String path, int offset) {
        if (query == null || query.isEmpty() || query.length() > 256 || query.chars().anyMatch(c -> c == 0 || c == '\n' || c == '\r')) {
            throw invalid("query 必须是 1 到 256 个字符的单行字面文本");
        }
        String scope = scope(path);
        boolean searchByPath = "path".equals(target);
        if (!searchByPath && target != null && !"content".equals(target)) throw invalid("target 必须为 path 或 content");
        GitResultPageAccumulator<GitSearchMatch> page = new GitResultPageAccumulator<>(offset, 20);
        long deadlineNanos = GiteaClient.deadline();
        Deque<GitTreeEntry> pendingEntries = new ArrayDeque<>();
        pendingEntries.push(resolve(scope, null, deadlineNanos));
        String suggestedPath = null;
        while (!pendingEntries.isEmpty() && !page.hasMore) {
            GitTreeEntry entry = pendingEntries.pop();
            if (entry.directory()) {
                List<GitTreeEntry> entries = children(entry, deadlineNanos);
                for (int i = entries.size() - 1; i >= 0; i--) pendingEntries.push(entries.get(i));
            } else if ("file".equals(entry.type())) {
                String name = entry.path();
                if (searchByPath) {
                    if (name.contains(query)) page.add(new GitSearchMatch(name, null, null, null, null), name);
                } else {
                    if (suggestedPath == null && (name.equals(query) || name.endsWith("/" + query))) {
                        suggestedPath = name;
                    }
                    searchFile(entry, query, page, deadlineNanos);
                }
            }
        }
        return result(new GitSearchData(page.items, page.nextOffset(), page.matchedItemCount == 0 ? suggestedPath : null));
    }

    private void searchFile(GitTreeEntry entry, String query, GitResultPageAccumulator<GitSearchMatch> page, long deadlineNanos) {
        // 全文件通过 UTF-8 校验后才提交命中行及相邻上下文。
        GitResultPageAccumulator<GitSearchMatch> candidate = new GitResultPageAccumulator<>(page);
        GitSearchMatchCollector context = new GitSearchMatchCollector(candidate, entry);
        try (InputStream input = openFile(entry, deadlineNanos)) {
            GitText.scan(input, query, context::accept);
            context.accept(null);
            page.copyFrom(candidate);
        } catch (IOException failure) {
            throw unavailable();
        } catch (GitRepositoryException failure) {
            if (!"NOT_TEXT".equals(failure.code())) throw failure;
        }
    }

    GitSnapshotResponse<GitReadData> read(String path, int startLine, Integer endLine) {
        if (scope(path).isEmpty()) throw new GitRepositoryException("INVALID_PATH", "请指定仓库相对文件路径");
        if (startLine < 1 || endLine != null && endLine < startLine) throw invalid("行号从 1 开始，结束行须大于等于起始行");
        long deadlineNanos = GiteaClient.deadline();
        GitTreeEntry file = resolve(path, "file", deadlineNanos);
        long last = Math.min((long) startLine + 199, endLine == null ? Integer.MAX_VALUE : endLine);
        GitReadLinesCollector range = new GitReadLinesCollector(startLine, last);
        try (InputStream input = openFile(file, deadlineNanos)) {
            GitText.scan(input, null, range::accept);
        } catch (IOException failure) {
            throw unavailable();
        }
        if (startLine > range.totalLineCount && !(range.totalLineCount == 0 && startLine == 1)) throw invalid("起始行超出文件范围");
        return result(new GitReadData(path, startLine, startLine + range.lines.size() - 1, range.totalLineCount,
                range.lines, range.nextLineNumber));
    }

    private <D> GitSnapshotResponse<D> result(D data) {
        if (fileChangesByPath != null) {
            return new GitSnapshotResponse<>(target.repositoryName(), target.branchName(), null, baseCommitSha, "draft", data);
        }
        return new GitSnapshotResponse<>(target.repositoryName(), target.branchName(), baseCommitSha, null, null, data);
    }
}
