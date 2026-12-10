package com.dataagent.tool.git;

import com.fasterxml.jackson.core.io.JsonStringEncoder;
import java.io.*;
import java.nio.charset.StandardCharsets;
import com.dataagent.tool.git.GiteaClient.Entry;
import java.util.*;
import java.util.function.Supplier;
import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSet.FileChange;
import com.dataagent.model.account.AccountToolContext;

/** 首次读取时固定远端分支提交，随后只浏览该提交的树和普通文件。 */
public final class GitRepository {
    private final GiteaClient gitea;
    private final Map<Target, Snapshot> snapshots = new HashMap<>();
    private final Supplier<GitChangeSet> changes;
    private final AccountToolContext account;

    public GitRepository(GiteaClient gitea, AccountToolContext account, Supplier<GitChangeSet> changes) {
        this.gitea = gitea.forToken(account.token() == null ? "" : account.token());
        this.account = account;
        this.changes = changes;
    }

    UUID userId() { return account.userId(); }

    GiteaClient client() {
        if (account.repository() == null || account.repository().isBlank()) {
            throw new GitRepositoryException("REPOSITORY_NOT_CONFIGURED", "请先在账号设置中配置 metric_store 仓库和 Gitea token。");
        }
        if (account.credentialError() != null) throw new GitRepositoryException("CREDENTIAL_STORAGE_UNAVAILABLE", account.credentialError());
        if (account.token() == null || account.token().isBlank()) {
            throw new GitRepositoryException("REPOSITORY_NOT_CONFIGURED", "请先在账号设置中配置 Gitea token。");
        }
        if (!GiteaClient.validToken(account.token())) {
            throw new GitRepositoryException("INVALID_TOKEN", "Gitea token 格式无效，请在账号设置中重新配置。");
        }
        return gitea;
    }

    void requireRepository(String repository) {
        client();
        if (!account.repository().equals(gitea.repositoryName(repository))) {
            throw new GitRepositoryException("REPOSITORY_MISMATCH", "该草稿不属于当前账号绑定的仓库，请先检查账号配置。");
        }
    }

    Map<String, Object> branches(int page) { return client().branches(account.repository(), page); }

    Snapshot snapshot(String branch) { return snapshot(account.repository(), branch); }

    record Target(String repository, String branch) { }

    synchronized Snapshot snapshot(String repository, String branch) {
        requireRepository(repository);
        List<String> missing = new ArrayList<>(2);
        if (repository == null || repository.isBlank()) missing.add("repository");
        if (branch == null || branch.isBlank()) missing.add("branch");
        if (!missing.isEmpty()) throw new GitRepositoryException(missing);
        Target target = new Target(gitea.repositoryName(repository), branch.strip());
        GitChangeSet draft = changes.get();
        if (draft != null && draft.getStatus() != GitChangeSet.Status.COMMITTED
                && target.repository().equals(draft.getRepository()) && target.branch().equals(draft.getBranch())) {
            return new Snapshot(gitea, target, draft.getBaseCommitSha(), draft.getFiles());
        }
        return snapshots.computeIfAbsent(target, key -> new Snapshot(gitea, key, gitea.head(key)));
    }

    void useCommit(String repository, String branch, String commit) {
        Target target = new Target(repository, branch);
        snapshots.put(target, new Snapshot(gitea, target, commit));
    }

    void refresh(String repository, String branch) {
        snapshots.remove(new Target(repository, branch));
    }

    public static final class GitRepositoryException extends RuntimeException {
        final String code;
        final List<String> missingFields;
        public String code() { return code; }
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

    static final class Snapshot {
        final String sha;
        final Target target;
        private final GiteaClient gitea;
        private final Entry root;
        private final Map<String, FileChange> changes;
        // 仅在本轮复用目录元数据；文件正文按需读取。
        private final Map<String, List<Entry>> directories = new java.util.concurrent.ConcurrentHashMap<>();

        Snapshot(GiteaClient gitea, Target target, String commit) {
            this(gitea, target, commit, null);
        }

        Snapshot(GiteaClient gitea, Target target, String commit, Map<String, FileChange> changes) {
            this.gitea = gitea;
            this.changes = changes;
            sha = commit;
            this.target = target;
            root = new Entry("", "directory", commit);
        }

