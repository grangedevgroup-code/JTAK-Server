package org.jtak.api;

import org.jtak.auth.Identity;
import org.jtak.core.Client;
import org.jtak.core.Missions;
import org.jtak.cot.CotEvent;
import org.jtak.http.HttpException;
import org.jtak.http.Request;
import org.jtak.http.Response;
import org.jtak.http.Router;
import org.jtak.store.Files;
import org.jtak.util.Json;
import org.jtak.util.Xml;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Logger;

import static org.jtak.api.Api.USER;

/** ExCheck checklist templates and running checklists, stored as missions whose files are XML. */
final class ExCheckRoutes {
    private static final int MAX_UID_CHARS = 200;
    private static final Logger LOG = Logger.getLogger("jtak.excheck");
    static final String TEMPLATES = "exchecktemplates";
    static final String TOOL = "ExCheck";
    // The record field that names the checklist a file was saved by.
    private static final String MADE_FOR = "checklist";
    private static final String XML_HEAD = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>";
    private static final int MAX_BODY_BYTES = 16 << 20;

    private final Api api;
    private final MissionRoutes missions;

    ExCheckRoutes(Api api, MissionRoutes missions) {
        this.api = api;
        this.missions = missions;
    }

    void register(Router r) {
        String b = "/Marti/api/excheck";
        r.add("POST", b + "/template", USER, this::templatePost);
        r.add("GET", b + "/template/{uid}", USER, this::templateGet);
        r.add("DELETE", b + "/template/{uid}", USER, this::templateDelete);
        for (String m : List.of("GET", "PUT", "POST", "DELETE")) {
            r.add(m, b + "/template/{uid}/task/{task}", USER, this::templateTask);
        }
        r.add("POST", b + "/{uid}/start", USER, this::start);
        r.add("POST", b + "/{uid}/stop", USER, this::stop);
        r.add("POST", b + "/checklist", USER, this::checklistPost);
        r.add("POST", b + "/checklist/", USER, this::checklistPost);
        r.add("GET", b + "/checklist/active", USER, this::active);
        r.add("GET", b + "/checklist/{uid}", USER, this::checklistGet);
        r.add("DELETE", b + "/checklist/{uid}", USER, this::stop);
        r.add("GET", b + "/checklist/{uid}/status", USER, this::status);
        for (String m : List.of("GET", "PUT", "DELETE")) {
            r.add(m, b + "/checklist/{uid}/task/{task}", USER, this::task);
        }
        r.add("PUT", b + "/checklist/{uid}/mission/{mission}", USER, this::missionRef);
        r.add("DELETE", b + "/checklist/{uid}/mission/{mission}", USER, this::missionRef);
    }

    private Missions ms() {
        return api.server.missions;
    }

    private Files files() {
        return api.server.files;
    }

    // XML helpers.

    static String childText(Xml n, String name) {
        Xml c = n == null ? null : n.child(name);
        return c == null ? "" : c.text.strip();
    }

    static void setChildText(Xml n, String name, String v) {
        Xml c = n.child(name);
        if (c == null) {
            c = n.add(name);
        }
        c.children.clear();
        c.text = v == null ? "" : v;
    }

    private static Xml childOrAdd(Xml n, String name) {
        Xml c = n.child(name);
        return c != null ? c : n.add(name);
    }

    private static Xml copy(Xml n) {
        return Xml.parse(n.toString());
    }

    private static String doc(Xml n) {
        return XML_HEAD + n;
    }

    private static Xml parseXml(byte[] data) {
        try {
            return Xml.parse(data);
        } catch (Xml.XmlException e) {
            // Callers treat a document that does not parse as missing.
            return null;
        }
    }

    private static String first(String... vs) {
        for (String v : vs) {
            if (v != null && !v.isEmpty()) {
                return v;
            }
        }
        return "";
    }

    private static Response xml(String body) {
        return Response.xml(body);
    }

