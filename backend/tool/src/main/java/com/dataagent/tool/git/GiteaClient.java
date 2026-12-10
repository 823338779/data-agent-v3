package com.dataagent.tool.git;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSet.FileChange;

/** 通过 Gitea REST 读取分支、目录树和文件对象，响应仅在内存中处理。 */
@Component
public final class GiteaClient {
    record GitTreeEntry(String path, String type, String objectSha) {
        boolean directory() { return "directory".equals(type); }
        private byte[] sortKey() {
            return (directory() ? path + "/" : path).getBytes(StandardCharsets.UTF_8);
        }
    }

    private static final String JSON_MEDIA_TYPE = "application/json";
    private static final int MAX_METADATA_RESPONSE_BYTES = 256 * 1024, MAX_TREE_RESPONSE_BYTES = 16 * 1024 * 1024;
    private static final int MAX_BLOB_RESPONSE_BYTES = 100 * 1024 * 1024;
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper jsonMapper = new ObjectMapper();
    private final URI api;
    private final String token;

    @Autowired
    public GiteaClient(@Value("${app.chat.gitea.api-url}") String apiUrl) {
        this(apiUrl, "");
    }

    GiteaClient(String apiUrl, String token) {
        this.api = URI.create(apiUrl.strip().replaceFirst("/+$", ""));
        if (!httpUrl(api) || api.getRawQuery() != null || !api.getRawPath().endsWith("/api/v1")) {
            throw new IllegalArgumentException("Gitea API 地址应为实例的 HTTP(S) 地址并以 /api/v1 结尾");
        }
        this.token = token.strip();
    }

    /** 凭据只属于本次账号客户端，连接池不保存认证信息。 */
    public GiteaClient forToken(String accountToken) {
        return new GiteaClient(api.toString(), accountToken);
    }

    /** Token 必须能安全作为认证头传输，错误信息不包含凭据原文。 */
    public static boolean validToken(String token) {
        return token != null && token.strip().matches("[\\x21-\\x7e]+");
    }

    static long deadline() {
        return System.nanoTime() + TIMEOUT.toNanos();
    }

    String head(GitRepository.RepositoryBranch target) {
        String encodedBranchName = URLEncoder.encode(target.branchName(), StandardCharsets.UTF_8).replace("+", "%20");
        JsonNode commit = json(target.repositoryName(), "/branches/" + encodedBranchName, MAX_METADATA_RESPONSE_BYTES, deadline()).path("commit");
        return objectId(commit.path("id"));
    }

    Map<String, Object> branches(String repositoryName, int page) {
        if (page < 1) throw new GitRepository.GitRepositoryException("INVALID_ARGUMENT", "page 必须是从 1 开始的页码。");
        HttpResponse<byte[]> response = request(repositoryName, "/branches?limit=30&page=" + page,
                JSON_MEDIA_TYPE, MAX_METADATA_RESPONSE_BYTES, deadline());
        JsonNode items = parseJson(response.body());
        // Gitea 的空仓库可能将空分支列表编码为 JSON null。
        if (!items.isArray() && !items.isNull()) throw unavailable("Gitea 分支响应缺少列表。");
        List<String> names = new ArrayList<>();
        for (JsonNode item : items) {
            JsonNode name = item.path("name");
            if (!name.isTextual() || name.textValue().isBlank()) throw unavailable("Gitea 返回了无效的分支名。");
            names.add(name.textValue());
        }
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        data.put("branches", names);
        if (response.headers().allValues("Link").stream().anyMatch(link -> link.contains("rel=\"next\""))) {
            data.put("nextPage", (long) page + 1);
        }
        return Map.of("repository", repositoryName, "data", data);
    }

    List<GitTreeEntry> children(String repositoryName, GitTreeEntry directory, long deadlineNanos) {
        List<GitTreeEntry> entries = new ArrayList<>();
        String prefix = directory.path().isEmpty() ? "" : directory.path() + "/";
        for (int page = 1; ; page++) {
            JsonNode result = json(repositoryName, "/git/trees/" + directory.objectSha() + "?page=" + page, MAX_TREE_RESPONSE_BYTES, deadlineNanos);
            JsonNode tree = result.path("tree");
            if (!tree.isArray()) throw unavailable("Gitea 目录响应缺少条目列表。");
            appendEntries(entries, prefix, tree);
            if (!result.path("truncated").asBoolean()) break;
            if (tree.isEmpty() || result.path("page").asInt() != page) throw unavailable("Gitea 目录分页响应无效。");
        }
        entries.sort((left, right) -> Arrays.compareUnsigned(left.sortKey(), right.sortKey()));
        return entries;
    }

