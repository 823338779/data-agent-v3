package dev.tool.git;

import com.fasterxml.jackson.core.io.JsonStringEncoder;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.zip.ZipFile;
import java.util.*;
import org.springframework.stereotype.Component;

/** 首次读取时固定远端分支提交，随后只浏览该提交的树和普通文件。 */
@Component
public final class GitRepository {
    private final GitHubClient github;
    private Snapshot latest;

    GitRepository(GitHubClient github) { this.github = github; }

    synchronized Snapshot open() {
        var remote = github.fetch();
        if (latest == null || !latest.sha.equals(remote.sha())) {
            try {
                latest = new Snapshot(new GitArchive(remote.file(), false), remote.sha(), remote.branch());
            } catch (IOException failure) {
                throw unavailable();
            }
        }
        return latest;
    }

    static void inspectArchive(Path file) throws IOException {
        new GitArchive(file, true);
    }

    static final class Failure extends RuntimeException {
        final String code;
        Failure(String code, String message) { super(message); this.code = code; }
    }

    static final class Snapshot {
        final String sha, branch;
        private final GitArchive archive;

        private Snapshot(GitArchive archive, String sha, String branch) {
            this.archive = archive;
            this.sha = sha;
            this.branch = branch;
        }

        Map<String, Object> list(String path, int offset) {
            String scope = scope(path);
            if (!scope.isEmpty()) requireType(scope, "directory");
            String prefix = scope.isEmpty() ? "" : scope + "/";
            Page page = new Page(offset, 50);
            for (var entry : archive.types.tailMap(prefix, true).entrySet()) {
                String name = entry.getKey();
                if (!name.startsWith(prefix) || page.more) break;
                if (name.equals(prefix)) continue;
                if ("directory".equals(entry.getValue())) name = name.substring(0, name.length() - 1);
                if (name.indexOf('/', prefix.length()) < 0 && !entry.getValue().equals("unsupported")) {
                    page.add(Map.of("path", name, "type", entry.getValue()));
                }
            }
            return result(page.data("entries"));
        }

        Map<String, Object> search(String query, String target, String path, int offset) {
            if (query == null || query.isEmpty() || query.length() > 256 || query.chars().anyMatch(c -> c == 0 || c == '\n' || c == '\r')) {
                throw invalid("query 必须是 1 到 256 个字符的单行字面文本");
            }
            String scope = scope(path);
            if (!scope.isEmpty()) requireType(scope, null);
            boolean paths = "path".equals(target);
            if (!paths && target != null && !"content".equals(target)) throw invalid("target 必须为 path 或 content");
            Page page = new Page(offset, 20);
            boolean oneFile = "file".equals(archive.types.get(scope));
            String prefix = scope.isEmpty() || oneFile ? scope : scope + "/";
            String suggestedPath = null;
            try (ZipFile zip = paths ? null : new ZipFile(archive.path.toFile())) {
                for (var entry : archive.types.tailMap(prefix, true).entrySet()) {
                    String name = entry.getKey();
                    if (!name.startsWith(prefix) || oneFile && !name.equals(scope) || page.more) break;
                    if (!"file".equals(entry.getValue())) continue;
                    if (!paths && suggestedPath == null && (name.equals(query) || name.endsWith("/" + query))) {
                        suggestedPath = name;
                    }
                    if (!paths) searchFile(zip, name, query, page);
                    else if (name.contains(query)) page.add(Map.of("path", name));
                }
            } catch (IOException failure) {
                throw unavailable();
            }
            var data = page.data("matches");
            if (suggestedPath != null && page.seen == 0) data.put("suggestedPath", suggestedPath);
            return result(data);
        }

        private void searchFile(ZipFile zip, String name, String query, Page page) throws IOException {
            // 全文件通过 UTF-8 校验后才提交命中行及相邻上下文。
            Page candidate = new Page(page);
            class Context {
                GitText.Line previous;
                String before;
                void accept(GitText.Line line) {
                    if (previous != null && previous.match() != null && !candidate.more) {
                        Map<String, Object> hit = new LinkedHashMap<>();
                        hit.put("path", name);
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
            try (InputStream input = archive.stream(zip, name)) {
                GitText.scan(input, query, context::accept);
                context.accept(null);
                page.copyFrom(candidate);
            } catch (Failure failure) {
                if (!"NOT_TEXT".equals(failure.code)) throw failure;
            }
        }

        Map<String, Object> read(String path, int startLine, Integer endLine) {
            if (scope(path).isEmpty()) throw new Failure("INVALID_PATH", "请指定仓库相对文件路径");
            if (startLine < 1 || endLine != null && endLine < startLine) throw invalid("行号从 1 开始，结束行须大于等于起始行");
            requireType(path, "file");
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
            try (ZipFile zip = new ZipFile(archive.path.toFile()); InputStream input = archive.stream(zip, path)) {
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

        private void requireType(String path, String required) {
            String type = archive.typeOf(path);
            if (type == null) throw new Failure("NOT_FOUND", "路径不存在。用 git_search 按 target=path 搜文件名，或用 git_list 核对目录。");
            if ("unsupported".equals(type) || required != null && !required.equals(type)) {
                throw new Failure("WRONG_TYPE", "所选路径类型不适用。git_list 用于目录，git_read 用于普通文件。");
            }
        }

        private Map<String, Object> result(Map<String, Object> data) {
            return Map.of("commitSha", sha, "branch", branch, "data", data);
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

    private static Failure unavailable() { return new Failure("REPOSITORY_UNAVAILABLE", "无法读取 GitHub 提交归档"); }

    private static Failure invalid(String message) { return new Failure("INVALID_ARGUMENT", message); }
}
