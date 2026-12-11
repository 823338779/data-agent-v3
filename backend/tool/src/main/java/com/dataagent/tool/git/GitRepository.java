package com.dataagent.tool.git;

import com.fasterxml.jackson.core.io.JsonStringEncoder;
import java.io.*;
import java.nio.charset.StandardCharsets;
import com.dataagent.tool.git.GiteaClient.GitTreeEntry;
import java.util.*;
import java.util.function.Supplier;
import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSet.FileChange;
import com.dataagent.model.account.AccountToolContext;
import lombok.Getter;
import lombok.experimental.Accessors;

/** 首次读取时固定远端分支提交，随后只浏览该提交的树和普通文件。 */
public final class GitRepository {
    private final GiteaClient giteaClient;
    private final Map<RepositoryBranch, RepositorySnapshot> snapshots = new HashMap<>();
    private final Supplier<GitChangeSet> changeSetSupplier;
    private final AccountToolContext account;

    public GitRepository(GiteaClient giteaClient, AccountToolContext account, Supplier<GitChangeSet> changeSetSupplier) {
        this.giteaClient = giteaClient.forToken(account.giteaToken() == null ? "" : account.giteaToken());
        this.account = account;
        this.changeSetSupplier = changeSetSupplier;
    }

    UUID userId() { return account.userId(); }

    GiteaClient client() {
        if (account.repositoryName() == null || account.repositoryName().isBlank()) {
            throw new GitRepositoryException("REPOSITORY_NOT_CONFIGURED", "请先在账号设置中配置 metric_store 仓库和 Gitea token。");
        }
        if (account.credentialErrorMessage() != null) throw new GitRepositoryException("CREDENTIAL_STORAGE_UNAVAILABLE", account.credentialErrorMessage());
        if (account.giteaToken() == null || account.giteaToken().isBlank()) {
            throw new GitRepositoryException("REPOSITORY_NOT_CONFIGURED", "请先在账号设置中配置 Gitea token。");
        }
        if (!GiteaClient.validToken(account.giteaToken())) {
            throw new GitRepositoryException("INVALID_TOKEN", "Gitea token 格式无效，请在账号设置中重新配置。");
        }
        return giteaClient;
    }

    void requireRepository(String repositoryName) {
        client();
        if (!account.repositoryName().equals(giteaClient.repositoryName(repositoryName))) {
            throw new GitRepositoryException("REPOSITORY_MISMATCH", "该草稿不属于当前账号绑定的仓库，请先检查账号配置。");
        }
    }

    Map<String, Object> branches(int page) { return client().branches(account.repositoryName(), page); }

    RepositorySnapshot snapshot(String branchName) { return snapshot(account.repositoryName(), branchName); }

    record RepositoryBranch(String repositoryName, String branchName) { }

    synchronized RepositorySnapshot snapshot(String repositoryName, String branchName) {
        requireRepository(repositoryName);
        List<String> missing = new ArrayList<>(2);
        if (repositoryName == null || repositoryName.isBlank()) missing.add("repository");
        if (branchName == null || branchName.isBlank()) missing.add("branch");
        if (!missing.isEmpty()) throw new GitRepositoryException(missing);
        RepositoryBranch target = new RepositoryBranch(giteaClient.repositoryName(repositoryName), branchName.strip());
        GitChangeSet draft = changeSetSupplier.get();
        if (draft != null && draft.getStatus() != GitChangeSet.Status.COMMITTED
                && target.repositoryName().equals(draft.getRepositoryName()) && target.branchName().equals(draft.getBranchName())) {
            return new RepositorySnapshot(giteaClient, target, draft.getBaseCommitSha(), draft.getFileChangesByPath());
        }
        return snapshots.computeIfAbsent(target, key -> new RepositorySnapshot(giteaClient, key, giteaClient.head(key)));
    }

    void useCommit(String repositoryName, String branchName, String commitSha) {
        RepositoryBranch target = new RepositoryBranch(repositoryName, branchName);
        snapshots.put(target, new RepositorySnapshot(giteaClient, target, commitSha));
    }

    void refresh(String repositoryName, String branchName) {
        snapshots.remove(new RepositoryBranch(repositoryName, branchName));
    }

    public static final class GitRepositoryException extends RuntimeException {
        @Getter
        @Accessors(fluent = true)
        final String code;
        final List<String> missingFields;
        GitRepositoryException(String code, String message) {
            super(message);
            this.code = code;
            this.missingFields = List.of();
        }
        GitRepositoryException(List<String> missing) {
            super("请向用户询问以下缺失信息：" + String.join("、", missing) + "。获得信息后再调用工具。");
            this.code = "MISSING_REMOTE_INFO";
            this.missingFields = List.copyOf(missing);
        }
    }

