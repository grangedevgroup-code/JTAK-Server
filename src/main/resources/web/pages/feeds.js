import { btn, field, h, panel, table } from "../dom.js";
import { commaList, fmtAgo } from "../format.js";
import { actionRunner } from "../router.js";
import { api, changesSaver } from "../session.js";
import { MAX_PORT } from "../units.js";

const INPUT_PROTOCOLS = [
  ["tcp", "TCP"],
  ["tls", "TLS (certificate required)"],
  ["udp", "UDP"],
  ["mcast", "Multicast UDP"],
];

export async function pageFeeds() {
  const inputs = (await api("GET", "/Marti/api/inputs")).data || [];
  const feeds = (await api("GET", "/Marti/api/datafeeds")).data || [];
  const msg = await api("GET", "/Marti/api/inputs/config");
  const storeForward = (await api("GET", "/Marti/api/inputs/storeForwardChat/enabled")).data;
  const groups = await api("GET", "/api/groups").catch(() => []);
  const note = h("div");
  const act = actionRunner(note);
  const form = (kind) => {
    const name = h("input", { type: "text", maxlength: 100, required: true });
    const proto = h(
      "select",
      null,
      INPUT_PROTOCOLS.map(([v, t]) => h("option", { value: v }, t)),
    );
    const port = h("input", { type: "number", min: 1, max: MAX_PORT, required: true });
    const mgroup = h("input", { type: "text", placeholder: "239.2.3.1" });
    const gsel = h(
      "select",
      { multiple: true, size: Math.min(5, Math.max(2, groups.length)) },
      groups.map((g) => h("option", { value: g.name }, g.name)),
    );
    const tags = h("input", { type: "text", placeholder: "ais, sensors" });
    const archive = h("input", { type: "checkbox", checked: true });
    return h(
      "form",
      {
        class: "fields",
        onsubmit: (e) => {
          e.preventDefault();
          const body = {
            name: name.value.trim(),
            protocol: proto.value,
            port: Number(port.value),
            archive: archive.checked,
            filterGroups: Array.from(gsel.selectedOptions).map((o) => o.value),
          };
          if (proto.value === "mcast") body.group = mgroup.value.trim();
          if (kind === "feed") body.tags = commaList(tags.value);
          act(
            () => api("POST", kind === "feed" ? "/Marti/api/datafeeds" : "/Marti/api/inputs", body),
            kind === "feed" ? "Data feed added." : "Input added.",
          );
        },
      },
      field("Name", name),
      field("Protocol", proto),
      field("Port", port),
      field("Multicast group", mgroup, "Only for multicast."),
      field(
        "Groups",
        gsel,
        kind === "feed"
          ? "Who can see the feed. Leave empty for everyone."
          : "Groups that devices connecting here join. Leave empty for the anonymous group.",
      ),
      kind === "feed" ? field("Tags", tags, "Separate tags with commas.") : null,
      field("Keep in history", archive),
      h(
        "div",
        { class: "actions" },
        h("button", { class: "primary", type: "submit" }, kind === "feed" ? "Add data feed" : "Add input"),
      ),
    );
  };

  return h(
    "div",
    null,
    note,
    inputsPanel(inputs, act),
    panel(
      "Add an input",
      h(
        "div",
        { class: "body" },
        h("p", { class: "hint" }, "An input is another port where ATAK, iTAK and WinTAK devices can connect."),
        form("input"),
      ),
    ),
    dataFeedsPanel(feeds, act),
    panel(
      "Add a data feed",
      h(
        "div",
        { class: "body" },
        h(
          "p",
          { class: "hint" },
          "A data feed takes CoT from a sensor or another system. Devices do not receive anything on a feed port. Missions can include a feed.",
        ),
        form("feed"),
      ),
    ),
    messagingPanel(act, msg, storeForward),
  );
}

