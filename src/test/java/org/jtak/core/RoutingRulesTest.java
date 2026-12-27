package org.jtak.core;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import org.jtak.Config;
import org.jtak.auth.Identity;
import org.jtak.cot.CotEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.jtak.core.DeliveryTest.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Who receives a message, who a name belongs to and who may end an alert. */
class RoutingRulesTest {
    private static final Set<String> BLUE = Set.of("Blue");
    private static final Set<String> RED = Set.of("Red");
    private final Config config = new Config();
    private final Broker broker = new Broker(() -> config);

    /** A connection with the ids it received. */
    private record Device(Client client, DeliveryTest.Received got) {
        void received(CotEvent e) throws Exception {
            await(() -> got.ids.contains(e.uid), client.describe() + " did not receive " + e.uid + " but " + got.ids);
        }
    }

    @AfterEach
    void stop() {
        broker.shutdown();
    }

    private static Client client(String kind, String user, boolean admin, Set<String> groups, DeliveryTest.Received got) {
        return new Client(kind, "test", new Identity(user, admin, groups, groups, "tcp"), got, 1000);
    }

    private Device connected(String kind, String user, Set<String> groups) {
        DeliveryTest.Received got = new DeliveryTest.Received();
        Client c = client(kind, user, false, groups, got);
        assertTrue(broker.register(c));
        return new Device(c, got);
    }

    private Device device(String user, Set<String> groups) {
        return connected("tls", user, groups);
    }

    private static CotEvent position(String uid, String callsign) {
        CotEvent e = CotEvent.create(uid, "a-f-G-U-C", 60);
        e.detail.add("contact").attr("callsign", callsign).attr("endpoint", "*:-1:stcp");
        return e;
    }

    private static CotEvent event(String type, String... to) {
        CotEvent e = CotEvent.create(CotEvent.newUid(), type, 60);
        for (int i = 0; i < to.length; i += 2) {
            e.detail.children.stream().filter(c -> c.name.equals("marti")).findFirst().orElseGet(() -> e.detail.add("marti")).add("dest").attr(to[i], to[i + 1]);
        }
        return e;
    }

    private static CotEvent alert(String uid, String attribute, String value) {
        CotEvent e = CotEvent.create(uid, "b-a-o-tbl", 60);
        e.detail.add("emergency").attr(attribute, value);
        return e;
    }

    // Sends one more message to everyone, so what did not arrive before it was not on its way.
    private void nothingElse(Device... all) throws Exception {
        CotEvent last = event("t-x-d-d");
        broker.broadcast(last);
        for (Device d : all) {
            d.received(last);
        }
    }

    @Test
    void namesThatNobodyHasAreNotFound() {
        assertNull(broker.byUid(null));
        assertNull(broker.byUid("none"));
        assertNull(broker.byCallsign(null));
        assertNull(broker.byCallsign("none"));
    }

    @Test
    void addressedMessagesReachThePeopleTheyName() throws Exception {
        Device ann = device("ann", BLUE);
        Device ben = device("ben", BLUE);
        Device rob = device("rob", RED);
        broker.receive(ann.client, position("U-ANN", "Ann"));
        broker.receive(ben.client, position("U-BEN", "Ben"));
        broker.receive(rob.client, position("U-ROB", "Rob"));
        CotEvent twice = event("b-t-f", "uid", "U-BEN", "callsign", "Ben", "uid", "U-ANN", "uid", "U-ROB");
        broker.receive(ann.client, twice);
        ben.received(twice);
        CotEvent toMission = event("b-m-p-s-m", "mission", "alpha");
        CotEvent toNobody = event("b-m-p-s-m", "other", "x");
        broker.receive(ann.client, toMission);
        broker.receive(ann.client, toNobody);
        ben.received(toNobody);
        nothingElse(ann, ben, rob);
        assertEquals(1, ben.got.ids.stream().filter(twice.uid::equals).count(), "a person named twice got the message twice");
        assertFalse(ann.got.ids.contains(twice.uid), "a sender got its own message back");
        assertFalse(rob.got.ids.contains(twice.uid), "a message reached another group");
        assertFalse(ben.got.ids.contains(toMission.uid), "a mission's message went to everyone");
    }

