package com.dataagent.tool.git.helpers;

import static com.dataagent.tool.git.helpers.GiteaClient.tooLarge;

import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/** 同时限制分块传输的响应，超限立即取消订阅。 */
final class GiteaSizeLimitedBodySubscriber<T> implements HttpResponse.BodySubscriber<T> {
    private final HttpResponse.BodySubscriber<T> delegate;
    private long remainingBytes;
    private Flow.Subscription subscription;

    GiteaSizeLimitedBodySubscriber(HttpResponse.BodySubscriber<T> delegate, int maxResponseBytes) {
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
