import { btn, field, flash, h, kv, message, panel, table } from "../dom.js";
import { route } from "../router.js";
import { api } from "../session.js";

export async function clusterPanel() {
  const clusterStatus = await api("GET", "/api/cluster").catch(() => null);
  if (!clusterStatus) return h("div");
  const note = h("div");
  const out = h("div", { class: "token-out" });
  const code = h("textarea", { rows: 4, placeholder: "jtak-cluster:..." });
  const wrap = (fn) => async () => {
    try {
      await fn();
    } catch (ex) {
      flash(note, "error", ex.message);
    }
  };
  const state = (n) => {
    if (n.state === "connected") {
      return h("span", { class: "status-on" }, n.synced ? "Connected, in sync" : "Connected, syncing");
    }
    return h("span", null, "Connecting", n.error ? h("div", { class: "hint" }, n.error) : null);
  };
  return panel(
    "Cluster",
    h(
      "div",
      { class: "body" },
      note,
      h(
        "p",
        null,
        "A cluster runs several JTAK servers as one, for example behind a load balancer. Users, certificates, missions, files and settings made on any node reach every node, and devices on different nodes see each other.",
      ),
      kv([
        ["This node", h("span", { class: "mono" }, clusterStatus.url)],
        ["Cluster", clusterStatus.enabled ? h("span", { class: "status-on" }, "On") : "Off"],
      ]),
      table(
        [
          ["Node", (n) => n.name],
          ["Address", (n) => h("span", { class: "mono" }, n.url || "")],
          ["Status", state],
          ["Devices", (n) => n.devices || 0],
          ["Received", (n) => n.received || 0],
          ["Sent", (n) => n.sent || 0],
        ],
        clusterStatus.nodes || [],
        clusterStatus.enabled ? "No other node is connected." : "This server is not in a cluster.",
      ),
      h("h3", null, "Add a node"),
      h(
        "p",
        { class: "actions" },
        btn("Create join code", {
          class: "primary",
          onclick: wrap(async () => {
            const r = await api("POST", "/api/cluster/invite");
            const box = h("textarea", { readonly: true, rows: 4, class: "mono link-code" });
            box.value = r.code;
            out.replaceChildren(
              message(
                "notice",
                "Paste this on the new node. It holds this server's certificate authority key and the cluster secret, so send it privately.",
              ),
              box,
              h(
                "div",
                { class: "actions" },
                btn("Copy code", {
                  onclick: async () => {
                    try {
                      await navigator.clipboard.writeText(r.code);
                    } catch (ex) {
                      box.select();
                    }
                  },
                }),
              ),
            );
          }),
        }),
      ),
      out,
      h("h3", null, "Join a cluster"),
      h(
        "form",
        {
          class: "fields",
          onsubmit: (e) => {
            e.preventDefault();
            if (
              !confirm(
                "Joining replaces this server's certificate authority with the cluster's. Certificates this server issued stop working. Join?",
              )
            )
              return;
            wrap(async () => {
              const r = await api("POST", "/api/cluster/join", { code: code.value.trim() });
              flash(note, "ok", r.message);
            })();
          },
        },
        field("Join code", code, "From another node's Create join code."),
        h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Join")),
      ),
      clusterStatus.enabled
        ? h(
            "p",
            { class: "actions" },
            btn("Leave the cluster", {
              class: "danger",
              onclick: wrap(async () => {
                if (!confirm("Stop sharing data with the other nodes? Data already copied stays here.")) return;
                await api("POST", "/api/cluster/leave");
                route();
              }),
            }),
          )
        : null,
    ),
  );
}