    @Test
    void aFilterDecidesAboutEveryDelivery() throws Exception {
        Device ann = device("ann", BLUE);
        Device ben = device("ben", BLUE);
        Device cat = device("cat", BLUE);
        broker.receive(ben.client, position("U-BEN", "Ben"));
        broker.receive(cat.client, position("U-CAT", "Cat"));
        broker.setDeliveryFilter((m, to) -> to != cat.client || m.from == null);
        CotEvent direct = event("b-t-f", "uid", "U-BEN", "uid", "U-CAT");
        CotEvent open = event("b-m-p-s-m");
        broker.receive(ann.client, direct);
        broker.receive(ann.client, open);
        ben.received(direct);
        ben.received(open);
        Message kept = new Message(event("b-m-p-s-m"), ann.client, BLUE);
        broker.sendTo(cat.client, kept);
        broker.sendTo(ben.client, kept);
        ben.received(kept.event);
        nothingElse(ben, cat);
        assertFalse(cat.got.ids.contains(direct.uid) || cat.got.ids.contains(open.uid) || cat.got.ids.contains(kept.event.uid), "the filter was not asked");
    }

    @Test
    void aKeptMessageIsSentOnlyToThoseItIsFor() throws Exception {
        Device ann = device("ann", BLUE);
        Device ben = device("ben", BLUE);
        Device rob = device("rob", RED);
        broker.receive(ann.client, position("U-ANN", "Ann"));
        broker.receive(ben.client, position("U-BEN", "Ben"));
        List<Message> kept = new ArrayList<>();
        for (String[] to : new String[][] {{"uid", "U-ANN"}, {"callsign", "Ann"}, {"mission", "alpha"}, {"other", "x"}, {}}) {
            Message m = new Message(event("b-m-p-s-m", to), null, BLUE);
            kept.add(m);
            for (Device d : List.of(ann, ben, rob)) {
                broker.sendTo(d.client, m);
            }
        }
        nothingElse(ann, ben, rob);
        assertEquals(List.of(true, true, false, true, true), kept.stream().map(m -> ann.got.ids.contains(m.event.uid)).toList());
        assertEquals(List.of(false, false, false, true, true), kept.stream().map(m -> ben.got.ids.contains(m.event.uid)).toList());
        assertEquals(List.of(false, false, false, false, false), kept.stream().map(m -> rob.got.ids.contains(m.event.uid)).toList());
    }

    @Test
    void controlMessagesAreAnsweredHereAndNotPassedOn() throws Exception {
        Device ann = device("ann", BLUE);
        Device ben = device("ben", BLUE);
        CotEvent battery = event("t-x-c-m");
        broker.receive(ann.client, battery);
        battery.detail.add("stats");
        broker.receive(ann.client, battery);
        assertEquals("", ann.client.battery);
        battery.detail.child("stats").attr("battery", "71");
        broker.receive(ann.client, battery);
        assertEquals("71", ann.client.battery);
        List<CotEvent> silent = List.of(event("t-b"), event("t-x-takp-q"));
        silent.forEach(e -> broker.receive(ann.client, e));
        for (String type : List.of("t-b", "t-x-c-other", "t-x-takp-q")) {
            broker.receiveFederated(ann.client, event(type), BLUE, 1, List.of(), false);
        }
        nothingElse(ben);
        assertEquals(1, ben.got.ids.size(), "control messages were passed on: " + ben.got.ids);
        assertTrue(Broker.consumed("t-b") && Broker.consumed("t-x-takp-v") && Broker.consumed("t-x-takp-q") && !Broker.consumed("a-f-G"));
    }

