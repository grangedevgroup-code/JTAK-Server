package org.jtak;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.jtak.util.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.jtak.LiveServer.ADMIN;
import static org.jtak.LiveServer.BLUE;
import static org.jtak.LiveServer.json;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Missions and checklists in the dashboard. */
class DashboardMissionsTest extends BrowserTest {
    private static final int WAIT_MILLIS = 10_000;

    @TempDir
    Path dir;

    @Test
    void aMissionIsMadeAndDeleted() throws Exception {
        signIn(ADMIN);
        open("missions");
        browser.fill("", "Name", "Night Watch");
        browser.fill("", "Description", "Two at the gate");
        browser.fill("", "Groups", List.of("Blue"));
        browser.fill("", "Default role", "MISSION_READONLY_SUBSCRIBER");
        browser.fill("", "Invite only", true);
        browser.fill("", "Password", "gate-pass-1");
        browser.click("Create mission");
        shows("Two at the gate");
        shows("Password protected, Invite only");
        browser.untilTrue("test.row('Default role').innerText.includes('Read only') && test.row('Your role').innerText.includes('Owner')");
        browser.saysYes = false;
        browser.click("Delete mission");
        Browser.until(() -> !browser.questions.isEmpty(), "nothing was asked");
        assertNotNull(live.server.missions.get("Night Watch"));
        browser.saysYes = true;
        browser.click("Delete mission");
        browser.untilTrue("location.hash === '#/missions' && document.querySelector('#main').innerText.includes('Create a mission')");
        assertNull(live.server.missions.get("Night Watch"));
    }

    @Test
    void whatAMissionHoldsIsChanged() throws Exception {
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/Patrol?groups=Blue&creatorUid=PATROL-1", null);
        String hash = live.server.files.put("route".getBytes(StandardCharsets.UTF_8)).hash();
        live.server.files.record(Json.map("uid", "route", "hash", hash, "name", "route.txt", "groups", List.of("Blue")));
        try (ServerTest.TakClient device = live.device(BLUE, "PATROL-1", "Wren")) {
            live.expect(201, BLUE, "PUT", "/Marti/api/missions/Patrol/subscription?uid=PATROL-1", null);
            device.send(LiveServer.event("POINT-1", "a-h-G", 47, -122));
            live.expect(200, BLUE, "PUT", "/Marti/api/missions/Patrol/contents?creatorUid=PATROL-1", json("uids", List.of("POINT-1")));
            signIn(BLUE);
            open("missions/Patrol");
            shows("1 map item(s)");
            browser.clickInRow("POINT-1-call", "Remove");
            shows("0 map item(s)");
            browser.type("#main form.inline select", hash);
            browser.click("Add file");
            shows("File added.");
            shows("1 file(s)");
            browser.clickInRow("route.txt", "Remove");
            shows("0 file(s)");
            browser.type("#main textarea", "  Gate closed  ");
            browser.click("Add entry");
            shows("1 log entry");
            browser.clickInRow("Gate closed", "Delete");
            shows("0 log entries");
            browser.click("Send invitation");
            shows("Choose a device first.");
            browser.type("#main [aria-label=Device]", "PATROL-1");
            browser.click("Send invitation");
            shows("Invitation sent.");
            assertNotNull(device.next("t-x-m-i", WAIT_MILLIS), "the invitation did not arrive");
            browser.click("Send as data package");
            shows("Patrol was sent as a data package.");
            assertNotNull(device.next("b-f-t-r", WAIT_MILLIS), "the package did not arrive");
        }
    }

    @Test
    void theRoleOfASubscriberIsChanged() throws Exception {
        live.expect(201, BLUE, "PUT", "/Marti/api/missions/Roles?groups=Blue&creatorUid=ROLE-1", null);
        try (ServerTest.TakClient device = live.device(BLUE, "ROLE-1", "Finch")) {
            assertNotNull(device);
            live.expect(201, BLUE, "PUT", "/Marti/api/missions/Roles/subscription?uid=ROLE-1", null);
            signIn(ADMIN);
            open("missions/Roles");
            browser.type("[aria-label='Role for ROLE-1']", "MISSION_READONLY_SUBSCRIBER");
            shows("Role changed.");
            live.get(ADMIN, "/Marti/api/missions/Roles/subscriptions/roles", "MISSION_READONLY_SUBSCRIBER");
        }
    }

    @Test
    void aChecklistRunsFromItsTemplate() throws Exception {
        Path csv = Files.writeString(dir.resolve("patrol.csv"), "Number,Task,Status\nnumber,text,checkbox\n1,Lock the gate,\n2,Call in,\n");
        signIn(ADMIN);
        open("checklists");
        browser.fill("", "Name", "Closing up");
        browser.choose("#main input[type=file]", csv);
        browser.click("Upload template");
        shows("Template saved.");
        shows("1 template(s)");
        String page = live.get(ADMIN, "/Marti/api/missions/exchecktemplates", "Closing up");
        String uid = ServerTest.between(page.substring(page.indexOf("\"contents\"")), "\"uid\":\"", "\"");
        live.expect(200, ADMIN, "POST", "/Marti/api/excheck/" + uid + "/start?clientUid=CHECK-1&callsign=Rook&name=Tonight&description=first&startTime=2026-12-25T20:00:00.000Z", null);
        browser.reload();
        shows("1 running checklist(s)");
        shows("Tonight");
        browser.saysYes = false;
        browser.click("Stop");
        Browser.until(() -> !browser.questions.isEmpty(), "nothing was asked");
        browser.saysYes = true;
        browser.click("Stop");
        shows("Checklist stopped.");
        shows("0 running checklist(s)");
        browser.clickInPanel("1 template(s)", "Delete");
        shows("Template deleted.");
        shows("0 template(s)");
    }
}
