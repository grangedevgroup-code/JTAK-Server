import { btn, flash, h, kv, panel, table } from "../dom.js";
import { fmtPos, fmtSize, fmtTime } from "../format.js";
import { actionRunner } from "../router.js";
import { api } from "../session.js";
import { MISSION_ROLES, missionPath, roleName } from "./missionroles.js";

async function missionSharePanel(base, m, note) {
  const people = ((await api("GET", "/Marti/api/subscriptions/all").catch(() => ({ data: [] }))).data || []).filter(
    (c) => c.clientUid && c.takClient,
  );
  const pick = h(
    "select",
    { "aria-label": "Device" },
    h("option", { value: "" }, "Choose a connected device"),
    people.map((c) =>
      h("option", { value: c.clientUid }, (c.callsign || c.clientUid) + (c.username ? " (" + c.username + ")" : "")),
    ),
  );
  const role = h(
    "select",
    { "aria-label": "Role" },
    [
      ["MISSION_SUBSCRIBER", "Subscriber"],
      ["MISSION_READONLY_SUBSCRIBER", "Read only"],
      ["MISSION_OWNER", "Owner"],
    ].map(([v, t]) => h("option", { value: v }, t)),
  );
  const run = async (fn, ok) => {
    if (!pick.value) {
      flash(note, "error", "Choose a device first.");
      return;
    }
    try {
      await fn(pick.value);
      flash(note, "ok", ok);
    } catch (ex) {
      flash(note, "error", ex.message);
    }
  };
  return panel(
    "Invite and send",
    h(
      "div",
      { class: "body" },
      people.length
        ? h(
            "div",
            { class: "toolbar" },
            pick,
            " ",
            role,
            " ",
            btn("Send invitation", {
              onclick: () =>
                run(
                  (uid) => api("PUT", base + "/invite/clientUid/" + encodeURIComponent(uid) + "?role=" + role.value),
                  "Invitation sent.",
                ),
            }),
            " ",
            btn("Send as data package", {
              onclick: () =>
                run(
                  (uid) => api("POST", base + "/send?contacts=" + encodeURIComponent(uid)),
                  m.name + " was sent as a data package.",
                ),
            }),
          )
        : h("div", { class: "empty" }, "No TAK devices are connected to invite or send to."),
    ),
  );
}

export async function pageMission(name) {
  const base = missionPath(name);
  const mission = (await api("GET", base + "?logs=true")).data[0];
  const roles = (await api("GET", base + "/subscriptions/roles")).data || [];
  const mine = (await api("GET", base + "/role")).data;
  const canWrite = (mine.permissions || []).includes("MISSION_WRITE");
  const isOwner = mine.type === "MISSION_OWNER";
  const note = h("div");
  const back = h("p", { class: "back" }, h("a", { href: "#/missions" }, "All missions"));
  const act = actionRunner(note);

  const files = canWrite ? await api("GET", "/api/files").catch(() => []) : [];

  return h(
    "div",
    null,
    back,
    note,
    missionSummaryPanel({ base, mission, mine, isOwner, act }),
    canWrite ? await missionSharePanel(base, mission, note) : null,
    missionItemsPanel(base, mission, canWrite, act),
    missionFilesPanel({ base, mission, canWrite, act, files }),
    missionSubscribersPanel(base, roles, isOwner, act),
    missionLogPanel(mission, canWrite, act),
  );
}

function missionSummaryPanel({ base, mission, mine, isOwner, act }) {
  return panel(
    mission.name,
    h(
      "div",
      { class: "body" },
      kv([
        ["Description", mission.description || ""],
        ["Groups", (mission.groups || []).join(", ") || "Everyone"],
        ["Default role", roleName(mission.defaultRole)],
        ["Your role", roleName(mine)],
        [
          "Access",
          [mission.passwordProtected ? "Password protected" : null, mission.inviteOnly ? "Invite only" : null]
            .filter(Boolean)
            .join(", ") || "Open",
        ],
        ["Keywords", (mission.keywords || []).join(", ")],
        ["Created", fmtTime(mission.createTime)],
        ["Mission id", h("span", { class: "mono" }, mission.guid)],
      ]),
      h(
        "p",
        { class: "actions" },
        btn("Download as data package", {
          onclick: () => {
            location.href = base + "/archive";
          },
        }),
        " ",
        btn("Export KML", {
          onclick: () => {
            location.href = base + "/kml";
          },
        }),
        " ",
        isOwner
          ? btn("Delete mission", {
              class: "danger",
              onclick: () =>
                confirm("Delete the mission " + mission.name + "? Its files stay on the server.") &&
                act(async () => {
                  await api("DELETE", base);
                  location.hash = "#/missions";
                }),
            })
          : null,
      ),
    ),
  );
}

