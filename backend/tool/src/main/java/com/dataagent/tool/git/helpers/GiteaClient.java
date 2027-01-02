package com.dataagent.tool.git.helpers;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.git.GitCreateBranchRequest;
import com.dataagent.model.git.GitBranchesData;
import com.dataagent.model.git.GitBranchesResponse;
import com.dataagent.model.git.GitCommitResult;
import com.dataagent.model.git.GitRepositoryBranch;
import com.dataagent.model.git.GitRepositoryException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitFileChange;

/** 通过 Gitea REST 读取分支、目录树和文件对象，响应仅在内存中处理。 */
@Component
public final class GiteaClient {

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
    GiteaClient forAccount(AccountToolContext account, String repository) {
        if (account.repositoryName() == null || account.repositoryName().isBlank()) {
            throw new GitRepositoryException("REPOSITORY_NOT_CONFIGURED", "请先在账号设置中配置 Gitea 仓库。");
        }
        if (account.credentialErrorMessage() != null) throw new GitRepositoryException("CREDENTIAL_STORAGE_UNAVAILABLE", account.credentialErrorMessage());
        if (account.giteaToken() != null && !GiteaClient.validToken(account.giteaToken())) {
            throw new GitRepositoryException("INVALID_TOKEN", "Gitea token 格式无效，请在账号设置中重新配置。");
        }
        if (!account.repositoryName().equals(repositoryName(repository))) {
            throw new GitRepositoryException("REPOSITORY_MISMATCH", "仓库与当前账号绑定的仓库不一致，请核对账号设置。");
        }
        return new GiteaClient(api.toString(), account.giteaToken() == null ? "" : account.giteaToken());
    }

    public GitBranchesResponse branches(AccountToolContext account, int page) {
        return forAccount(account, account.repositoryName()).branches(account.repositoryName(), page);
    }

    public GitRepositoryBranch createBranch(AccountToolContext account, GitCreateBranchRequest request) {
        return forAccount(account, request.repositoryName()).createBranch(account.repositoryName(), request.baseBranch(), request.branchName());
    }

    /** Token 必须能安全作为认证头传输，错误信息不包含凭据原文。 */
    public static boolean validToken(String token) {
        return token != null && token.strip().matches("[\\x21-\\x7e]+");
    }

    static long deadline() {
        return System.nanoTime() + TIMEOUT.toNanos();
    }

    String head(GitRepositoryBranch target) {
        String encodedBranchName = URLEncoder.encode(target.branchName(), StandardCharsets.UTF_8).replace("+", "%20");
        JsonNode commit = json(target.repositoryName(), "/branches/" + encodedBranchName, MAX_METADATA_RESPONSE_BYTES, deadline()).path("commit");
        return objectId(commit.path("id"));
    }

    private GitBranchesResponse branches(String repositoryName, int page) {
        if (page < 1) throw new GitRepositoryException("INVALID_ARGUMENT", "page 必须是从 1 开始的页码。");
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
        boolean hasMore = response.headers().allValues("Link").stream().anyMatch(link -> link.contains("rel=\"next\""));
        return new GitBranchesResponse(repositoryName, new GitBranchesData(names, hasMore ? (long) page + 1 : null));
    }

    private GitRepositoryBranch createBranch(String repositoryName, String baseBranch, String branchName) {
        if (token.isEmpty()) throw new GitRepositoryException("BRANCH_FORBIDDEN", "匿名访问只允许读取。创建分支需要配置有写权限的 Gitea 令牌。");
        try {
            HttpResponse<byte[]> response = post(repositoryName, "/branches",
                    Map.of("old_ref_name", baseBranch, "new_branch_name", branchName));
            int status = response.statusCode();
            return switch (status) {
                case 201 -> new GitRepositoryBranch(repositoryName, parseJson(response.body()).path("name").asText());
                case 409 -> throw new GitRepositoryException("BRANCH_EXISTS", "分支已存在，请更换名称或直接选择该分支。");
                case 400, 422 -> throw new GitRepositoryException("INVALID_ARGUMENT", "请检查新分支名称是否符合 Git 命名规则。");
                case 401, 403 -> throw new GitRepositoryException("BRANCH_FORBIDDEN", "请检查 Gitea 令牌及仓库创建分支的权限。");
                case 404 -> throw new GitRepositoryException("BRANCH_NOT_FOUND", "找不到仓库或基准分支，请重新选择。");
                default -> throw unavailable("Gitea 返回 HTTP " + status + "，请重新查看分支列表确认创建结果。");
            };
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw unavailable("创建分支请求已中断，请重新查看分支列表确认结果。");
        } catch (IOException failure) {
            throw unavailable("无法确认创建结果，请重新查看分支列表。");
        }
    }

