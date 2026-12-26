package org.jtak.util;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.HttpResponse.BodySubscriber;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Web requests to other servers that always end, because the time limit of a request alone only covers the start of its answer. */
public final class WebCalls {
    private static final long MAX_TEXT_BYTES = 16L << 20;

    private WebCalls() {
    }

    /** Reads the whole answer as text within the time limit of the request. */
    public static HttpResponse<String> text(HttpClient http, HttpRequest request) throws IOException {
        return whole(http, request, answer -> new LimitedBody<>(BodyHandlers.ofString().apply(answer)));
    }

    /** Saves the whole answer to a file within the time limit of the request. */
    public static HttpResponse<Path> file(HttpClient http, HttpRequest request, Path file) throws IOException {
        return whole(http, request, BodyHandlers.ofFile(file));
    }

    /** An answer that is read while it arrives. */
    public record Download(int statusCode, InputStream body) implements Closeable {
        @Override
        public void close() throws IOException {
            body.close();
        }
    }

    /** Opens the answer as a stream, which fails when no more data comes for this long. */
    public static Download open(HttpClient http, HttpRequest request, Duration quiet) throws IOException {
        HttpResponse<InputStream> answer = whole(http, request, BodyHandlers.ofInputStream());
        return new Download(answer.statusCode(), new WatchedStream(answer.body(), quiet));
    }

    private static <T> HttpResponse<T> whole(HttpClient http, HttpRequest request, HttpResponse.BodyHandler<T> body) throws IOException {
        Duration limit = request.timeout().orElseThrow(() -> new IllegalArgumentException("a web request needs a time limit"));
        CompletableFuture<HttpResponse<T>> answer = http.sendAsync(request, body);
        try {
            return Interruptible.answer(answer, limit.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new HttpTimeoutException(request.uri().getHost() + " did not finish its answer in time");
        } catch (IOException e) {
            if (e.getMessage() != null) {
                throw e;
            }
            // Java gives no reason when a name is unknown or nothing listens at the address.
            throw new IOException("could not connect to " + request.uri().getHost() + "; check the name, and that the service there is running", e);
        } finally {
            answer.cancel(true);
        }
    }

    /** Ends an answer that is larger than a text may be. */
    private static final class LimitedBody<T> implements BodySubscriber<T> {
        private final BodySubscriber<T> body;
        private Flow.Subscription source;
        private long left = MAX_TEXT_BYTES;

        LimitedBody(BodySubscriber<T> body) {
            this.body = body;
        }

        @Override
        public CompletionStage<T> getBody() {
            return body.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            source = subscription;
            body.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> part) {
            left -= part.stream().mapToLong(ByteBuffer::remaining).sum();
            if (left < 0) {
                source.cancel();
                body.onError(new IOException("the answer is larger than " + MAX_TEXT_BYTES + " bytes"));
            } else {
                body.onNext(part);
            }
        }

        @Override
        public void onError(Throwable failure) {
            body.onError(failure);
        }

        @Override
        public void onComplete() {
            body.onComplete();
        }
    }

    /** A stream that gives up on a source that stays quiet too long. */
    static final class WatchedStream extends InputStream {
        private final InputStream source;
        private final Duration quiet;

        WatchedStream(InputStream source, Duration quiet) {
            this.source = source;
            this.quiet = quiet;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
        }

        @Override
        public int read(byte[] to, int offset, int length) throws IOException {
            FutureTask<Integer> part = new FutureTask<>(() -> source.read(to, offset, length));
            if (!Interruptible.inTime(quiet, part)) {
                source.close();
                throw new HttpTimeoutException("the other server stopped in the middle of its answer");
            }
            return Interruptible.answer(part);
        }

        @Override
        public void close() throws IOException {
            source.close();
        }
    }
}