function missionItemsPanel(base, mission, canWrite, act) {
  return panel(
    (mission.uids || []).length + " map item(s)",
    h(
      "div",
      { class: "body flush" },
      table(
        [
          ["Name", (r) => r.details.callsign || r.data],
          ["Type", (r) => h("span", { class: "mono" }, r.details.type)],
          ["Position", (r) => fmtPos(r.details.location.lat, r.details.location.lon)],
          ["Added", (r) => fmtTime(r.timestamp)],
          canWrite
            ? [
                "",
                (r) =>
                  btn("Remove", {
                    class: "danger",
                    onclick: () => act(() => api("DELETE", base + "/contents?uid=" + encodeURIComponent(r.data))),
                  }),
              ]
            : null,
        ].filter(Boolean),
        mission.uids || [],
        "No map items. Items appear when someone adds them to the mission in ATAK.",
      ),
    ),
  );
}

function missionFilesPanel({ base, mission, canWrite, act, files }) {
  const filePick = h(
    "select",
    null,
    h("option", { value: "" }, "Choose a data package"),
    files
      .filter((f) => !(mission.contents || []).some((c) => c.data.hash === f.hash))
      .map((f) => h("option", { value: f.hash }, f.name || f.hash)),
  );
  return panel(
    (mission.contents || []).length + " file(s)",
    h(
      "div",
      { class: "body flush" },
      table(
        [
          [
            "Name",
            (r) =>
              h(
                "a",
                { href: "/Marti/sync/content?hash=" + encodeURIComponent(r.data.hash) },
                r.data.name || r.data.hash,
              ),
          ],
          ["Size", (r) => fmtSize(r.data.size || 0), "num"],
          ["Added", (r) => fmtTime(r.timestamp)],
          canWrite
            ? [
                "",
                (r) =>
                  btn("Remove", {
                    class: "danger",
                    onclick: () => act(() => api("DELETE", base + "/contents?hash=" + encodeURIComponent(r.data.hash))),
                  }),
              ]
            : null,
        ].filter(Boolean),
        mission.contents || [],
        "No files in this mission.",
      ),
      canWrite
        ? h(
            "div",
            { class: "body" },
            h(
              "form",
              {
                class: "inline",
                onsubmit: (e) => {
                  e.preventDefault();
                  if (filePick.value)
                    act(() => api("PUT", base + "/contents", { hashes: [filePick.value] }), "File added.");
                },
              },
              filePick,
              " ",
              h("button", { type: "submit" }, "Add file"),
            ),
          )
        : null,
    ),
  );
}

function missionSubscribersPanel(base, roles, isOwner, act) {
  return panel(
    roles.length + " subscriber(s)",
    h(
      "div",
      { class: "body flush" },
      table(
        [
          ["Device", (r) => h("span", { class: "mono" }, r.clientUid)],
          ["User", (r) => r.username],
          [
            "Role",
            (r) =>
              isOwner
                ? h(
                    "select",
                    {
                      "aria-label": "Role for " + r.clientUid,
                      onchange: (e) =>
                        act(
                          () =>
                            api(
                              "PUT",
                              base + "/role?clientUid=" + encodeURIComponent(r.clientUid) + "&role=" + e.target.value,
                            ),
                          "Role changed.",
                        ),
                    },
                    MISSION_ROLES.map(([v, t]) => h("option", { value: v, selected: r.role.type === v }, t)),
                  )
                : roleName(r.role),
          ],
          ["Since", (r) => fmtTime(r.createTime)],
        ],
        roles,
        "Nobody has subscribed.",
      ),
    ),
  );
}

function missionLogPanel(mission, canWrite, act) {
  const logText = h("textarea", { rows: 2, maxlength: 4000, "aria-label": "New log entry" });
  return panel(
    (mission.logs || []).length + " log entr" + ((mission.logs || []).length === 1 ? "y" : "ies"),
    h(
      "div",
      { class: "body flush" },
      table(
        [
          ["Time", (r) => fmtTime(r.dtg)],
          ["Entry", (r) => r.content],
          ["By", (r) => h("span", { class: "mono" }, r.creatorUid)],
          canWrite
            ? [
                "",
                (r) =>
                  btn("Delete", {
                    class: "danger",
                    onclick: () =>
                      act(() => api("DELETE", "/Marti/api/missions/logs/entries/" + encodeURIComponent(r.id))),
                  }),
              ]
            : null,
        ].filter(Boolean),
        mission.logs || [],
        "No log entries.",
      ),
      canWrite
        ? h(
            "div",
            { class: "body" },
            h(
              "form",
              {
                class: "inline",
                onsubmit: (e) => {
                  e.preventDefault();
                  if (logText.value.trim())
                    act(() =>
                      api("POST", "/Marti/api/missions/logs/entries", {
                        missionNames: [mission.name],
                        content: logText.value.trim(),
                      }),
                    );
                },
              },
              logText,
              " ",
              h("button", { type: "submit" }, "Add entry"),
            ),
          )
        : null,
    ),
  );
}
