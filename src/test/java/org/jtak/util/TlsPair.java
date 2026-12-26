package org.jtak.util;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.SocketException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

import org.jtak.net.Tls;
import org.jtak.pki.CertAuthority;

/** Both ends of a TLS connection, where the far end reads only when a test asks it to. */
public final class TlsPair implements AutoCloseable {
    private static final int WAIT_SECONDS = 10;
    private static final int STUCK_AFTER_MS = 300;
    private static final int CLOSING_STEP_MS = 10;
    private static final int CHUNK_BYTES = 16 * 1024;
    private static final int KEY_BITS = 2048;
    public static final SSLContext CONTEXT = context();

    public final SSLSocket near;
    public final SSLSocket far;

    public TlsPair() throws Exception {
        try (SSLServerSocket listener = (SSLServerSocket) CONTEXT.getServerSocketFactory().createServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            far = (SSLSocket) CONTEXT.getSocketFactory().createSocket(listener.getInetAddress(), listener.getLocalPort());
            near = (SSLSocket) listener.accept();
        }
        CompletableFuture<Void> other = CompletableFuture.runAsync(() -> handshake(far));
        handshake(near);
        other.get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    private static SSLContext context() {
        try {
            Path dir = Files.createTempDirectory("jtak-pair");
            CertAuthority ca = CertAuthority.loadOrCreate(dir, "Test", "Pair", KEY_BITS);
            CertAuthority.Issued both = ca.issueServer("pair", List.of("127.0.0.1"), Duration.ofDays(1));
            return Tls.context(both.key(), new X509Certificate[] {both.cert()}, List.of(ca.cert()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void handshake(SSLSocket s) {
        try {
            s.startHandshake();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Writes to this output until the other side's buffers are full, and returns the thread that is then stuck in a write. */
    public static Thread fill(OutputStream out) throws InterruptedException {
        AtomicLong written = new AtomicLong();
        Thread writer = Thread.ofVirtual().start(() -> {
            try {
                while (true) {
                    out.write(new byte[CHUNK_BYTES]);
                    written.addAndGet(CHUNK_BYTES);
                }
            } catch (SocketException e) {
                written.set(-1);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        for (long before = -1; before != written.get() || before == 0; ) {
            before = written.get();
            writer.join(STUCK_AFTER_MS);
        }
        return writer;
    }

    /** Whether the near end is closed, waiting for another thread that may still be closing it. */
    public boolean isNearEnded() throws InterruptedException {
        for (long waited = 0; !near.isClosed() && waited < TimeUnit.SECONDS.toMillis(WAIT_SECONDS); waited += CLOSING_STEP_MS) {
            TimeUnit.MILLISECONDS.sleep(CLOSING_STEP_MS);
        }
        return near.isClosed();
    }

    /** Reads what is left and says whether the other side ended the connection in order. */
    public boolean endsInOrder() throws IOException {
        far.setSoTimeout((int) TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        try (InputStream in = far.getInputStream()) {
            in.transferTo(OutputStream.nullOutputStream());
            return true;
        } catch (SocketException e) {
            return false;
        }
    }

    @Override
    public void close() throws IOException {
        Closing.quietly(far);
        Closing.quietly(near);
    }
}