        private List<Entry> children(Entry directory, long deadline) {
            List<Entry> original = directory.sha() == null ? List.of()
                    : directories.computeIfAbsent(directory.path(), path -> gitea.children(target.repository(), directory, deadline));
            if (changes == null || changes.isEmpty()) return original;
            Map<String, Entry> entries = new LinkedHashMap<>();
            original.forEach(entry -> entries.put(entry.path(), entry));
            String prefix = directory.path().isEmpty() ? "" : directory.path() + "/";
            changes.forEach((path, change) -> {
                if (!path.startsWith(prefix)) return;
                String relative = path.substring(prefix.length());
                int slash = relative.indexOf('/');
                if (slash < 0) {
                    if (change.currentContent() == null) entries.remove(path);
                    else entries.put(path, new Entry(path, "file", change.originalBlobSha()));
                } else if (change.currentContent() != null) {
                    String parent = prefix + relative.substring(0, slash);
                    entries.putIfAbsent(parent, new Entry(parent, "directory", null));
                }
            });
            // Git 不保存空目录；删除最后一个文件时，查询视图也移除对应目录。
            entries.values().removeIf(entry -> entry.directory()
                    && changes.keySet().stream().anyMatch(path -> path.startsWith(entry.path() + "/"))
                    && children(entry, deadline).isEmpty());
            List<Entry> result = new ArrayList<>(entries.values());
            result.sort(Comparator.comparing(entry -> entry.path() + (entry.directory() ? "/" : "")));
            return result;
        }

        Entry findFile(String path) {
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
            Entry entry = findFile(path);
            if (entry == null) return null;
            try (InputStream input = openFile(entry, GiteaClient.deadline())) {
                byte[] bytes = input.readAllBytes();
                // 复用读取工具的 UTF-8 文本规则，但保存完整原文及原始换行。
                GitText.scan(new ByteArrayInputStream(bytes), null, line -> {});
                return new String(bytes, StandardCharsets.UTF_8);
            } catch (IOException failure) { throw unavailable(); }
        }

        private InputStream openFile(Entry entry, long deadline) {
            FileChange change = changes == null ? null : changes.get(entry.path());
            return change == null ? gitea.file(target.repository(), sha, entry.path(), deadline)
                    : new ByteArrayInputStream(change.currentContent().getBytes(StandardCharsets.UTF_8));
        }

