package dev.tool.git;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 通过 GitHub REST 解析分支并按提交下载归档，缓存中仅发布已校验的完整 ZIP。 */
@Component
final class GitHubClient {
    record Archive(String sha, String branch, Path file) { }

    private static final int METADATA_LIMIT = 256 * 1024, ZIP_LIMIT = 64 * 1024 * 1024;
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final ObjectMapper json = new ObjectMapper();
    private final String repository, branch, apiUrl, token;
    private final Path cache;

    GitHubClient(@Value("${chat.git.repository}") String repository, @Value("${chat.git.branch}") String branch,
                 @Value("${chat.git.cache}") Path cache, @Value("${chat.github.api-url:https://api.github.com}") String apiUrl,
                 @Value("${chat.github.token:}") String token) {
        this.repository = repository.strip();
        this.branch = branch;
        this.cache = cache;
        this.apiUrl = apiUrl.strip().replaceFirst("/+$", "");
        this.token = token.strip();
    }

    synchronized Archive fetch() {
        if (repository.isEmpty() || branch.isBlank()) {
            throw unavailable("请配置 CHAT_GIT_REPOSITORY 和 CHAT_GIT_BRANCH。");
        }
        try {
            URI api = URI.create(apiUrl);
            if (!httpUrl(api) || api.getRawQuery() != null) throw unavailable("请核对 GitHub API 地址。");
            String base = api + "/repos/" + repositoryName(api);
            long deadline = System.nanoTime() + TIMEOUT.toNanos();
            String encoded = URLEncoder.encode(branch, StandardCharsets.UTF_8).replace("+", "%20");
            byte[] body = get(api, URI.create(base + "/branches/" + encoded), METADATA_LIMIT,
                    HttpResponse.BodyHandlers.ofByteArray(), deadline);
            JsonNode description = json.readTree(body);
            String sha = description == null ? "" : description.at("/commit/sha").asText("");
            if (!sha.matches("(?:[0-9a-f]{40}|[0-9a-f]{64})")) throw unavailable("GitHub 分支响应缺少有效提交号。");
            Path directory = cache.resolve(UUID.nameUUIDFromBytes(base.getBytes(StandardCharsets.UTF_8)).toString());
            Path snapshot = directory.resolve(sha);
            Path file = snapshot.resolve("snapshot.zip");
            if (!Files.isRegularFile(file)) {
                Files.createDirectories(directory);
                Path staging = Files.createTempDirectory(directory, "download-");
                Path partial = staging.resolve(file.getFileName());
                try {
                    get(api, URI.create(base + "/zipball/" + sha), ZIP_LIMIT, HttpResponse.BodyHandlers.ofFile(partial), deadline);
                    GitRepository.inspectArchive(partial);
                    try {
                        // 原子发布非空目录，跨进程并发下载也无法覆盖正在读取的归档。
                        Files.move(staging, snapshot, StandardCopyOption.ATOMIC_MOVE);
                    } catch (IOException publishFailure) {
                        if (!Files.isRegularFile(file)) throw publishFailure;
                    }
                } finally {
                    Files.deleteIfExists(partial);
                    Files.deleteIfExists(staging);
                }
            }
            return new Archive(sha, branch, file);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable("GitHub 请求已中断，请重试。");
        } catch (IOException | IllegalArgumentException failed) {
            throw unavailable("请核对 GitHub 配置、网络及归档缓存目录后重试。");
        }
    }

    private String repositoryName(URI api) {
        String name = repository;
        if (name.startsWith("https://")) {
            URI remote = URI.create(name);
            if (!httpUrl(remote) || remote.getQuery() != null || !("github.com".equalsIgnoreCase(remote.getHost())
                    || api.getHost().equalsIgnoreCase(remote.getHost()))) throw invalidRepository();
            name = remote.getRawPath().replaceFirst("^/", "");
        } else if (name.startsWith("git@github.com:")) {
            name = name.substring("git@github.com:".length());
        }
        name = name.replaceFirst("/$", "").replaceFirst("\\.git$", "");
        if (!name.matches("[A-Za-z0-9-]+/[A-Za-z0-9_.-]+") || name.endsWith("/.") || name.endsWith("/..")) {
            throw invalidRepository();
        }
        return name;
    }