    @Test
    void anIncognitoDeviceIsHeardOnlyByThoseItNames() throws Exception {
        Device ann = device("ann", BLUE);
        Device ben = device("ben", BLUE);
        broker.receive(ben.client, position("U-BEN", "Ben"));
        broker.receive(ann.client, event("t-x-c-i-e"));
        broker.receive(ann.client, position("U-ANN", "Ann"));
        CotEvent direct = event("b-t-f", "uid", "U-BEN");
        CotEvent notice = event("t-x-d-d");
        broker.receive(ann.client, direct);
        broker.receive(ann.client, notice);
        ben.received(direct);
        ben.received(notice);
        assertFalse(ben.got.ids.contains("U-ANN"), "an incognito device was shown");
        broker.receive(ann.client, event("t-x-c-i-d"));
        CotEvent shown = position("U-ANN", "Ann");
        broker.receive(ann.client, shown);
        ben.received(shown);
    }

    @Test
    void pluginsSeeEventsButNotControlMessages() throws Exception {
        Device ann = device("ann", BLUE);
        Device ben = device("ben", BLUE);
        broker.setInterceptor((from, e) -> e.type.startsWith("b-m") ? null : e);
        CotEvent stopped = event("b-m-p-s-m");
        CotEvent control = event("t-x-d-d");
        CotEvent chat = event("b-t-f");
        for (CotEvent e : List.of(stopped, control, chat)) {
            broker.receive(ann.client, e);
        }
        ben.received(control);
        ben.received(chat);
        assertFalse(ben.got.ids.contains(stopped.uid));
        assertEquals(1, ann.client.dropped.get());
    }

    @Test
    void aNewDeviceIsShownWhereTheOthersAre() throws Exception {
        Device ann = device("ann", BLUE);
        Device rob = device("rob", RED);
        CotEvent old = position("U-OLD", "Old");
        old.stale = Instant.now().minusSeconds(1);
        broker.receive(ann.client, position("U-ANN", "Ann"));
        broker.publish(new Message(old, null, BLUE));
        broker.receive(rob.client, position("U-ROB", "Rob"));
        Device ben = device("ben", BLUE);
        ben.received(position("U-ANN", "Ann"));
        nothingElse(ben);
        assertFalse(ben.got.ids.contains("U-OLD") || ben.got.ids.contains("U-ROB"), "shown to a new device: " + ben.got.ids);

        DeliveryTest.Received got = new DeliveryTest.Received();
        Client early = client("tls", "early", false, BLUE, got);
        broker.receive(early, position("U-EARLY", "Early"));
        broker.register(early);
        nothingElse(new Device(early, got));
        assertFalse(got.ids.contains("U-EARLY"), "a device was shown its own position");

        config.sendLatestSa = false;
        Device cat = device("cat", BLUE);
        nothingElse(cat);
        assertEquals(1, cat.got.ids.size(), "positions were sent although the server is set not to");
    }

    @Test
    void aNameStaysWithTheConnectionThatHasIt() {
        Device ann = device("ann", BLUE);
        Device thief = device("eve", BLUE);
        Device sameUser = device("ANN", BLUE);
        broker.receive(ann.client, position("U-ANN", "Ann"));
        broker.receive(thief.client, position("U-ANN", "Ann"));
        assertSame(ann.client, broker.byUid("U-ANN"));
        assertSame(ann.client, broker.byCallsign("Ann"));
        thief.client.close();
        assertSame(ann.client, broker.byUid("U-ANN"), "leaving took the name of someone else away");
        broker.receive(sameUser.client, position("U-ANN", "Ann"));
        assertSame(sameUser.client, broker.byUid("U-ANN"), "the same person on a new connection was refused");
        broker.receive(sameUser.client, position("U-ANN", "Anna"));
        assertNull(broker.byCallsign("Ann"));
        assertSame(sameUser.client, broker.byCallsign("Anna"));
        broker.receive(sameUser.client, position("U-ANN", ""));
        assertEquals("Anna", sameUser.client.callsign, "a report without a callsign removed it");

        Device nobody = device("", BLUE);
        broker.receive(nobody.client, position("U-ANY", "Any"));
        Device guest = device("guest", BLUE);
        broker.receive(guest.client, position("U-ANY", "Any"));
        assertSame(nobody.client.identity().anonymous() ? guest.client : nobody.client, broker.byUid("U-ANY"));

        broker.receive(guest.client, position("U-PASSED-ON", "Passed"));
        Device own = device("own", BLUE);
        broker.receive(own.client, position("U-PASSED-ON", "Passed"));
        assertSame(own.client, broker.byUid("U-PASSED-ON"), "a device lost its name to one that only passed it on");
    }

