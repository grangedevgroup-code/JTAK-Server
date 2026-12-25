package org.jtak;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.jtak.LiveServer.PASSWORD;
import static org.jtak.LiveServer.json;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.jtak.util.Json;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Open web connections end when the account behind them changes. */
class UserSocketsTest {
    private static final String CHANGING = "casey";
    private static final String OTHER = "olly";
    private static final List<String> PAGES = List.of("/api/stream", "/api/calls/ws", "/api/logs/stream", "/api/plugins/intercept?types=none");
    private static final int WAIT_SECONDS = 10;
    private static final int STILL_OPEN_MS = 400;
    private LiveServer live;

    @BeforeEach
    void start() throws Exception {
        live = new LiveServer(c -> { });
        live.addUser(CHANGING, true, "Blue");
        live.addUser(OTHER, false, "Blue");
    }

    @AfterEach
    void stop() {
        live.close();
    }

    /** One open connection that notices when the server ends it. */
    private static final class Socket implements WebSocket.Listener {
        private final CountDownLatch ended = new CountDownLatch(1);
        private final String page;

        Socket(LiveServer live, String page, String authorization) throws Exception {
            this.page = page;
            URI address = URI.create("ws://127.0.0.1:" + live.server.config().httpPort + page);
            HttpClient.newHttpClient().newWebSocketBuilder().header("Authorization", authorization).buildAsync(address, this).get(WAIT_SECONDS, TimeUnit.SECONDS);
        }

        @Override
        public CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
            ended.countDown();
            return null;
        }

        @Override
        public void onError(WebSocket socket, Throwable error) {
            ended.countDown();
        }

        void mustEnd() throws InterruptedException {
            assertTrue(ended.await(WAIT_SECONDS, TimeUnit.SECONDS), page + " stayed open");
        }

        void mustStay() throws InterruptedException {
            assertFalse(ended.await(STILL_OPEN_MS, TimeUnit.MILLISECONDS), page + " was ended");
        }
    }

    private List<Socket> openPages() throws Exception {
        List<Socket> open = new ArrayList<>();
        for (String page : PAGES) {
            open.add(new Socket(live, page, ServerTest.basic(CHANGING, PASSWORD)));
        }
        return open;
    }

    private void change(boolean ends, Runnable change) throws Exception {
        List<Socket> open = openPages();
        Socket other = new Socket(live, "/api/stream", ServerTest.basic(OTHER, PASSWORD));
        change.run();
        for (Socket socket : open) {
            if (ends) {
                socket.mustEnd();
            } else {
                socket.mustStay();
            }
        }
        other.mustStay();
    }

    @Test
    void aChangeOfRightsEndsThem() throws Exception {
        change(false, () -> live.server.directory.putUser(CHANGING, "", true, List.of("Blue"), List.of("Blue")));
        change(true, () -> live.server.directory.putUser(CHANGING, "", true, List.of("Red"), List.of("Red")));
        change(true, () -> live.server.directory.putUser(CHANGING, "", false, List.of("Red"), List.of("Red")));
    }

    @Test
    void aNewPasswordEndsThem() throws Exception {
        change(true, () -> live.server.directory.putUser(CHANGING, "Another-pass-2026", true, List.of("Blue"), List.of("Blue")));
    }

    @Test
    void blockingTheAccountEndsThem() throws Exception {
        change(true, () -> live.server.directory.setDisabled(CHANGING, true));
    }

    @Test
    void deletingTheAccountEndsThem() throws Exception {
        change(true, () -> live.server.directory.deleteUser(CHANGING));
    }

    @Test
    void aDeletedTokenEndsItsConnections() throws Exception {
        var made = Json.parseObject(live.expect(200, CHANGING, "POST", "/api/tokens", json("name", "script")));
        Socket withToken = new Socket(live, "/api/stream", "Bearer " + Json.str(made, "token", ""));
        Socket withPassword = new Socket(live, "/api/stream", ServerTest.basic(CHANGING, PASSWORD));
        withToken.mustStay();
        live.expect(204, CHANGING, "DELETE", "/api/tokens/" + Json.str(made, "id", ""), null);
        withToken.mustEnd();
        withPassword.mustStay();
    }
}