    private static byte[] readAll(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) > 0) {
            o.write(buf, 0, n);
            if (o.size() > limit) {
                throw new HttpException(413, "checklist larger than the server limit");
            }
        }
        return o.toByteArray();
    }

    // Storage helpers.

    void ensureTemplates() {
        synchronized (ms()) {
            if (ms().exists(TEMPLATES)) {
                return;
            }
            ms().put(Json.map("name", TEMPLATES, "guid", CotEvent.newUid(), "description", "ExCheck templates",
                    "tool", TOOL, "created", Instant.now().toString(), "defaultRole", Missions.SUBSCRIBER,
                    "expiration", -1L, "keywords", new ArrayList<>(), "groups", new ArrayList<>()));
        }
    }

    /** Saves XML as a file record under a fixed uid and drops the old content when nothing uses it. */
    private Map<String, Object> storeXml(String uid, String xmlDoc, List<String> keywords, String submitter,
            List<String> groups, String checklist) throws IOException {
        Map<String, Object> old = files().get(uid);
        if (old != null && !uid.equals(Json.str(old, "uid", ""))) {
            old = null;
        }
        Files.Stored st = files().put(xmlDoc.getBytes(StandardCharsets.UTF_8));
        List<String> kw = new ArrayList<>();
        for (String k : keywords) {
            if (k != null && !k.isBlank()) {
                kw.add(k);
            }
        }
        Map<String, Object> rec = files().record(Json.map("uid", uid, "hash", st.hash(), "name", uid,
                "mimeType", "application/xml", "size", st.size(), "keywords", kw, "tool", TOOL,
                "submitter", submitter, "groups", groups == null ? new ArrayList<>() : new ArrayList<>(groups),
                "expiration", -1L, MADE_FOR, checklist));
        if (old != null
                && !st.hash().equals(Json.str(old, "hash", ""))
                && !missions.missionUsesHash(Json.str(old, "hash", ""))) {
            files().dropIfUnused(Json.str(old, "hash", ""));
        }
        return rec;
    }

    private Xml loadXml(String uid) throws IOException {
        Map<String, Object> rec = files().get(uid);
        if (rec == null || !uid.equals(Json.str(rec, "uid", ""))) {
            return null;
        }
        String hash = Json.str(rec, "hash", "");
        if (!Files.validHash(hash) || !files().exists(hash)) {
            return null;
        }
        return parseXml(java.nio.file.Files.readAllBytes(files().blob(hash)));
    }

    private static boolean canEdit(Identity id, Map<String, Object> rec) {
        return id != null && Api.mayChangeFile(id, rec);
    }

    private static String submitterName(Identity id) {
        return id == null || id.anonymous() ? "anonymous" : id.name();
    }

    /** True when a checklist may replace or delete the file, which others can only have placed there by reference. */
    private boolean ownedByChecklist(Identity id, Map<String, Object> m, String uid) {
        Map<String, Object> rec = files().get(uid);
        if (rec == null || !uid.equals(Json.str(rec, "uid", "")) || canEdit(id, rec)) {
            return true;
        }
        String madeFor = Json.str(rec, MADE_FOR, "");
        if (!madeFor.isEmpty()) {
            return m != null && madeFor.equals(MissionRoutes.name(m));
        }
        boolean listed = m != null && Missions.find(Missions.list(m, "contents"), "uid", uid) != null;
        Map<String, Object> templates = ms().get(TEMPLATES);
        boolean template = templates != null && Missions.find(Missions.list(templates, "contents"), "uid", uid) != null;
        return listed && !template && TOOL.equals(Json.str(rec, "tool", ""));
    }

    /** Stops a checklist whose uids name files that belong to someone else. */
    private void refuseForeignFiles(Identity id, Map<String, Object> m, String checklist, List<Xml> tasks) {
        boolean foreign = !ownedByChecklist(id, m, checklist)
                || tasks.stream().anyMatch(task -> !ownedByChecklist(id, m, childText(task, "uid")));
        if (foreign) {
            throw new HttpException(409, "a uid in this checklist belongs to another file");
        }
    }

    // Templates.

    private Response templatePost(Request q) throws IOException {
        Identity id = Api.who(q);
        String clientUid = q.query("clientUid", "");
        byte[] body;
        boolean isXml;
        String ct = q.contentType().toLowerCase(Locale.ROOT);
        if (ct.startsWith("multipart/")) {
            SyncRoutes.Upload up = SyncRoutes.openUpload(q);
            body = readAll(up.in(), MAX_BODY_BYTES);
            String s = new String(body, StandardCharsets.UTF_8).strip();
            isXml = s.startsWith("<");
        } else {
            body = q.body(MAX_BODY_BYTES);
            isXml = ct.contains("xml") || new String(body, StandardCharsets.UTF_8).strip().startsWith("<");
        }
        Xml cl;
        try {
            if (isXml) {
                cl = parseXml(body);
                if (cl == null || !cl.name.equals("checklist")) {
                    throw new IllegalArgumentException("root element must be <checklist>");
                }
            } else {
                cl = parseCsvTemplate(new String(body, StandardCharsets.UTF_8));
            }
        } catch (IllegalArgumentException e) {
            return Response.text(400, "invalid checklist template: " + e.getMessage());
        }
        Xml details = childOrAdd(cl, "checklistDetails");
        String uid = childText(details, "uid");
        if (uid.isEmpty() || !safeUid(uid)) {
            uid = CotEvent.newUid();
            setChildText(details, "uid", uid);
        }
        String name = first(q.query("name"), childText(details, "name"), childText(details, "templateName"), "Checklist");
        String desc = first(q.query("description"), childText(details, "description"));
        String callsign = first(q.query("callsign"), childText(details, "creatorCallsign"));
        Map<String, Object> existing = files().get(uid);
        if (existing != null && uid.equals(Json.str(existing, "uid", "")) && !canEdit(id, existing)) {
            return Response.text(403, "only the author or an administrator can replace this template");
        }
        setChildText(details, "name", name);
        setChildText(details, "templateName", name);
        setChildText(details, "description", desc);
        setChildText(details, "creatorUid", clientUid);
        setChildText(details, "creatorCallsign", callsign);
        Xml tasks = cl.child("checklistTasks");
        if (tasks != null) {
            for (Xml t : tasks.all("checklistTask")) {
                if (childText(t, "uid").isEmpty()) {
                    setChildText(t, "uid", CotEvent.newUid());
                }
            }
        }
        ensureTemplates();
        List<String> groups = existing != null && !Json.strings(existing, "groups").isEmpty()
                ? Json.strings(existing, "groups") : missions.identityGroups(id);
        Map<String, Object> res = storeXml(uid, doc(cl), List.of(name, desc, callsign), submitterName(id), groups, "");
        missions.contents.putContent(TEMPLATES, res, clientUid);
        LOG.info("checklist template saved: " + name + " (" + uid + ") by " + submitterName(id));
        return Response.text(200, uid);
    }

    private static boolean safeUid(String uid) {
        return uid.length() <= MAX_UID_CHARS && !uid.contains("/") && !uid.contains("\\") && !uid.contains("\u0000");
    }

    /** Reads the ExCheck CSV layout: a header row, a format row, then one row per task. */
    static Xml parseCsvTemplate(String text) {
        List<List<String>> rows = org.jtak.util.Csv.parse(text.replace("\r", ""));
        if (rows.size() < 3) {
            throw new IllegalArgumentException("a checklist template needs a header row, a format row and at least one task");
        }
        Xml cl = new Xml("checklist");
        Xml details = cl.add("checklistDetails");
        setChildText(details, "uid", CotEvent.newUid());
        Xml cols = cl.add("checklistColumns");
        List<String> header = rows.get(0).subList(Math.min(1, rows.get(0).size()), rows.get(0).size());
        List<String> format = rows.get(1).subList(Math.min(1, rows.get(1).size()), rows.get(1).size());
        int notesIdx = -1;
        for (int i = 0; i < header.size(); i++) {
            String name = header.get(i).strip();
            if (name.equalsIgnoreCase("notes")) {
                notesIdx = i;
                continue;
            }
            Xml col = cols.add("checklistColumn");
            setChildText(col, "columnName", name);
            if (i < format.size()) {
                for (String kv : format.get(i).split("\\|")) {
                    int eq = kv.indexOf('=');
                    if (eq < 0) {
                        continue;
                    }
                    String v = kv.substring(eq + 1);
                    switch (kv.substring(0, eq).strip().toLowerCase(Locale.ROOT)) {
                        case "type" -> setChildText(col, "columnType", v);
                        case "width" -> setChildText(col, "columnWidth", v);
                        case "bgcolor" -> setChildText(col, "columnBgColor", v);
                        case "textcolor" -> setChildText(col, "columnTextColor", v);
                        case "editable" -> setChildText(col, "columnEditable", v);
                        default -> {
                        }
                    }
                }
            }
            if (childText(col, "columnType").isEmpty()) {
                setChildText(col, "columnType", "ShortString");
            }
        }
        Xml tasks = cl.add("checklistTasks");
        for (List<String> row : rows.subList(2, rows.size())) {
            if (row.isEmpty() || row.size() == 1 && row.getFirst().isBlank()) {
                continue;
            }
            Xml task = new Xml("checklistTask");
            setChildText(task, "uid", CotEvent.newUid());
            for (String kv : row.getFirst().split("\\|")) {
                int eq = kv.indexOf('=');
                if (eq < 0) {
                    continue;
                }
                String v = kv.substring(eq + 1);
                switch (kv.substring(0, eq).strip().toLowerCase(Locale.ROOT)) {
                    case "break" -> setChildText(task, "lineBreak", v.strip().toLowerCase(Locale.ROOT));
                    case "bgcolor" -> setChildText(task, "bgColor", v);
                    default -> {
                    }
                }
            }
            for (int i = 0; i < header.size(); i++) {
                String v = i + 1 < row.size() ? row.get(i + 1).strip() : "";
                if (i == notesIdx) {
                    if (!v.isEmpty()) {
                        setChildText(task, "notes", v);
                    }
                    continue;
                }
                task.add("value").text = v.isEmpty() ? " " : v;
            }
            setChildText(task, "status", "Pending");
            tasks.add(task);
        }
        return cl;
    }

    private Response templateGet(Request q) throws IOException {
        Map<String, Object> rec = files().get(q.param("uid"));
        Xml n = loadXml(q.param("uid"));
        if (n == null || !Api.visible(Api.who(q), Json.strings(rec, "groups"), Json.str(rec, "submitter", ""))) {
            return Response.text(404, "template not found");
        }
        return xml(doc(n));
    }

    private Response templateDelete(Request q) throws IOException {
        String uid = q.param("uid");
        Identity id = Api.who(q);
        Map<String, Object> rec = files().get(uid);
        if (rec == null || !uid.equals(Json.str(rec, "uid", ""))
                || !Api.visible(id, Json.strings(rec, "groups"), Json.str(rec, "submitter", ""))) {
            return Response.text(404, "template not found");
        }
        if (!canEdit(id, rec)) {
            return Response.text(403, "only the author or an administrator can delete this template");
        }
        ensureTemplates();
        if (!missions.contents.dropContent(TEMPLATES, uid, q.query("clientUid", ""))) {
            return Response.text(404, "template not found");
        }
        files().delete(uid);
        return Response.empty(200);
    }

    private Response templateTask(Request q) throws IOException {
        String uid = q.param("uid");
        String taskUid = q.param("task");
        Identity id = Api.who(q);
        Map<String, Object> rec = files().get(uid);
        Xml cl = loadXml(uid);
        if (cl == null || !Api.visible(id, Json.strings(rec, "groups"), Json.str(rec, "submitter", ""))) {
            return Response.text(404, "template not found");
        }
        if (!q.method.equals("GET") && !canEdit(id, rec)) {
            return Response.text(403, "only the author or an administrator can change this template");
        }
        Xml tasks = childOrAdd(cl, "checklistTasks");
        Xml found = null;
        for (Xml t : tasks.all("checklistTask")) {
            if (childText(t, "uid").equals(taskUid)) {
                found = t;
            }
        }
        switch (q.method) {
            case "GET" -> {
                return found == null ? Response.text(404, "task not found") : xml(doc(found));
            }
            case "DELETE" -> {
                if (found == null) {
                    return Response.text(404, "task not found");
                }
                tasks.children.remove(found);
            }
            default -> {
                Xml task = parseXml(q.body(1 << 20));
                if (task == null || !task.name.equals("checklistTask") || !childText(task, "uid").equals(taskUid)) {
                    return Response.text(400, "body must be a <checklistTask> with a matching uid");
                }
                if (found != null) {
                    tasks.children.set(tasks.children.indexOf(found), task);
                } else {
                    tasks.add(task);
                }
            }
        }
        Xml d = cl.child("checklistDetails");
        Map<String, Object> res = storeXml(uid, doc(cl), List.of(childText(d, "name"), childText(d, "description")),
                Json.str(rec, "submitter", ""), Json.strings(rec, "groups"), "");
        ensureTemplates();
        missions.contents.putContent(TEMPLATES, res, q.query("clientUid", ""));
        return Response.empty(q.method.equals("PUT") && found == null ? 201 : 200);
    }

    // Running checklists.

    private Map<String, Object> createChecklistMission(Request q, Xml cl, String clientUid, String defaultRole)
            throws IOException {
        Identity id = Api.who(q);
        Xml details = cl.child("checklistDetails");
        String uid = childText(details, "uid");
        Xml tasks = cl.child("checklistTasks");
        List<Xml> taskNodes = tasks == null ? List.of() : tasks.all("checklistTask");
        Xml skeleton = copy(cl);
        Xml st = skeleton.child("checklistTasks");
        if (st != null) {
            st.children.clear();
        }
        List<String> groups = missions.identityGroups(id);
        String role = Missions.normalizeRole(defaultRole);
        if (role.isEmpty()) {
            role = Missions.SUBSCRIBER;
        }
        ensureTemplates();
        refuseForeignFiles(id, null, uid, taskNodes);
        synchronized (ms()) {
            if (!ms().exists(uid)) {
                Map<String, Object> m = Json.map("name", uid, "guid", CotEvent.newUid(),
                        "description", childText(details, "description"), "tool", TOOL,
                        "created", Instant.now().toString(), "creatorUid", clientUid,
                        "creatorUser", id.anonymous() ? "" : id.name(), "groups", new ArrayList<>(groups),
                        "defaultRole", role, "expiration", -1L, "keywords", new ArrayList<>(), "parent", TEMPLATES);
                if (!clientUid.isEmpty()) {
                    Missions.list(m, "subs").add(Json.map("clientUid", clientUid, "username", id.name(),
                            "role", Missions.OWNER, "created", Instant.now().toString()));
                }
                Missions.addChange(m, Missions.change("CREATE_MISSION", clientUid, null));
                ms().put(m);
            }
        }
        String who = submitterName(id);
        missions.contents.putContent(uid, storeXml(uid, doc(skeleton), List.of("Template"), who, groups, uid), clientUid);
        for (int i = 0; i < taskNodes.size(); i++) {
            Xml t = taskNodes.get(i);
            if (childText(t, "uid").isEmpty()) {
                setChildText(t, "uid", CotEvent.newUid());
            }
            if (childText(t, "number").isEmpty()) {
                setChildText(t, "number", Integer.toString(i));
            }
            missions.contents.putContent(uid, storeXml(childText(t, "uid"), doc(t), List.of("Task"), who, groups, uid), clientUid);
        }
        return ms().get(uid);
    }

    /** Rebuilds the checklist XML from the mission's skeleton file and its task files. */
    private Xml assemble(Map<String, Object> m, boolean detailsOnly) throws IOException {
        Xml cl = null;
        List<Xml> tasks = new ArrayList<>();
        for (Map<String, Object> c : Missions.list(m, "contents")) {
            Xml n = loadXml(Json.str(c, "uid", ""));
            if (n == null) {
                continue;
            }
            if (n.name.equals("checklist") && cl == null) {
                cl = n;
            } else if (n.name.equals("checklistTask") && !detailsOnly) {
                tasks.add(n);
            }
        }
        if (cl == null) {
            return null;
        }
        tasks.sort(Comparator.comparingInt(t -> number(childText(t, "number"))));
        Xml ct = childOrAdd(cl, "checklistTasks");
        ct.children.clear();
        ct.children.addAll(tasks);
        if (detailsOnly) {
            Xml cc = cl.child("checklistColumns");
            if (cc != null) {
                cc.children.clear();
            }
        }
        return cl;
    }

    private static int number(String s) {
        try {
            return Integer.parseInt(s.strip());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private Response start(Request q) throws IOException {
        String tplUid = q.param("uid");
        Map<String, Object> rec = files().get(tplUid);
        Xml tpl = loadXml(tplUid);
        if (tpl == null || !Api.visible(Api.who(q), Json.strings(rec, "groups"), Json.str(rec, "submitter", ""))) {
            return Response.text(404, "template not found");
        }
        Xml details = childOrAdd(tpl, "checklistDetails");
        String uid = CotEvent.newUid();
        setChildText(details, "uid", uid);
        setChildText(details, "name", first(q.query("name"), childText(details, "name")));
        setChildText(details, "description", first(q.query("description"), childText(details, "description")));
        setChildText(details, "startTime", first(q.query("startTime"), CotEvent.fmtTime(Instant.now())));
        setChildText(details, "creatorUid", q.query("clientUid", ""));
        setChildText(details, "creatorCallsign", q.query("callsign", ""));
        Xml ts = tpl.child("checklistTasks");
        if (ts != null) {
            List<Xml> all = ts.all("checklistTask");
            for (int i = 0; i < all.size(); i++) {
                setChildText(all.get(i), "uid", CotEvent.newUid());
                setChildText(all.get(i), "number", Integer.toString(i));
            }
        }
        Map<String, Object> m = createChecklistMission(q, tpl, q.query("clientUid", ""), q.query("defaultRole", ""));
        Xml cl = assemble(m, false);
        if (cl == null) {
            return Response.text(500, "checklist content missing");
        }
        LOG.info("checklist started: " + childText(details, "name") + " (" + uid + ")");
        missions.notices.notifyAll(m, "t-x-m-n", "CREATE", q.query("clientUid", ""));
        return xml(doc(cl));
    }

    private Response checklistPost(Request q) throws IOException {
        Xml cl = parseXml(q.body(MAX_BODY_BYTES));
        if (cl == null || !cl.name.equals("checklist")) {
            return Response.text(400, "body must be a <checklist>");
        }
        Xml details = childOrAdd(cl, "checklistDetails");
        String uid = childText(details, "uid");
        if (uid.isEmpty() || !safeUid(uid)) {
            uid = CotEvent.newUid();
            setChildText(details, "uid", uid);
        }
        String clientUid = q.query("clientUid", "");
        Map<String, Object> existing = ms().get(uid);
        if (existing != null) {
            if (!TOOL.equals(Json.str(existing, "tool", "")) || !mayOpen(q, existing)) {
                return Response.text(403, "you may not open this checklist; ask its owner to add one of your groups or to invite you");
            }
            missions.require(q, existing, "MISSION_WRITE");
            String who = submitterName(Api.who(q));
            List<String> groups = Json.strings(existing, "groups");
            Xml ts = cl.child("checklistTasks");
            if (ts != null) {
                refuseForeignFiles(Api.who(q), existing, uid, ts.all("checklistTask"));
                for (Xml t : ts.all("checklistTask")) {
                    if (childText(t, "uid").isEmpty()) {
                        setChildText(t, "uid", CotEvent.newUid());
                    }
                    missions.contents.putContent(uid, storeXml(childText(t, "uid"), doc(t), List.of("Task"), who, groups, uid), clientUid);
                }
            }
            Xml skeleton = copy(cl);
            Xml st = skeleton.child("checklistTasks");
            if (st != null) {
                st.children.clear();
            }
            missions.contents.putContent(uid, storeXml(uid, doc(skeleton), List.of("Template"), who, groups, uid), clientUid);
        } else {
            Map<String, Object> m = createChecklistMission(q, cl, clientUid, q.query("defaultRole", ""));
            missions.notices.notifyAll(m, "t-x-m-n", "CREATE", clientUid);
        }
        return Response.text(200, uid);
    }

    private Response active(Request q) throws IOException {
        StringBuilder b = new StringBuilder(XML_HEAD).append("<checklists>");
        for (Map<String, Object> m : ms().all()) {
            if (!TEMPLATES.equalsIgnoreCase(Json.str(m, "parent", "")) || !mayOpen(q, m)) {
                continue;
            }
            Xml cl = assemble(m, true);
            Xml d = cl == null ? null : cl.child("checklistDetails");
            if (d == null) {
                continue;
            }
            b.append("<checklist>");
            d.write(b);
            b.append("<checklistColumns/><checklistTasks/></checklist>");
        }
        return xml(b.append("</checklists>").toString());
    }

    private boolean mayOpen(Request q, Map<String, Object> m) {
        return MissionRoutes.visible(Api.who(q), m) && missions.mayRead(q, m);
    }

    private Map<String, Object> checklistMission(Request q) {
        Map<String, Object> m = ms().get(q.param("uid"));
        if (m == null || !TOOL.equals(Json.str(m, "tool", "")) || TEMPLATES.equalsIgnoreCase(MissionRoutes.name(m))) {
            throw new HttpException(404, "checklist not found");
        }
        if (!mayOpen(q, m)) {
            throw new HttpException(403, "you may not open this checklist");
        }
        return m;
    }

    private Response checklistGet(Request q) throws IOException {
        Xml cl = assemble(checklistMission(q), false);
        return cl == null ? Response.text(404, "checklist content missing") : xml(doc(cl));
    }

    private Response stop(Request q) throws IOException {
        Map<String, Object> m = checklistMission(q);
        missions.require(q, m, "MISSION_DELETE");
        ms().delete(MissionRoutes.name(m));
        for (Map<String, Object> c : Missions.list(m, "contents")) {
            boolean unused = !missions.missionUsesHash(Json.str(c, "hash", ""));
            if (unused && ownedByChecklist(Api.who(q), m, Json.str(c, "uid", ""))) {
                files().delete(Json.str(c, "uid", ""));
            }
        }
        missions.notices.notifyAll(m, "t-x-m-d", "DELETE", q.query("clientUid", ""));
        return Response.empty(200);
    }

    private Response task(Request q) throws IOException {
        Map<String, Object> m = checklistMission(q);
        String taskUid = q.param("task");
        String clientUid = q.query("clientUid", "");
        if (taskUid.equals(MissionRoutes.name(m))) {
            return Response.text(404, "task not found");
        }
        boolean inMission = Missions.find(Missions.list(m, "contents"), "uid", taskUid) != null;
        if (q.method.equals("GET")) {
            Xml n = inMission ? loadXml(taskUid) : null;
            return n == null ? Response.text(404, "task not found") : xml(doc(n));
        }
        missions.require(q, m, "MISSION_WRITE");
        boolean mayReplace = ownedByChecklist(Api.who(q), m, taskUid);
        if (q.method.equals("DELETE")) {
            if (!missions.contents.dropContent(MissionRoutes.name(m), taskUid, clientUid)) {
                return Response.text(404, "task not found");
            }
            if (mayReplace) {
                files().delete(taskUid);
            }
            return Response.empty(200);
        }
        Xml task = parseXml(q.body(1 << 20));
        if (task == null || !task.name.equals("checklistTask") || !childText(task, "uid").equals(taskUid)) {
            return Response.text(400, "body must be a <checklistTask> with a matching uid");
        }
        Map<String, Object> rec = files().get(taskUid);
        boolean taken = !inMission && rec != null && taskUid.equals(Json.str(rec, "uid", ""));
        if (taken || !mayReplace) {
            return Response.text(409, "that uid belongs to another file");
        }
        Xml previous = inMission ? loadXml(taskUid) : null;
        Map<String, Object> res = storeXml(taskUid, doc(task), List.of("Task"), submitterName(Api.who(q)),
                Json.strings(m, "groups"), MissionRoutes.name(m));
        m = missions.contents.putContent(MissionRoutes.name(m), res, clientUid);
        String op = "added";
        if (previous != null) {
            op = "updated";
            String was = childText(previous, "status");
            String now = childText(task, "status");
            if (was.equalsIgnoreCase("Pending") && (now.equalsIgnoreCase("Complete") || now.equalsIgnoreCase("Late"))) {
                op = "completed";
            }
        }
        notifyReferences(m, task, op, clientUid);
        return Response.empty(inMission ? 200 : 201);
    }

    /** Updates the note on every mission the checklist is linked to and tells their subscribers. */
    private void notifyReferences(Map<String, Object> m, Xml task, String op, String clientUid) throws IOException {
        Xml cl = assemble(m, true);
        Xml d = cl == null ? null : cl.child("checklistDetails");
        Xml refs = d == null ? null : d.child("missions");
        if (refs == null) {
            return;
        }
        String who = clientUid;
        Client c = clientUid.isEmpty() ? null : api.server.broker.byUid(clientUid);
        if (c != null && !c.callsign.isEmpty()) {
            who = c.callsign;
        }
        String notes = who + " " + op + " " + childText(d, "name");
        List<Xml> vals = task.all("value");
        if (!vals.isEmpty()) {
            notes += "; " + vals.getFirst().text.strip();
        }
        String checklist = MissionRoutes.name(m);
        for (Xml mn : refs.all("mission")) {
            String target = mn.text.strip();
            Map<String, Object> linked = ms().get(target);
            if (linked == null || Missions.find(Missions.list(linked, "externalData"), "id", checklist) == null) {
                continue;
            }
            String text = notes;
            Map<String, Object> ref = ms().update(target, x -> {
                for (Map<String, Object> ed : Missions.list(x, "externalData")) {
                    if (checklist.equals(Json.str(ed, "id", ""))) {
                        ed.put("notes", text);
                    }
                }
                Missions.addChange(x, Missions.change("CHANGE", clientUid, null));
            });
            missions.notices.sendToSubscribers(ref, missions.notices.missionEvent(ref, "t-x-m-c-e", "CHANGE", clientUid), "");
        }
    }

    private Response status(Request q) throws IOException {
        Xml cl = assemble(checklistMission(q), false);
        if (cl == null) {
            return Response.text(404, "checklist content missing");
        }
        int total = 0;
        int done = 0;
        for (Xml t : cl.child("checklistTasks").all("checklistTask")) {
            if (childText(t, "lineBreak").equalsIgnoreCase("true")) {
                continue;
            }
            total++;
            String s = childText(t, "status");
            if (s.equalsIgnoreCase("Complete") || s.equalsIgnoreCase("Late")) {
                done++;
            }
        }
        String name = Xml.escape(childText(cl.child("checklistDetails"), "name"));
        return Response.html("<html><body><h2>Checklist : " + name + "</h2><h3>Progress : " + done + "/" + total
                + "</h3><progress value=\"" + done + "\" max=\"" + total + "\"></progress></body></html>");
    }

    private Response missionRef(Request q) throws IOException {
        Map<String, Object> m = checklistMission(q);
        Map<String, Object> target = ms().get(q.param("mission"));
        if (target == null || !MissionRoutes.visible(Api.who(q), target)) {
            return Response.text(404, "mission not found");
        }
        missions.require(q, m, "MISSION_WRITE");
        missions.require(q, target, "MISSION_WRITE");
        boolean delete = q.method.equals("DELETE");
        String clientUid = q.query("clientUid", "");
        Xml cl = assemble(m, false);
        if (cl == null) {
            return Response.text(404, "checklist content missing");
        }
        Xml d = childOrAdd(cl, "checklistDetails");
        Xml refs = childOrAdd(d, "missions");
        String targetName = MissionRoutes.name(target);
        boolean has = false;
        for (Xml x : refs.all("mission")) {
            if (x.text.strip().equalsIgnoreCase(targetName)) {
                has = true;
                if (delete) {
                    refs.children.remove(x);
                }
            }
        }
        if (!delete && !has) {
            refs.add("mission").text = targetName;
        }
        childOrAdd(cl, "checklistTasks").children.clear();
        String checklist = MissionRoutes.name(m);
        missions.contents.putContent(checklist, storeXml(checklist, doc(cl), List.of("Template"), submitterName(Api.who(q)),
                Json.strings(m, "groups"), checklist), clientUid);
        String base = api.baseUrl(q) + "/Marti/api/excheck/checklist/" + checklist;
        String clName = childText(d, "name");
        Map<String, Object> updated = ms().update(targetName, x -> {
            List<Map<String, Object>> ext = Missions.list(x, "externalData");
            ext.removeIf(ed -> checklist.equals(Json.str(ed, "id", "")));
            if (!delete) {
                ext.add(Json.map("id", checklist, "name", clName, "tool", TOOL, "urlData", base,
                        "urlView", base + "/status", "notes", "checklist " + clName));
            }
            Missions.addChange(x, Missions.change("CHANGE", clientUid, null));
        });
        missions.notices.sendToSubscribers(updated, missions.notices.missionEvent(updated, "t-x-m-c-e", "CHANGE", clientUid), "");
        return Response.empty(200);
    }
}