    @Test
    void batteriesAreReadFromPositions() {
        Device ann = device("ann", BLUE);
        CotEvent report = position("U-ANN", "Ann");
        report.detail.add("status");
        broker.receive(ann.client, report);
        assertEquals("", ann.client.battery);
        report.detail.child("status").attr("battery", "55");
        broker.receive(ann.client, report);
        assertEquals("55", ann.client.battery);
    }

    @Test
    void contactsOfAnotherServerComeAndGo() throws Exception {
        Device ann = device("ann", BLUE);
        Device far = connected("federate", "far", BLUE);
        Device farther = connected("federate", "farther", BLUE);
        broker.receive(ann.client, position("U-ANN", "Ann"));
        broker.addRemote(far.client, "U-ANN", "Ann");
        assertSame(ann.client, broker.byUid("U-ANN"));
        broker.addRemote(ann.client, "U-ANN", "Ann");
        broker.addRemote(far.client, "U-FAR", "");
        broker.addRemote(far.client, "U-FAR-2", "Ann");
        assertSame(ann.client, broker.byCallsign("Ann"), "another server took a callsign that is in use here");
        broker.addRemote(far.client, "U-FAR-3", "Far");
        broker.addRemote(far.client, "U-FAR-3", "Far");
        broker.addRemote(farther.client, "U-FAR-4", "Far");
        assertSame(farther.client, broker.byCallsign("Far"));
        far.client.callsign = "Named";
        broker.addRemote(far.client, "U-FAR-5", "Named");
        broker.addRemote(farther.client, "U-FAR-6", "Named");
        assertSame(farther.client, broker.byCallsign("Named"), "a contact of a server that moved to another one was not followed");

        broker.removeRemote(far.client, "U-UNKNOWN", BLUE);
        broker.removeRemote(farther.client, "U-ANN", BLUE);
        assertSame(ann.client, broker.byUid("U-ANN"), "another server removed a device that is connected here");
        broker.removeRemote(far.client, "U-FAR", BLUE);
        assertNull(broker.byUid("U-FAR"));
        broker.receiveFederated(far.client, position("U-SEEN", "Seen"), BLUE, 1, List.of(), false);
        broker.removeRemote(far.client, "U-SEEN", BLUE);
        assertNull(broker.latest("U-SEEN"));
        assertNull(broker.byCallsign("Seen"));
        broker.publish(new Message(position("U-SEEN-2", "Seen 2"), far.client, BLUE));
        broker.removeRemote(far.client, "U-SEEN-2", BLUE);
        assertNull(broker.latest("U-SEEN-2"));
        nothingElse(ann);
        assertEquals(4, ann.got.ids.size() - ann.got.ids.stream().filter(uid -> uid.startsWith("U-")).count(), "three goodbyes and the last message: " + ann.got.ids);
    }

    private boolean ends(Client from, Set<String> groups, boolean everyone, Message raised) {
        broker.publish(raised);
        assertTrue(broker.isActiveAlert(raised.event.uid, Set.of()));
        Message cancel = new Message(alert(raised.event.uid, "cancel", "true"), from, groups);
        cancel.everyone = everyone;
        broker.publish(cancel);
        return !broker.isActiveAlert(raised.event.uid, Set.of());
    }