    private static void appendEntries(List<GitTreeEntry> entries, String prefix, JsonNode tree) {
        for (JsonNode item : tree) {
            String name = item.path("path").asText();
            if (name.contains("/") || !GitRepository.validPath(prefix + name) || name.isEmpty()) {
                throw unavailable("Gitea 目录响应包含无效路径。");
            }
            String type = switch (item.path("mode").asText()) {
                case "040000" -> "directory";
                case "100644", "100755" -> "file";
                default -> "unsupported";
            };
            entries.add(new GitTreeEntry(prefix + name, type, objectId(item.path("sha"))));
        }
    }

    InputStream file(String repositoryName, String commitSha, String path, long deadlineNanos) {
        String encodedBranchName = URLEncoder.encode(path, StandardCharsets.UTF_8).replace("+", "%20").replace("%2F", "/");
        return new ByteArrayInputStream(request(repositoryName, "/raw/" + encodedBranchName + "?ref=" + commitSha,
                "application/octet-stream", MAX_BLOB_RESPONSE_BYTES, deadlineNanos).body());
    }

    record GitCommitResult(String commitSha, String commitUrl) {}

    /** 单次请求提交所有文件；发生通信异常时不重试写入。 */
    GitCommitResult commit(GitChangeSet changeSet) {
        List<Map<String, Object>> files = new ArrayList<>();
        changeSet.getFileChangesByPath().forEach((path, change) -> {
            Map<String, Object> file = new LinkedHashMap<>();
            file.put("path", path);
            file.put("operation", change.operation());
            if (change.originalBlobSha() != null) file.put("sha", change.originalBlobSha());
            if (change.currentContent() != null) {
                file.put("content", Base64.getEncoder().encodeToString(change.currentContent().getBytes(StandardCharsets.UTF_8)));
            }
            files.add(file);
        });
        try {
            byte[] body = jsonMapper.writeValueAsBytes(Map.of("branch", changeSet.getBranchName(), "message", changeSet.getCommitMessage(), "files", files));
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(api + "/repos/" + changeSet.getRepositoryName() + "/contents"))
                    .timeout(TIMEOUT).header("Accept", JSON_MEDIA_TYPE).header("Content-Type", JSON_MEDIA_TYPE)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));
            if (!token.isEmpty()) request.header("Authorization", "token " + token);
            HttpResponse<byte[]> response = HTTP_CLIENT.send(request.build(), info ->
                    new SizeLimitedBodySubscriber<>(HttpResponse.BodySubscribers.ofByteArray(), MAX_TREE_RESPONSE_BYTES));
            int status = response.statusCode();
            if (status == 401 || status == 403) {
                throw new GitRepository.GitRepositoryException("COMMIT_REJECTED", status == 401
                        ? "Gitea 认证失败（HTTP 401），草稿已保留。请在账号设置中更新 Gitea token。"
                        : "Gitea 拒绝写入（HTTP 403），草稿已保留。请检查 token 的 write:repository 权限及账号的仓库写权限。");
            }
            if (status == 400 || status == 401 || status == 403 || status == 404 || status == 409 || status == 422 || status == 423) {
                throw new GitRepository.GitRepositoryException("COMMIT_REJECTED", "Gitea 拒绝提交（HTTP " + status
                        + "），草稿已保留。请核对文件是否变化、已有分支及写入权限；冲突时放弃草稿并基于新版本重新编辑。");
            }
            if (status != 201) throw unknownCommit();
            JsonNode commit = parseJson(response.body()).path("commit");
            return new GitCommitResult(objectId(commit.path("sha")), commit.path("html_url").asText());
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw unknownCommit();
        } catch (IOException failure) {
            throw unknownCommit();
        } catch (GitRepository.GitRepositoryException failure) {
            if ("COMMIT_REJECTED".equals(failure.code)) throw failure;
            throw unknownCommit();
        }
    }

    /** 核对提交标记、父版本文件 SHA 和提交后的内容；查不到时保持 SUBMITTING。 */
    GitCommitResult findCommit(GitChangeSet changeSet) {
        String headCommitSha = head(new GitRepository.RepositoryBranch(changeSet.getRepositoryName(), changeSet.getBranchName()));
        long deadlineNanos = deadline();
        for (int page = 1; ; page++) {
            HttpResponse<byte[]> response = request(changeSet.getRepositoryName(), "/commits?sha=" + headCommitSha + "&limit=30&page=" + page,
                    JSON_MEDIA_TYPE, MAX_TREE_RESPONSE_BYTES, deadlineNanos);
            JsonNode commits = parseJson(response.body());
            for (JsonNode item : commits) {
                if (!changeSet.getCommitMessage().equals(item.path("commit").path("message").asText().stripTrailing())) continue;
                if (item.path("parents").size() != 1) continue;
                String commitSha = objectId(item.path("sha"));
                String parentCommitSha = objectId(item.path("parents").get(0).path("sha"));
                GitRepository.RepositoryBranch target = new GitRepository.RepositoryBranch(changeSet.getRepositoryName(), changeSet.getBranchName());
                GitRepository.RepositorySnapshot parentSnapshot = new GitRepository.RepositorySnapshot(this, target, parentCommitSha);
                GitRepository.RepositorySnapshot commitSnapshot = new GitRepository.RepositorySnapshot(this, target, commitSha);
                boolean matches = true;
                for (Map.Entry<String, FileChange> entry : changeSet.getFileChangesByPath().entrySet()) {
                    GitTreeEntry original = parentSnapshot.findFile(entry.getKey());
                    if (!java.util.Objects.equals(original == null ? null : original.objectSha(), entry.getValue().originalBlobSha())
                            || !java.util.Objects.equals(commitSnapshot.content(entry.getKey()), entry.getValue().currentContent())) {
                        matches = false;
                        break;
                    }
                }
                if (matches) return new GitCommitResult(commitSha, item.path("html_url").asText());
            }
            if (response.headers().allValues("Link").stream().noneMatch(link -> link.contains("rel=\"next\""))) break;
        }
        return null;
    }

    private static GitRepository.GitRepositoryException unknownCommit() {
        return new GitRepository.GitRepositoryException("COMMIT_UNKNOWN", "提交结果待确认，草稿保持 SUBMITTING；再次调用 git_commit 只查询结果，不会重复提交。");
    }

    private static String objectId(JsonNode value) {
        String objectSha = value.asText();
        if (!objectSha.matches("(?:[0-9a-f]{40}|[0-9a-f]{64})")) throw unavailable("Gitea 返回了无效的对象标识。");
        return objectSha;
    }

    private JsonNode json(String repositoryName, String path, int maxResponseBytes, long deadlineNanos) {
        JsonNode result = parseJson(request(repositoryName, path, JSON_MEDIA_TYPE, maxResponseBytes, deadlineNanos).body());
        if (!result.isObject()) throw unavailable("Gitea 未返回有效的 JSON 对象。");
        return result;
    }

    private JsonNode parseJson(byte[] body) {
        try {
            JsonNode result = jsonMapper.readTree(body);
            if (result == null || result.isMissingNode()) throw unavailable("Gitea 返回了空响应。");
            return result;
        } catch (IOException invalid) {
            throw unavailable("无法解析 Gitea 响应。");
        }
    }

    private HttpResponse<byte[]> request(String repositoryName, String path, String accept, int maxResponseBytes, long deadlineNanos) {
        try {
            URI uri = URI.create(api + "/repos/" + repositoryName + path);
            return get(api, uri, accept, maxResponseBytes, deadlineNanos);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable("Gitea 请求已中断，请重试。");
        } catch (IOException | IllegalArgumentException failed) {
            throw unavailable("请核对 Gitea 配置和网络后重试。");
        }
    }

    public String repositoryName(String repositoryName) {
        if (repositoryName == null || repositoryName.isBlank()) throw new GitRepository.GitRepositoryException(List.of("repository"));
        String name = repositoryName.strip();
        if (name.contains("://")) {
            URI remote;
            try {
                remote = URI.create(name);
            } catch (IllegalArgumentException invalid) {
                throw invalidRepository();
            }
            if (!api.getHost().equalsIgnoreCase(remote.getHost()) || remote.getRawQuery() != null
                    || remote.getRawFragment() != null) throw invalidRepository();
            if ("ssh".equalsIgnoreCase(remote.getScheme()) && "git".equals(remote.getUserInfo())) {
                name = remote.getRawPath().replaceFirst("^/", "");
            } else {
                String webPrefix = api.getRawPath().substring(0, api.getRawPath().length() - "/api/v1".length()) + "/";
                if (!httpUrl(remote) || !sameOrigin(api, remote) || !remote.getRawPath().startsWith(webPrefix)) {
                    throw invalidRepository();
                }
                name = remote.getRawPath().substring(webPrefix.length());
            }
        } else if (name.startsWith("git@")) {
            String prefix = "git@" + api.getHost() + ":";
            if (!name.regionMatches(true, 0, prefix, 0, prefix.length())) throw invalidRepository();
            name = name.substring(prefix.length());
        }
        name = name.replaceFirst("/$", "").replaceFirst("\\.git$", "");
        if (!name.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+") || name.startsWith("./") || name.startsWith("../")
                || name.endsWith("/.") || name.endsWith("/..")) {
            throw invalidRepository();
        }
        return name.toLowerCase(Locale.ROOT);
    }

    private HttpResponse<byte[]> get(URI api, URI uri, String accept, int maxResponseBytes, long deadlineNanos)
            throws InterruptedException, IOException {
        for (int redirects = 0; redirects <= 5; redirects++) {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0) throw unavailable("Gitea 请求超时，请重试。");
            HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(Duration.ofNanos(remainingNanos))
                    .header("Accept", accept);
            if (!token.isEmpty() && sameOrigin(api, uri)) request.header("Authorization", "token " + token);
            CompletableFuture<HttpResponse<byte[]>> future = HTTP_CLIENT.sendAsync(request.GET().build(), info -> {
                int status = info.statusCode();
                if (redirect(status)) return new SizeLimitedBodySubscriber<>(HttpResponse.BodySubscribers.<byte[]>replacing(null), MAX_METADATA_RESPONSE_BYTES);
                if (status == 401) throw unavailable("Gitea 认证失败（HTTP 401），请在账号设置中更新 token。");
                if (status == 403) throw unavailable("Gitea 拒绝访问（HTTP 403），请检查当前账号 token 的仓库权限。");
                if (status != 200) throw unavailable("Gitea 返回 HTTP " + status + "，请核对仓库、分支、令牌权限和请求额度。");
                if (info.headers().firstValueAsLong("Content-Length").orElse(0) > maxResponseBytes) throw tooLarge();
                return new SizeLimitedBodySubscriber<>(HttpResponse.BodySubscribers.ofByteArray(), maxResponseBytes);
            });
            HttpResponse<byte[]> response;
            try {
                response = future.get(remainingNanos, TimeUnit.NANOSECONDS);
            } catch (TimeoutException timeout) {
                throw unavailable("Gitea 请求超时，请重试。");
            } catch (ExecutionException failed) {
                for (Throwable cause = failed.getCause(); cause != null; cause = cause.getCause()) {
                    if (cause instanceof GitRepository.GitRepositoryException known) throw known;
                }
                throw new IOException("Gitea HTTP 请求失败", failed);
            } finally {
                future.cancel(true);
            }
            if (!redirect(response.statusCode())) return response;
            URI next = uri.resolve(response.headers().firstValue("Location")
                    .orElseThrow(() -> unavailable("Gitea 重定向缺少下载地址。")));
            if (!httpUrl(next) || ("https".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(next.getScheme()))) {
                throw unavailable("Gitea 返回了无效的重定向地址。");
            }
            uri = next;
        }
        throw unavailable("Gitea 重定向次数过多，请核对 API 地址。");
    }

    private static boolean redirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    private static boolean httpUrl(URI uri) {
        return ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                && uri.getHost() != null && uri.getUserInfo() == null && uri.getRawFragment() == null;
    }

    private static boolean sameOrigin(URI first, URI second) {
        return first.getScheme().equalsIgnoreCase(second.getScheme()) && first.getHost().equalsIgnoreCase(second.getHost())
                && port(first) == port(second);
    }

    private static int port(URI uri) {
        return uri.getPort() >= 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80);
    }

    private static GitRepository.GitRepositoryException invalidRepository() {
        return new GitRepository.GitRepositoryException("INVALID_REPOSITORY", "请向用户确认该 Gitea 实例上的 owner/repo、HTTP(S) 或 SSH 仓库地址。");
    }

    private static GitRepository.GitRepositoryException unavailable(String message) {
        return new GitRepository.GitRepositoryException("REPOSITORY_UNAVAILABLE", message);
    }

    private static GitRepository.GitRepositoryException tooLarge() {
        return new GitRepository.GitRepositoryException("RESPONSE_TOO_LARGE", "Gitea 响应超过单次读取上限。");
    }

    /** 同时限制分块传输的响应，超限立即取消订阅。 */
    private static final class SizeLimitedBodySubscriber<T> implements HttpResponse.BodySubscriber<T> {
        private final HttpResponse.BodySubscriber<T> delegate;
        private long remainingBytes;
        private Flow.Subscription subscription;

        SizeLimitedBodySubscriber(HttpResponse.BodySubscriber<T> delegate, int maxResponseBytes) {
            this.delegate = delegate;
            this.remainingBytes = maxResponseBytes;
        }

        @Override public CompletionStage<T> getBody() { return delegate.getBody(); }
        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            delegate.onSubscribe(subscription);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            if (remainingBytes < 0) return;
            for (ByteBuffer buffer : buffers) remainingBytes -= buffer.remaining();
            if (remainingBytes < 0) {
                subscription.cancel();
                delegate.onError(tooLarge());
            } else {
                delegate.onNext(buffers);
            }
        }
        @Override public void onError(Throwable failure) { if (remainingBytes >= 0) delegate.onError(failure); }
        @Override public void onComplete() { if (remainingBytes >= 0) delegate.onComplete(); }
    }
}