        private Entry resolve(String path, String required, long deadline) {
            Entry current = root;
            if (!path.isEmpty()) {
                String prefix = "";
                for (String part : path.split("/")) {
                    String child = prefix + part;
                    if (!current.directory()) throw missing();
                    current = children(current, deadline).stream().filter(entry -> entry.path().equals(child))
                            .findFirst().orElseThrow(Snapshot::missing);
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
            Page page = new Page(offset, 50);
            long deadline = GiteaClient.deadline();
            Entry directory = resolve(scope(path), "directory", deadline);
            for (Entry entry : children(directory, deadline)) {
                if (!"unsupported".equals(entry.type())) page.add(Map.of("path", entry.path(), "type", entry.type()));
                if (page.more) break;
            }
            return result(page.data("entries"));
        }

        Map<String, Object> search(String query, String target, String path, int offset) {
            if (query == null || query.isEmpty() || query.length() > 256 || query.chars().anyMatch(c -> c == 0 || c == '\n' || c == '\r')) {
                throw invalid("query 必须是 1 到 256 个字符的单行字面文本");
            }
            String scope = scope(path);
            boolean paths = "path".equals(target);
            if (!paths && target != null && !"content".equals(target)) throw invalid("target 必须为 path 或 content");
            Page page = new Page(offset, 20);
            long deadline = GiteaClient.deadline();
            Deque<Entry> pending = new ArrayDeque<>();
            pending.push(resolve(scope, null, deadline));
            String suggestedPath = null;
            while (!pending.isEmpty() && !page.more) {
                Entry entry = pending.pop();
                if (entry.directory()) {
                    List<Entry> entries = children(entry, deadline);
                    for (int i = entries.size() - 1; i >= 0; i--) pending.push(entries.get(i));
                } else if ("file".equals(entry.type())) {
                    String name = entry.path();
                    if (paths) {
                        if (name.contains(query)) page.add(Map.of("path", name));
                    } else {
                        if (suggestedPath == null && (name.equals(query) || name.endsWith("/" + query))) {
                            suggestedPath = name;
                        }
                        searchFile(entry, query, page, deadline);
                    }
                }
            }
            Map<String, Object> data = page.data("matches");
            if (suggestedPath != null && page.seen == 0) data.put("suggestedPath", suggestedPath);
            return result(data);
        }

        private void searchFile(Entry entry, String query, Page page, long deadline) {
            // 全文件通过 UTF-8 校验后才提交命中行及相邻上下文。
            Page candidate = new Page(page);
            class Context {
                GitText.Line previous;
                String before;
                void accept(GitText.Line line) {
                    if (previous != null && previous.match() != null && !candidate.more) {
                        Map<String, Object> hit = new LinkedHashMap<>();
                        hit.put("path", entry.path());
                        hit.put("line", previous.number());
                        hit.put("text", previous.match());
                        if (before != null) hit.put("before", before);
                        if (line != null) hit.put("after", line.preview());
                        candidate.add(hit);
                    }
                    before = previous == null ? null : previous.preview();
                    previous = line;
                }
            }
            Context context = new Context();
            try (InputStream input = openFile(entry, deadline)) {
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
            long deadline = GiteaClient.deadline();
            Entry file = resolve(path, "file", deadline);
            long last = Math.min((long) startLine + 199, endLine == null ? Integer.MAX_VALUE : endLine);
            class Range {
                final List<Map<String, Object>> lines = new ArrayList<>();
                int total, bytes;
                Integer next;
                void accept(GitText.Line line) {
                    total = line.number();
                    if (total < startLine || next != null) return;
                    int size = line.text().getBytes(StandardCharsets.UTF_8).length + (lines.isEmpty() ? 0 : 1);
                    if (total > last || line.tooLong() || bytes + size > GitText.PAGE_BYTES) {
                        if (lines.isEmpty()) throw new GitRepositoryException("LINE_TOO_LONG", "该行超过单次读取上限 16 KiB");
                        next = total;
                        return;
                    }
                    lines.add(Map.of("line", total, "text", line.text()));
                    bytes += size;
                }
            }
            Range range = new Range();
            try (InputStream input = openFile(file, deadline)) {
                GitText.scan(input, null, range::accept);
            } catch (IOException failure) {
                throw unavailable();
            }
            if (startLine > range.total && !(range.total == 0 && startLine == 1)) throw invalid("起始行超出文件范围");
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("path", path);
            data.put("startLine", startLine);
            data.put("endLine", startLine + range.lines.size() - 1);
            data.put("totalLines", range.total);
            data.put("lines", range.lines);
            data.put("nextLine", range.next);
            return result(data);
        }

        private Map<String, Object> result(Map<String, Object> data) {
            if (changes != null) {
                return Map.of("repository", target.repository(), "baseCommitSha", sha, "branch", target.branch(),
                        "view", "draft", "data", data);
            }
            return Map.of("repository", target.repository(), "commitSha", sha, "branch", target.branch(), "data", data);
        }
    }

    private static final class Page {
        final int offset, limit;
        List<Map<String, Object>> rows = new ArrayList<>();
        int seen, bytes;
        boolean more;

        Page(int offset, int limit) {
            if (offset < 0) throw invalid("offset 必须为非负整数");
            this.offset = offset;
            this.limit = limit;
        }

        Page(Page other) {
            this(other.offset, other.limit);
            copyFrom(other);
            rows = new ArrayList<>(other.rows);
        }

        void copyFrom(Page other) {
            seen = other.seen;
            bytes = other.bytes;
            more = other.more;
            rows = other.rows;
        }

        void add(Map<String, Object> row) {
            if (seen++ < offset) return;
            int cost = 80;
            for (Object value : row.values()) cost += JsonStringEncoder.getInstance().quoteAsUTF8(value.toString()).length;
            if (rows.size() == limit || !rows.isEmpty() && bytes + cost > GitText.PAGE_BYTES) {
                more = true;
                return;
            }
            rows.add(row);
            bytes += cost;
        }

        Map<String, Object> data(String field) {
            if (offset > seen) throw invalid("offset 超出结果范围");
            Map<String, Object> data = new LinkedHashMap<>();
            data.put(field, rows);
            data.put("nextOffset", more ? offset + rows.size() : null);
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