    @Test
    void anAlertIsEndedByItsSenderItsGroupsOrAnAdministrator() {
        Device ann = device("ann", BLUE);
        Device annAgain = device("ann", RED);
        Device rob = device("rob", RED);
        Client chief = client("tls", "chief", true, RED, new DeliveryTest.Received());
        assertTrue(broker.register(chief));
        assertFalse(ends(rob.client, RED, false, new Message(alert("SOS-1", "type", "911 Alert"), ann.client, BLUE)));
        assertFalse(ends(null, RED, false, new Message(alert("SOS-2", "type", "911 Alert"), ann.client, BLUE)));
        assertFalse(ends(rob.client, RED, false, new Message(alert("SOS-3", "type", "911 Alert"), null, BLUE)));
        assertTrue(ends(annAgain.client, RED, false, new Message(alert("SOS-4", "type", "911 Alert"), ann.client, BLUE)));
        assertTrue(ends(rob.client, BLUE, false, new Message(alert("SOS-5", "type", "911 Alert"), ann.client, BLUE)));
        assertTrue(ends(null, RED, true, new Message(alert("SOS-6", "type", "911 Alert"), ann.client, BLUE)));
        assertTrue(ends(chief, RED, false, new Message(alert("SOS-7", "type", "911 Alert"), ann.client, BLUE)));
        Message forAll = new Message(alert("SOS-8", "type", "911 Alert"), ann.client, BLUE);
        forAll.everyone = true;
        assertTrue(ends(rob.client, RED, false, forAll));
    }

    @Test
    void anAlertIsNotReplacedByAnotherGroup() {
        Device ann = device("ann", BLUE);
        Device rob = device("rob", RED);
        Message first = new Message(alert("SOS", "type", "911 Alert"), ann.client, BLUE);
        broker.publish(first);
        Message ofRed = new Message(alert("SOS", "type", "Ring The Bell"), rob.client, RED);
        broker.publish(ofRed);
        assertEquals(List.of(first, ofRed), List.copyOf(broker.repeating()));
        Message second = new Message(alert("SOS", "type", "In Contact"), ann.client, BLUE);
        broker.publish(second);
        assertEquals(List.of(ofRed, second), List.copyOf(broker.repeating()));

        CotEvent cancel = CotEvent.create("OTHER", "b-a-o-can", 60);
        broker.publish(new Message(cancel, ann.client, BLUE));
        assertTrue(broker.isActiveAlert("SOS", BLUE));
        cancel.detail.add("link").attr("uid", "SOS");
        broker.publish(new Message(cancel, ann.client, BLUE));
        assertFalse(broker.isActiveAlert("SOS", BLUE), "a cancellation that names the alert did not end it");
        assertEquals(List.of(ofRed), List.copyOf(broker.repeating()), "the alert of another group ended too");
        assertTrue(Broker.endsAlert(cancel));
        assertFalse(Broker.endsAlert(event("a-f-G")) || Broker.endsAlert(event("b-a-g")), "an ordinary message ended an alert");
    }

    @Test
    void anAlertGoesOnAfterARestartUnlessItIsOver() {
        broker.resumeAlert(position("U-ANN", "Ann"), BLUE, null);
        broker.resumeAlert(alert("OVER", "cancel", "true"), BLUE, null);
        CotEvent abandoned = alert("LONG-AGO", "type", "911 Alert");
        abandoned.stale = Instant.now().minus(Broker.ALERT_KEPT_AFTER_SENDER_LEFT).minusSeconds(1);
        broker.resumeAlert(abandoned, BLUE, null);
        assertEquals(List.of(), List.copyOf(broker.repeating()));
        broker.resumeAlert(alert("GOES-ON", "type", "911 Alert"), BLUE, null);
        assertTrue(broker.isActiveAlert("GOES-ON", Set.of()));
        Identity rob = new Identity("rob", false, RED, RED, "tcp");
        Identity ann = new Identity("ann", false, BLUE, BLUE, "tcp");
        assertFalse(broker.cancelRepeat("NONE", ann));
        assertFalse(broker.cancelRepeat("GOES-ON", rob));
        assertTrue(broker.cancelRepeat("GOES-ON", ann));
    }