    static final class RepositorySnapshot {
        final String baseCommitSha;
        final RepositoryBranch target;
        private final GiteaClient giteaClient;
        private final GitTreeEntry root;
        private final Map<String, FileChange> fileChangesByPath;
        // 仅在本轮复用目录元数据；文件正文按需读取。
        private final Map<String, List<GitTreeEntry>> directoryEntriesByPath = new java.util.concurrent.ConcurrentHashMap<>();

        RepositorySnapshot(GiteaClient giteaClient, RepositoryBranch target, String commitSha) {
            this(giteaClient, target, commitSha, null);
        }

        RepositorySnapshot(GiteaClient giteaClient, RepositoryBranch target, String commitSha, Map<String, FileChange> fileChangesByPath) {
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
                if ("NOT_FOUND".equals(failure.code)) return null;
                throw failure;
            }
        }

        void requireParentDirectories(String path) {
            for (int slash = path.indexOf('/'); slash >= 0; slash = path.indexOf('/', slash + 1)) {
                try { resolve(path.substring(0, slash), "directory", GiteaClient.deadline()); }
                catch (GitRepositoryException failure) {
                    if ("NOT_FOUND".equals(failure.code)) return;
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
            FileChange change = fileChangesByPath == null ? null : fileChangesByPath.get(entry.path());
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
                            .findFirst().orElseThrow(RepositorySnapshot::missing);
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

        Map<String, Object> list(String path, int offset) {
            ResultPageAccumulator page = new ResultPageAccumulator(offset, 50);
            long deadlineNanos = GiteaClient.deadline();
            GitTreeEntry directory = resolve(scope(path), "directory", deadlineNanos);
            for (GitTreeEntry entry : children(directory, deadlineNanos)) {
                if (!"unsupported".equals(entry.type())) page.add(Map.of("path", entry.path(), "type", entry.type()));
                if (page.hasMore) break;
            }
            return result(page.data("entries"));
        }

        Map<String, Object> search(String query, String target, String path, int offset) {
            if (query == null || query.isEmpty() || query.length() > 256 || query.chars().anyMatch(c -> c == 0 || c == '\n' || c == '\r')) {
                throw invalid("query 必须是 1 到 256 个字符的单行字面文本");
            }
            String scope = scope(path);
            boolean searchByPath = "path".equals(target);
            if (!searchByPath && target != null && !"content".equals(target)) throw invalid("target 必须为 path 或 content");
            ResultPageAccumulator page = new ResultPageAccumulator(offset, 20);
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
                        if (name.contains(query)) page.add(Map.of("path", name));
                    } else {
                        if (suggestedPath == null && (name.equals(query) || name.endsWith("/" + query))) {
                            suggestedPath = name;
                        }
                        searchFile(entry, query, page, deadlineNanos);
                    }
                }
            }
            Map<String, Object> data = page.data("matches");
            if (suggestedPath != null && page.matchedItemCount == 0) data.put("suggestedPath", suggestedPath);
            return result(data);
        }

        private void searchFile(GitTreeEntry entry, String query, ResultPageAccumulator page, long deadlineNanos) {
            // 全文件通过 UTF-8 校验后才提交命中行及相邻上下文。
            ResultPageAccumulator candidate = new ResultPageAccumulator(page);
            class SearchMatchCollector {
                GitText.ScannedLine previous;
                String before;
                void accept(GitText.ScannedLine line) {
                    if (previous != null && previous.matchExcerpt() != null && !candidate.hasMore) {
                        Map<String, Object> hit = new LinkedHashMap<>();
                        hit.put("path", entry.path());
                        hit.put("line", previous.lineNumber());
                        hit.put("text", previous.matchExcerpt());
                        if (before != null) hit.put("before", before);
                        if (line != null) hit.put("after", line.preview());
                        candidate.add(hit);
                    }
                    before = previous == null ? null : previous.preview();
                    previous = line;
                }
            }
            SearchMatchCollector context = new SearchMatchCollector();
            try (InputStream input = openFile(entry, deadlineNanos)) {
                GitText.scan(input, query, context::accept);
                context.accept(null);
                page.copyFrom(candidate);
            } catch (IOException failure) {
                throw unavailable();
            } catch (GitRepositoryException failure) {
                if (!"NOT_TEXT".equals(failure.code)) throw failure;
            }
        }

