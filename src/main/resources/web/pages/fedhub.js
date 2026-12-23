import { field, flash, h, message, panel, table } from "../dom.js";
import { fmtTime } from "../format.js";
import { route } from "../router.js";
import { api } from "../session.js";

export async function fedHubPanel() {
  const [pol, conns] = await Promise.all([api("GET", "/api/fedhub/policy"), api("GET", "/api/fedhub/connections")]);
  const note = h("div");
  const check = (v) => h("input", { type: "checkbox", checked: !!v });
  const on = check(pol.enabled),
    brokerOnly = check(pol.brokerOnly),
    deny = check(pol.denyUnlisted);
  const body = {
    rules: pol.rules,
    nodes: (pol.nodes || []).map((n) => {
      const c = Object.assign({}, n);
      delete c.tokens;
      return c;
    }),
    edges: pol.edges,
    groupSets: pol.groupSets,
  };
  const text = h("textarea", {
    class: "mono",
    rows: 12,
    spellcheck: "false",
    "aria-label": "Hub rules, nodes and edges as JSON",
  });
  text.value = JSON.stringify(body, null, 2);
  const save = async (e) => {
    e.preventDefault();
    let more;
    try {
      more = JSON.parse(text.value || "{}");
    } catch (ex) {
      flash(note, "error", "The rules are not valid JSON: " + ex.message);
      return;
    }
    try {
      await api(
        "PUT",
        "/api/fedhub/policy",
        Object.assign({}, more, { enabled: on.checked, brokerOnly: brokerOnly.checked, denyUnlisted: deny.checked }),
      );
      route();
    } catch (ex) {
      flash(note, "error", ex.message);
    }
  };
  const nodeNames = new Map((pol.nodes || []).map((n) => [n.id, n.name || n.id]));
  const tokenNodes = (pol.nodes || []).filter((n) => n.type === "token");
  const tokenArea = h("div");
  const newToken = (node) => async () => {
    const name = prompt("Name for the new token in " + (node.name || node.id));
    if (!name) return;
    try {
      const t = await api("POST", "/api/fedhub/nodes/" + encodeURIComponent(node.id) + "/tokens", { name });
      tokenArea.replaceChildren(
        message("ok", "Give this token to the partner server. It is shown only once."),
        h("pre", { class: "mono" }, t.token),
      );
    } catch (ex) {
      flash(note, "error", ex.message);
    }
  };
  return panel(
    "Federation hub",
    h(
      "div",
      { class: "body" },
      note,
      h(
        "p",
        null,
        "Hub mode controls what this server relays between federates and server links. Name rules match a link name, where * matches anything. For finer control, list nodes (a CA, a token group, or one federate by name or certificate fingerprint) and edges between them, with optional group filters.",
      ),
      table(
        [
          ["Connection", (r) => h("b", null, r.name)],
          ["Kind", (r) => r.kind + (r.direction ? ", " + r.direction : "")],
          ["Address", (r) => r.remote, "mono"],
          ["Matches nodes", (r) => (r.nodes.length ? r.nodes.map((id) => nodeNames.get(id) || id).join(", ") : "None")],
        ],
        conns,
        "No federates or server links are connected.",
      ),
      h(
        "form",
        { class: "fields", onsubmit: save },
        field(
          "Hub mode",
          h("label", { class: "check" }, on, " Turned on"),
          "When on, traffic between federates and links passes only where a rule or edge allows it.",
        ),
        field(
          "Broker only",
          h("label", { class: "check" }, brokerOnly, " Relay only"),
          "Federated traffic is not shown to this server's own devices.",
        ),
        field(
          "Unlisted federates",
          h("label", { class: "check" }, deny, " Refuse"),
          "Refuse inbound federates that match no node.",
        ),
        field(
          "Rules, nodes and edges",
          text,
          "JSON with rules [{from, to, types}], nodes [{id, type, name, caFingerprint, federate, interconnected, allowTokenAuth}], edges [{from, to, filter, allowedGroups, disallowedGroups, types}] and groupSets {name: [groups]}.",
        ),
        h("div", { class: "actions" }, h("button", { class: "primary" }, "Save hub policy")),
      ),
      tokenNodes.length
        ? h(
            "div",
            null,
            h("h3", null, "Hub tokens"),
            tokenArea,
            table(
              [
                ["Token group", (r) => h("b", null, r.node.name || r.node.id)],
                ["Token", (r) => (r.t ? r.t.name : h("span", { class: "hint" }, "No tokens yet"))],
                [
                  "Expires",
                  (r) => {
                    if (!r.t) return "";
                    return r.t.expires ? fmtTime(new Date(r.t.expires * 1000).toISOString()) : "Never";
                  },
                ],
                [
                  "",
                  (r) =>
                    r.t
                      ? h(
                          "button",
                          {
                            class: "danger",
                            onclick: async () => {
                              if (!confirm("Revoke the token " + r.t.name + "? Servers using it are disconnected."))
                                return;
                              try {
                                await api(
                                  "DELETE",
                                  "/api/fedhub/nodes/" +
                                    encodeURIComponent(r.node.id) +
                                    "/tokens/" +
                                    encodeURIComponent(r.t.id),
                                );
                                route();
                              } catch (ex) {
                                flash(note, "error", ex.message);
                              }
                            },
                          },
                          "Revoke",
                        )
                      : h("button", { onclick: newToken(r.node) }, "New token"),
                ],
              ],
              tokenNodes.flatMap((n) =>
                (n.tokens || []).length ? n.tokens.map((t) => ({ node: n, t })).concat([{ node: n }]) : [{ node: n }],
              ),
            ),
          )
        : null,
    ),
  );
}