    /** Two people of a linked server come through one connection, whose account is not theirs. */
    @Test
    void groupsBehindALinkHaveTheirOwnAlerts() {
        Client link = client("federate", "partner", false, Set.of("Blue", "Red"), new DeliveryTest.Received());
        Message ofBlue = new Message(alert("SOS", "type", "911 Alert"), link, BLUE);
        Message ofRed = new Message(alert("SOS", "type", "911 Alert"), link, RED);
        broker.publish(ofBlue);
        broker.publish(ofRed);
        assertEquals(List.of(ofBlue, ofRed), List.copyOf(broker.repeating()));
    }

    /** A gateway, or somebody who wants to fill the memory, reports one device after another. */
    @Test
    void devicesBehindAConnectionAreForgottenWithTheirPositions() {
        Broker small = new Broker(() -> config, 100_000);
        Client gateway = new Client("tls", "gateway", Identity.anonymous("Blue"), new DeliveryTest.Received(), 10);
        small.register(gateway);
        small.receive(gateway, position("GATEWAY", "Gateway"));
        IntStream.range(0, 500).forEach(number -> small.receive(gateway, position("U-" + number, "Call " + number)));
        assertTrue(gateway.relayed.size() > 5 && gateway.relayed.size() < 100, gateway.relayed.size() + " devices are remembered");
        assertSame(gateway, small.byUid("U-499"));
        assertSame(gateway, small.byCallsign("Call 499"));
        assertTrue(small.byUid("U-0") == null && small.byCallsign("Call 0") == null);
        assertSame(gateway, small.byUid("GATEWAY"), "the device itself was forgotten");
        small.shutdown();
    }

    @Test
    void aDeviceBehindAConnectionIsOnlyKnownByItsNewCallsign() {
        Device ann = device("ann", BLUE);
        broker.receive(ann.client, position("U-ANN", "Ann"));
        broker.receive(ann.client, position("U-BEHIND", "Old"));
        assertSame(ann.client, broker.byCallsign("Old"));
        broker.receive(ann.client, position("U-BEHIND", "New"));
        assertSame(ann.client, broker.byCallsign("New"));
        assertNull(broker.byCallsign("Old"));
    }

    @Test
    void oldPositionsAreForgottenOnceNobodySendsThem() {
        Device ann = device("ann", BLUE);
        CotEvent stale = position("U-ANN", "Ann");
        stale.stale = Instant.now().minusSeconds(1);
        broker.receive(ann.client, stale);
        CotEvent fromNobody = position("U-SERVER", "Server");
        broker.publish(new Message(fromNobody, null, BLUE));
        broker.sweep();
        assertTrue(broker.latest("U-ANN") != null && broker.latest("U-SERVER") != null, "a position that is still in use was forgotten");
        fromNobody.stale = Instant.now().minusSeconds(1);
        Client gone = client("tls", "gone", false, BLUE, new DeliveryTest.Received());
        gone.close();
        CotEvent left = position("U-GONE", "Gone");
        left.stale = Instant.now().minusSeconds(1);
        broker.publish(new Message(left, gone, BLUE));
        CotEvent sos = alert("SOS", "type", "911 Alert");
        sos.stale = Instant.now().minus(Broker.ALERT_KEPT_AFTER_SENDER_LEFT).minusSeconds(1);
        broker.publish(new Message(sos, ann.client, BLUE));
        broker.sweep();
        assertNull(broker.latest("U-SERVER"));
        assertNull(broker.latest("U-GONE"));
        assertTrue(broker.isActiveAlert("SOS", Set.of()), "an alert ended while its sender is connected");
        assertFalse(Broker.isSa(event("a-f-G")) || Broker.isSa(event("b-t-f")));
    }
}