    private <T> T get(URI api, URI uri, int limit, HttpResponse.BodyHandler<T> body, long deadline)
            throws InterruptedException, IOException {
        for (int redirects = 0; redirects <= 5; redirects++) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw unavailable("GitHub 请求超时，请重试。");
            HttpRequest.Builder request = HttpRequest.newBuilder(uri).timeout(Duration.ofNanos(remaining))
                    .header("Accept", "application/vnd.github+json");
            if (!token.isEmpty() && sameOrigin(api, uri)) request.header("Authorization", "Bearer " + token);
            var future = http.sendAsync(request.GET().build(), info -> {
                int status = info.statusCode();
                if (redirect(status)) return new BoundedBody<>(HttpResponse.BodySubscribers.<T>replacing(null), METADATA_LIMIT);
                if (status != 200) throw unavailable("GitHub 返回 HTTP " + status + "，请核对仓库、分支、令牌权限和请求额度。");
                if (info.headers().firstValueAsLong("Content-Length").orElse(0) > limit) throw tooLarge();
                return new BoundedBody<>(body.apply(info), limit);
            });
            HttpResponse<T> response;
            try {
                response = future.get(remaining, TimeUnit.NANOSECONDS);
            } catch (TimeoutException timeout) {
                throw unavailable("GitHub 请求超时，请重试。");
            } catch (ExecutionException failed) {
                for (Throwable cause = failed.getCause(); cause != null; cause = cause.getCause()) {
                    if (cause instanceof GitRepository.Failure known) throw known;
                }
                throw new IOException("GitHub HTTP 请求失败", failed);
            } finally {
                future.cancel(true);
            }
            if (!redirect(response.statusCode())) return response.body();
            URI next = uri.resolve(response.headers().firstValue("Location")
                    .orElseThrow(() -> unavailable("GitHub 重定向缺少下载地址。")));
            if (!httpUrl(next) || ("https".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(next.getScheme()))) {
                throw unavailable("GitHub 返回了无效的重定向地址。");
            }
            uri = next;
        }
        throw unavailable("GitHub 重定向次数过多，请核对 API 地址。");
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

    private static GitRepository.Failure invalidRepository() {
        return unavailable("请将 CHAT_GIT_REPOSITORY 配置为 owner/repo 或 GitHub 仓库地址。");
    }

    private static GitRepository.Failure unavailable(String message) {
        return new GitRepository.Failure("REPOSITORY_UNAVAILABLE", message);
    }

    private static GitRepository.Failure tooLarge() {
        return new GitRepository.Failure("RESPONSE_TOO_LARGE", "GitHub 响应超过读取上限（归档最大 64 MiB）。");
    }

    /** 同时限制分块传输的响应，超限立即取消订阅并关闭下游文件。 */
    private static final class BoundedBody<T> implements HttpResponse.BodySubscriber<T> {
        private final HttpResponse.BodySubscriber<T> delegate;
        private long remaining;
        private Flow.Subscription subscription;

        BoundedBody(HttpResponse.BodySubscriber<T> delegate, int limit) {
            this.delegate = delegate;
            this.remaining = limit;
        }

        @Override public CompletionStage<T> getBody() { return delegate.getBody(); }
        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            delegate.onSubscribe(subscription);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            if (remaining < 0) return;
            for (var buffer : buffers) remaining -= buffer.remaining();
            if (remaining < 0) {
                subscription.cancel();
                delegate.onError(tooLarge());
            } else {
                delegate.onNext(buffers);
            }
        }
        @Override public void onError(Throwable failure) { if (remaining >= 0) delegate.onError(failure); }
        @Override public void onComplete() { if (remaining >= 0) delegate.onComplete(); }
    }
}
