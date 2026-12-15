package redxax.oxy.remotely.servercontroller;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class LinkDownloads implements AutoCloseable {
    private static final Duration CHECK_TIMEOUT = Duration.ofSeconds(6);
    private static final Duration TOTAL_TIMEOUT = Duration.ofSeconds(32);
    private static final long ERROR_BODY_LIMIT = 16384;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(3500)).build();
    private final long deadline = System.nanoTime() + TOTAL_TIMEOUT.toNanos();
    private final LinkReleases.Source source;

    LinkDownloads(LinkReleases.Source source) {
        this.source = source;
    }

    byte[] read(String route, long limit) throws IOException {
        return request(source.origin().resolve(route), limit, CHECK_TIMEOUT, HttpResponse.BodySubscribers.ofByteArray());
    }

    void file(URI url, Path output, long limit, Duration timeout) throws IOException {
        request(url, limit, timeout, HttpResponse.BodySubscribers.ofFile(output, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS));
    }

    private <T> T request(URI url, long limit, Duration timeout, HttpResponse.BodySubscriber<T> body) throws IOException {
        long requestDeadline = Math.min(deadline, System.nanoTime() + timeout.toNanos());
        URI target = url;
        for (int redirect = 0; redirect <= 1; redirect++) {
            if (!source.trusted(target)) throw new IOException("RemotelyLink Release Download Destination Is Untrusted");
            HttpRequest request = HttpRequest.newBuilder(target).header("Accept-Encoding", "identity").GET().build();
            HttpResponse<T> response = receive(request, info -> {
                if (info.statusCode() != 200) return new BoundedBody<>(HttpResponse.BodySubscribers.replacing(null), ERROR_BODY_LIMIT);
                if (info.headers().allValues("Content-Encoding").stream().anyMatch(encoding -> !encoding.equalsIgnoreCase("identity"))
                        || info.headers().firstValueAsLong("Content-Length").orElse(0) > limit) {
                    throw new IllegalArgumentException("Invalid Release Download Headers");
                }
                return new BoundedBody<>(body, limit);
            }, requestDeadline);
            int status = response.statusCode();
            if (status == 200) return response.body();
            if (redirect == 0 && (status == 301 || status == 302 || status == 303 || status == 307 || status == 308)) {
                String location = response.headers().firstValue("Location").orElseThrow(() -> new IOException("RemotelyLink Release Download Redirect Is Missing"));
                try {
                    target = target.resolve(location);
                } catch (IllegalArgumentException invalid) {
                    throw new IOException("RemotelyLink Release Download Redirect Is Invalid", invalid);
                }
                continue;
            }
            throw new IOException("RemotelyLink Release Download Returned HTTP " + status);
        }
        throw new IOException("RemotelyLink Release Download Redirect Limit Reached");
    }

    private <T> HttpResponse<T> receive(HttpRequest request, HttpResponse.BodyHandler<T> body, long until) throws IOException {
        requireRunning();
        long remaining = until - System.nanoTime();
        if (remaining <= 0) throw new IOException("RemotelyLink Release Download Timed Out");
        var response = client.sendAsync(request, body);
        try {
            return response.get(remaining, TimeUnit.NANOSECONDS);
        } catch (InterruptedException stopped) {
            response.cancel(true);
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("RemotelyLink Release Download Was Interrupted");
        } catch (TimeoutException expired) {
            response.cancel(true);
            throw new IOException("RemotelyLink Release Download Timed Out", expired);
        } catch (ExecutionException failed) {
            throw new IOException("RemotelyLink Release Download Failed", failed.getCause());
        }
    }

    static void requireRunning() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("RemotelyLink Startup Was Interrupted");
    }

    @Override public void close() {
        client.shutdownNow();
    }

    private static final class BoundedBody<T> implements HttpResponse.BodySubscriber<T> {
        private final HttpResponse.BodySubscriber<T> body;
        private long remaining;
        private Flow.Subscription subscription;
        private boolean failed;

        BoundedBody(HttpResponse.BodySubscriber<T> body, long remaining) {
            this.body = body;
            this.remaining = remaining;
        }

        @Override public CompletionStage<T> getBody() {
            return body.getBody();
        }

        @Override public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            body.onSubscribe(subscription);
        }

        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                remaining -= buffer.remaining();
                if (remaining < 0) {
                    failed = true;
                    subscription.cancel();
                    body.onError(new IOException("RemotelyLink Release Download Exceeded Its Size Limit"));
                    return;
                }
            }
            body.onNext(buffers);
        }

        @Override public void onError(Throwable error) {
            if (!failed) body.onError(error);
        }

        @Override public void onComplete() {
            if (!failed) body.onComplete();
        }
    }
}
