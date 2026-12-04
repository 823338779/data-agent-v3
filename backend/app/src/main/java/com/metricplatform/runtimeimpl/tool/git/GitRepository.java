package com.metricplatform.runtimeimpl.tool.git;

import com.fasterxml.jackson.core.io.JsonStringEncoder;
import java.io.*;
import java.nio.charset.StandardCharsets;
import com.metricplatform.runtimeimpl.tool.git.GiteaClient.Entry;
import java.util.*;

/** 首次读取时固定远端分支提交，随后只浏览该提交的树和普通文件。 */
public final class GitRepository {
    private final GiteaClient gitea;
    private final Map<Target, Snapshot> snapshots = new HashMap<>();

    public GitRepository(GiteaClient gitea) { this.gitea = gitea; }

    record Target(String repository, String branch) { }

    synchronized Snapshot snapshot(String repository, String branch) {
        List<String> missing = new ArrayList<>(2);
        if (repository == null || repository.isBlank()) missing.add("repository");
        if (branch == null || branch.isBlank()) missing.add("branch");
        if (!missing.isEmpty()) throw new Failure(missing);
        Target target = new Target(gitea.repositoryName(repository), branch.strip());
        return snapshots.computeIfAbsent(target, key -> new Snapshot(gitea, key, gitea.head(key)));
    }

    static final class Failure extends RuntimeException {
        final String code;
        final List<String> missingFields;
        Failure(String code, String message) {
            super(message);
            this.code = code;
            this.missingFields = List.of();
        }
        Failure(List<String> missing) {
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
        // 仅在本轮复用目录元数据；文件正文按需读取。
        private final Map<String, List<Entry>> directories = new java.util.concurrent.ConcurrentHashMap<>();

        Snapshot(GiteaClient gitea, Target target, String commit) {
            this.gitea = gitea;
            sha = commit;
            this.target = target;
            root = new Entry("", "directory", commit);
        }

        private List<Entry> children(Entry directory, long deadline) {
            return directories.computeIfAbsent(directory.path(), path -> gitea.children(target.repository(), directory, deadline));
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
                throw new Failure("WRONG_TYPE", "git_list 用于目录，git_read 用于普通文件。");
            }
            return current;
        }

        private static Failure missing() {
            return new Failure("NOT_FOUND", "路径不存在。用 git_search 按 target=path 搜文件名，或用 git_list 核对目录。");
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
            try (InputStream input = gitea.file(target.repository(), sha, entry.path(), deadline)) {
                GitText.scan(input, query, context::accept);
                context.accept(null);
                page.copyFrom(candidate);
            } catch (IOException failure) {
                throw unavailable();
            } catch (Failure failure) {
                if (!"NOT_TEXT".equals(failure.code)) throw failure;
            }
        }

        Map<String, Object> read(String path, int startLine, Integer endLine) {
            if (scope(path).isEmpty()) throw new Failure("INVALID_PATH", "请指定仓库相对文件路径");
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
                        if (lines.isEmpty()) throw new Failure("LINE_TOO_LONG", "该行超过单次读取上限 16 KiB");
                        next = total;
                        return;
                    }
                    lines.add(Map.of("line", total, "text", line.text()));
                    bytes += size;
                }
            }
            Range range = new Range();
            try (InputStream input = gitea.file(target.repository(), sha, file.path(), deadline)) {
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
        if (!validPath(path)) throw new Failure("INVALID_PATH", "请使用仓库相对路径");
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

    private static Failure unavailable() { return new Failure("REPOSITORY_UNAVAILABLE", "无法读取 Gitea 文件内容"); }

    private static Failure invalid(String message) { return new Failure("INVALID_ARGUMENT", message); }
}
