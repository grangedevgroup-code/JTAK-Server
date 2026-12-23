import { btn, field, flash, h, panel, table } from "../dom.js";
import { fmtAgo, fmtTime } from "../format.js";
import { route } from "../router.js";
import { api } from "../session.js";
import { MAX_PORT } from "../units.js";

export async function pageClients() {
  const list = await api("GET", "/api/clients");
  return h("div", null, await clientsPanel(list), await staticSubscriptionsPanel());
}

async function clientsPanel(list) {
  return panel(
    list.length + " connection(s)",
    h(
      "div",
      { class: "body flush" },
      table(
        [
          ["Callsign", (r) => r.callsign || h("i", null, "(not identified)")],
          ["User", (r) => r.user],
          ["Team / Role", (r) => [r.team, r.role].filter(Boolean).join(" / ")],
          ["Link", (r) => r.kind + (r.protobuf ? " (protobuf)" : "")],
          ["Address", (r) => r.remote, "mono"],
          ["Client", (r) => r.takv],
          ["Connected", (r) => fmtTime(r.connected)],
          ["Last seen", (r) => fmtAgo(r.lastSeen)],
          ["In / Out", (r) => r.received + " / " + r.sent + (r.dropped ? " (" + r.dropped + " dropped)" : ""), "num"],
          [
            "",
            (r) =>
              h(
                "button",
                {
                  class: "danger",
                  onclick: async () => {
                    if (!confirm("Disconnect " + (r.callsign || r.remote) + "?")) return;
                    await api("DELETE", "/api/clients/" + encodeURIComponent(r.id));
                    route();
                  },
                },
                "Disconnect",
              ),
          ],
        ],
        list,
        "No clients are connected.",
      ),
    ),
    h("button", { onclick: route }, "Refresh"),
  );
}

async function staticSubscriptionsPanel() {
  const list = await api("GET", "/api/subscriptions/static");
  const note = h("div");
  const uid = h("input", { type: "text", required: true, maxlength: 200 });
  const proto = h(
    "select",
    null,
    ["tcp", "stcp", "tls", "udp"].map((p) => h("option", { value: p }, p)),
  );
  const host = h("input", { type: "text", required: true });
  const port = h("input", { type: "number", required: true, min: 1, max: MAX_PORT });
  const groups = h("input", { type: "text", placeholder: "Group A, Group B" });
  return panel(
    list.length + " static subscription(s)",
    h(
      "div",
      { class: "body" },
      note,
      table(
        [
          ["Name", (r) => r.uid],
          ["Destination", (r) => r.protocol + "://" + r.host + ":" + r.port, "mono"],
          ["Groups", (r) => (r.groups || []).join(", ") || "Everyone"],
          ["State", (r) => r.state + (r.error ? " (" + r.error + ")" : "")],
          ["Sent", (r) => String(r.sent || 0), "num"],
          [
            "",
            (r) =>
              btn("Delete", {
                class: "danger",
                onclick: async () => {
                  if (!confirm("Stop sending traffic to " + r.uid + "?")) return;
                  try {
                    await api("DELETE", "/Marti/api/subscriptions/delete/" + encodeURIComponent(r.uid));
                    route();
                  } catch (ex) {
                    flash(note, "error", ex.message);
                  }
                },
              }),
          ],
        ],
        list,
        "No static subscriptions. A static subscription sends traffic to a fixed address, such as a gateway or a recorder.",
      ),
      h(
        "form",
        {
          class: "fields",
          onsubmit: async (e) => {
            e.preventDefault();
            try {
              await api("POST", "/Marti/api/subscriptions/add", {
                uid: uid.value.trim(),
                protocol: proto.value,
                subaddr: host.value.trim(),
                subport: port.value,
                filterGroups: groups.value.trim(),
                xpath: "*",
              });
              route();
            } catch (ex) {
              flash(note, "error", ex.message);
            }
          },
        },
        field("Name", uid),
        field("Protocol", proto),
        field("Address", host),
        field("Port", port),
        field("Groups", groups, "Comma-separated. Empty sends everyone's traffic."),
        h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Add static subscription")),
      ),
    ),
  );
}