        Map<String, Object> read(String path, int startLine, Integer endLine) {
            if (scope(path).isEmpty()) throw new GitRepositoryException("INVALID_PATH", "请指定仓库相对文件路径");
            if (startLine < 1 || endLine != null && endLine < startLine) throw invalid("行号从 1 开始，结束行须大于等于起始行");
            long deadlineNanos = GiteaClient.deadline();
            GitTreeEntry file = resolve(path, "file", deadlineNanos);
            long last = Math.min((long) startLine + 199, endLine == null ? Integer.MAX_VALUE : endLine);
            class ReadLinesCollector {
                final List<Map<String, Object>> lines = new ArrayList<>();
                int totalLineCount, returnedBytes;
                Integer nextLineNumber;
                void accept(GitText.ScannedLine line) {
                    totalLineCount = line.lineNumber();
                    if (totalLineCount < startLine || nextLineNumber != null) return;
                    int size = line.text().getBytes(StandardCharsets.UTF_8).length + (lines.isEmpty() ? 0 : 1);
                    if (totalLineCount > last || line.prefixTruncated() || returnedBytes + size > GitText.MAX_RESPONSE_BYTES) {
                        if (lines.isEmpty()) throw new GitRepositoryException("LINE_TOO_LONG", "该行超过单次读取上限 16 KiB");
                        nextLineNumber = totalLineCount;
                        return;
                    }
                    lines.add(Map.of("line", totalLineCount, "text", line.text()));
                    returnedBytes += size;
                }
            }
            ReadLinesCollector range = new ReadLinesCollector();
            try (InputStream input = openFile(file, deadlineNanos)) {
                GitText.scan(input, null, range::accept);
            } catch (IOException failure) {
                throw unavailable();
            }
            if (startLine > range.totalLineCount && !(range.totalLineCount == 0 && startLine == 1)) throw invalid("起始行超出文件范围");
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("path", path);
            data.put("startLine", startLine);
            data.put("endLine", startLine + range.lines.size() - 1);
            data.put("totalLines", range.totalLineCount);
            data.put("lines", range.lines);
            data.put("nextLine", range.nextLineNumber);
            return result(data);
        }

        private Map<String, Object> result(Map<String, Object> data) {
            if (fileChangesByPath != null) {
                return Map.of("repository", target.repositoryName(), "baseCommitSha", baseCommitSha, "branch", target.branchName(),
                        "view", "draft", "data", data);
            }
            return Map.of("repository", target.repositoryName(), "commitSha", baseCommitSha, "branch", target.branchName(), "data", data);
        }
    }

    private static final class ResultPageAccumulator {
        final int offset, pageSize;
        List<Map<String, Object>> items = new ArrayList<>();
        int matchedItemCount, estimatedResponseBytes;
        boolean hasMore;

        ResultPageAccumulator(int offset, int pageSize) {
            if (offset < 0) throw invalid("offset 必须为非负整数");
            this.offset = offset;
            this.pageSize = pageSize;
        }

        ResultPageAccumulator(ResultPageAccumulator other) {
            this(other.offset, other.pageSize);
            copyFrom(other);
            items = new ArrayList<>(other.items);
        }

        void copyFrom(ResultPageAccumulator other) {
            matchedItemCount = other.matchedItemCount;
            estimatedResponseBytes = other.estimatedResponseBytes;
            hasMore = other.hasMore;
            items = other.items;
        }

        void add(Map<String, Object> row) {
            if (matchedItemCount++ < offset) return;
            int cost = 80;
            for (Object value : row.values()) cost += JsonStringEncoder.getInstance().quoteAsUTF8(value.toString()).length;
            if (items.size() == pageSize || !items.isEmpty() && estimatedResponseBytes + cost > GitText.MAX_RESPONSE_BYTES) {
                hasMore = true;
                return;
            }
            items.add(row);
            estimatedResponseBytes += cost;
        }

        Map<String, Object> data(String field) {
            if (offset > matchedItemCount) throw invalid("offset 超出结果范围");
            Map<String, Object> data = new LinkedHashMap<>();
            data.put(field, items);
            data.put("nextOffset", hasMore ? offset + items.size() : null);
            return data;
        }
    }

    private static String scope(String path) {
        if (path == null || path.isEmpty() || ".".equals(path)) return "";
        if (!validPath(path)) throw new GitRepositoryException("INVALID_PATH", "请使用仓库相对路径");
        return path;
    }

    static boolean validPath(String path) {
        if (path.isEmpty() || path.indexOf('\\') >= 0 || path.indexOf('\0') >= 0
                || path.matches("(?s)^[A-Za-z]:.*") || path.getBytes(StandardCharsets.UTF_8).length > 4096) return false;
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) return false;
        }
        return true;
    }

    private static GitRepositoryException unavailable() { return new GitRepositoryException("REPOSITORY_UNAVAILABLE", "无法读取 Gitea 文件内容"); }

    private static GitRepositoryException invalid(String message) { return new GitRepositoryException("INVALID_ARGUMENT", message); }
}
