package org.jtak;

import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.FutureTask;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.jtak.LiveServer.json;

/** Invitation links that make accounts. */
class InvitationTest {
    private static final int ROUNDS = 15;
    private static LiveServer live;

    @BeforeAll
    static void start() throws Exception {
        live = new LiveServer(c -> { });
    }

    @AfterAll
    static void stop() {
        live.close();
    }

    private static String invitation(String data) {
        return live.server.accounts.issue("invite", data, Duration.ofDays(1));
    }

    @Test
    void twoInvitationsOpenedAtOnceMakeOneAccount() throws Exception {
        for (int round = 0; round < ROUNDS; round++) {
            String email = "round" + round + "@example.org";
            CyclicBarrier together = new CyclicBarrier(2);
            List<FutureTask<Integer>> opened = new ArrayList<>();
            for (String group : List.of("Blue", "Red")) {
                String page = "/register/token/" + invitation(json("email", email, "groups", List.of(group)));
                FutureTask<Integer> opening = new FutureTask<>(() -> {
                    together.await();
                    return live.send(LiveServer.NOBODY, "GET", page, null).statusCode();
                });
                opened.add(opening);
                Thread.ofVirtual().start(opening);
            }
            assertEquals(List.of(200, 409), List.of(opened.get(0).get(), opened.get(1).get()).stream().sorted().toList(), "round " + round);
            assertEquals(1, live.server.directory.users().stream().filter(u -> u.name().startsWith(email)).count(), "round " + round + " left an extra account");
        }
    }

    @Test
    void anInvitationThatCannotBeReadSaysSo() throws Exception {
        HttpResponse<byte[]> answer = live.send(LiveServer.NOBODY, "GET", "/register/token/" + invitation("not json"), null);
        assertEquals(400, answer.statusCode());
        assertEquals(true, new String(answer.body(), StandardCharsets.UTF_8).contains("This invitation could not be read."));
    }
}