function inputsPanel(inputs, act) {
  return panel(
    "Inputs",
    h(
      "div",
      { class: "body flush" },
      table(
        [
          ["Name", (r) => r.input.name],
          ["Protocol", (r) => r.input.protocol.toUpperCase()],
          ["Port", (r) => String(r.input.port), "num"],
          ["Sign-in", (r) => ({ X_509: "Certificate", FILE: "Account" })[r.input.auth] || "Anonymous"],
          [
            "Groups",
            (r) => {
              const named = (r.input.filtergroup || []).join(", ");
              if (named || r.input.builtIn) return named;
              return r.dataFeedUuid ? "Everyone" : "Anonymous group";
            },
          ],
          ["Clients", (r) => String(r.numClients), "num"],
          ["Messages", (r) => String(r.messagesReceived), "num"],
          [
            "Status",
            (r) => {
              if (r.error) return h("span", { class: "bad" }, r.error);
              return r.running ? "Listening" : "Stopped";
            },
          ],
          ["", (r) => inputOrigin(r, act)],
        ],
        inputs,
        "No inputs.",
      ),
    ),
  );
}

function dataFeedsPanel(feeds, act) {
  return panel(
    feeds.length + " data feed(s)",
    h(
      "div",
      { class: "body flush" },
      table(
        [
          ["Name", (r) => r.name],
          [
            "Type",
            (r) => (r.type === "Predicate" ? "Predicate" : (r.protocol || "").toUpperCase() + " " + (r.port || "")),
          ],
          ["Tags", (r) => (r.tags || []).join(", ")],
          ["Groups", (r) => (r.filterGroups || []).join(", ") || "Everyone"],
          ["Messages", (r) => String(r.messages), "num"],
          ["Last message", (r) => (r.lastSeen ? fmtAgo(r.lastSeen) : "None yet")],
          [
            "Status",
            (r) => {
              if (r.error) return h("span", { class: "bad" }, r.error);
              return r.enabled ? "Listening" : "Off";
            },
          ],
          [
            "",
            (r) =>
              btn("Delete", {
                class: "danger",
                onclick: () =>
                  confirm("Delete the data feed " + r.name + "? Missions using it stop getting its data.") &&
                  act(() => api("DELETE", "/Marti/api/datafeeds/" + encodeURIComponent(r.uuid))),
              }),
          ],
        ],
        feeds,
        "No data feeds.",
      ),
    ),
  );
}

function messagingPanel(act, msg, storeForward) {
  const latest = h("input", { type: "checkbox", checked: msg.latestSA });
  const archive = h("input", { type: "checkbox", checked: msg.archive });
  const store = h("input", { type: "checkbox", checked: storeForward });
  const save = changesSaver(
    () => [{ latestSA: latest.checked }, { archive: archive.checked }, { storeForwardChat: store.checked }],
    async ({ storeForwardChat, ...messaging }) => {
      await api("PUT", "/Marti/api/inputs/config", messaging);
      if (storeForwardChat === undefined) return;
      await api("PUT", "/Marti/api/inputs/storeForwardChat/" + (storeForwardChat ? "enable" : "disable"));
    },
  );
  return panel(
    "Messaging",
    h(
      "div",
      { class: "body" },
      h(
        "form",
        {
          class: "fields",
          onsubmit: (e) => {
            e.preventDefault();
            act(save, "Messaging settings saved.");
          },
        },
        field("Send latest positions", latest, "New devices get everyone's last position when they connect."),
        field("Keep message history", archive),
        field(
          "Hold chat for offline users",
          store,
          "Direct chat to someone who is offline is delivered when they connect, for up to 7 days.",
        ),
        h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save")),
      ),
    ),
  );
}

// Inputs made here can be deleted, and the others say where they come from.
function inputOrigin(status, act) {
  if (status.input.builtIn) return "Built in";
  if (status.dataFeedUuid) return "Data feed";
  const name = status.input.name;
  return btn("Delete", {
    class: "danger",
    onclick: () =>
      confirm("Delete the input " + name + "? Devices connected to it are dropped.") &&
      act(() => api("DELETE", "/Marti/api/inputs/" + encodeURIComponent(name))),
  });
}