    List<GitTreeEntry> children(String repositoryName, GitTreeEntry directory, long deadlineNanos) {
        List<GitTreeEntry> entries = new ArrayList<>();
        String prefix = directory.path().isEmpty() ? "" : directory.path() + "/";
        for (int page = 1; ; page++) {
            JsonNode result = json(repositoryName, "/git/trees/" + directory.objectSha() + "?page=" + page, MAX_TREE_RESPONSE_BYTES, deadlineNanos);
            JsonNode tree = result.path("tree");
            // Gitea 将没有文件的提交返回为 tree: null、total_count: 0。
            if (page == 1 && tree.isNull() && result.path("total_count").asInt(-1) == 0
                    && !result.path("truncated").asBoolean()) return List.of();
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
            if (name.contains("/") || !GitTreeEntry.validPath(prefix + name) || name.isEmpty()) {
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

    byte[] file(String repositoryName, String commitSha, String path, long deadlineNanos) {
        String encodedPath = URLEncoder.encode(path, StandardCharsets.UTF_8).replace("+", "%20").replace("%2F", "/");
        return request(repositoryName, "/raw/" + encodedPath + "?ref=" + commitSha,
                "application/octet-stream", MAX_BLOB_RESPONSE_BYTES, deadlineNanos).body();
    }

    private HttpResponse<byte[]> post(String repositoryName, String path, Map<String, Object> payload)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(api + "/repos/" + repositoryName + path))
                .timeout(TIMEOUT).header("Accept", JSON_MEDIA_TYPE).header("Content-Type", JSON_MEDIA_TYPE)
                .POST(HttpRequest.BodyPublishers.ofByteArray(jsonMapper.writeValueAsBytes(payload)));
        request.header("Authorization", "token " + token);
        return HTTP_CLIENT.send(request.build(), info ->
                new GiteaSizeLimitedBodySubscriber<>(HttpResponse.BodySubscribers.ofByteArray(), MAX_TREE_RESPONSE_BYTES));
    }

    /** 单次请求提交所有文件；发生通信异常时不重试写入。 */
    GitCommitResult commit(GitChangeSet changeSet) {
        if (token.isEmpty()) throw new GitRepositoryException("COMMIT_REJECTED", "匿名访问只允许读取。草稿已保留，提交需要配置有写权限的 Gitea 令牌。");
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
            HttpResponse<byte[]> response = post(changeSet.getRepositoryName(), "/contents",
                    Map.of("branch", changeSet.getBranchName(), "message", changeSet.getCommitMessage(), "files", files));
            int status = response.statusCode();
            if (status == 401 || status == 403) {
                throw new GitRepositoryException("COMMIT_REJECTED", status == 401
                        ? "Gitea 认证失败（HTTP 401），草稿已保留。请在账号设置中更新 Gitea token。"
                        : "Gitea 拒绝写入（HTTP 403），草稿已保留。请检查 token 的 write:repository 权限及账号的仓库写权限。");
            }
            if (status == 400 || status == 401 || status == 403 || status == 404 || status == 409 || status == 422 || status == 423) {
                throw new GitRepositoryException("COMMIT_REJECTED", "Gitea 拒绝提交（HTTP " + status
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
        } catch (GitRepositoryException failure) {
            if ("COMMIT_REJECTED".equals(failure.code())) throw failure;
            throw unknownCommit();
        }
    }

    /** 核对提交标记、父版本文件 SHA 和提交后的内容；查不到时保持 SUBMITTING。 */
    GitCommitResult findCommit(GitChangeSet changeSet) {
        String headCommitSha = head(new GitRepositoryBranch(changeSet.getRepositoryName(), changeSet.getBranchName()));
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
                GitRepositoryBranch target = new GitRepositoryBranch(changeSet.getRepositoryName(), changeSet.getBranchName());
                GitRepositorySnapshot parentSnapshot = new GitRepositorySnapshot(this, target, parentCommitSha);
                GitRepositorySnapshot commitSnapshot = new GitRepositorySnapshot(this, target, commitSha);
                boolean matches = true;
                for (Map.Entry<String, GitFileChange> entry : changeSet.getFileChangesByPath().entrySet()) {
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

    private static GitRepositoryException unknownCommit() {
        return new GitRepositoryException("COMMIT_UNKNOWN", "提交结果待确认，草稿保持 SUBMITTING；再次调用 git_commit 只查询结果，不会重复提交。");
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
        if (repositoryName == null || repositoryName.isBlank()) throw new GitRepositoryException(List.of("repository"));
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
                if (redirect(status)) return new GiteaSizeLimitedBodySubscriber<>(HttpResponse.BodySubscribers.<byte[]>replacing(null), MAX_METADATA_RESPONSE_BYTES);
                if (status == 401) throw unavailable("Gitea 认证失败（HTTP 401），请在账号设置中更新 token。");
                if (status == 403) throw unavailable("Gitea 拒绝访问（HTTP 403），请检查当前账号 token 的仓库权限。");
                if (status != 200) throw unavailable("Gitea 返回 HTTP " + status + "，请核对仓库、分支、令牌权限和请求额度。");
                if (info.headers().firstValueAsLong("Content-Length").orElse(0) > maxResponseBytes) throw tooLarge();
                return new GiteaSizeLimitedBodySubscriber<>(HttpResponse.BodySubscribers.ofByteArray(), maxResponseBytes);
            });
            HttpResponse<byte[]> response;
            try {
                response = future.get(remainingNanos, TimeUnit.NANOSECONDS);
            } catch (TimeoutException timeout) {
                throw unavailable("Gitea 请求超时，请重试。");
            } catch (ExecutionException failed) {
                for (Throwable cause = failed.getCause(); cause != null; cause = cause.getCause()) {
                    if (cause instanceof GitRepositoryException known) throw known;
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

    private static GitRepositoryException invalidRepository() {
        return new GitRepositoryException("INVALID_REPOSITORY", "请向用户确认该 Gitea 实例上的 owner/repo、HTTP(S) 或 SSH 仓库地址。");
    }

    private static GitRepositoryException unavailable(String message) {
        return new GitRepositoryException("REPOSITORY_UNAVAILABLE", message);
    }

    static GitRepositoryException tooLarge() {
        return new GitRepositoryException("RESPONSE_TOO_LARGE", "Gitea 响应超过单次读取上限。");
    }

}
