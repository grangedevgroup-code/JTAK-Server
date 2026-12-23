import { h, kv, panel, table } from "../dom.js";
import { fmtPos, fmtTime, fmtUptime } from "../format.js";
import { route } from "../router.js";
import { api, session } from "../session.js";
import { updateToolbar } from "../shell.js";
import { controlPanel, updatesPanel } from "./control.js";
import { systemPanels } from "./system.js";

export async function pageServerStatus() {
  session.status = await api("GET", "/api/status");
  updateToolbar();
  const emergencies = await api("GET", "/api/emergencies");
  const stat = (label, value) =>
    h("div", { class: "stat" }, h("div", { class: "label" }, label), h("div", { class: "value" }, value));
  const out = h("div");
  if (emergencies.length) {
    out.append(
      panel(
        "Active emergencies",
        table(
          [
            ["Callsign", (r) => h("span", { class: "status-alert" }, r.callsign || r.uid)],
            ["Type", (r) => r.type, "mono"],
            ["Since", (r) => fmtTime(r.time)],
            ["Position", (r) => fmtPos(r.lat, r.lon), "mono"],
            [
              "",
              (r) =>
                session.me.admin
                  ? h(
                      "button",
                      {
                        class: "danger",
                        onclick: async () => {
                          if (!confirm("Stop repeating the emergency for " + (r.callsign || r.uid) + "?")) return;
                          await api("DELETE", "/api/emergencies/" + encodeURIComponent(r.uid));
                          route();
                        },
                      },
                      "Clear",
                    )
                  : "",
            ],
          ],
          emergencies,
        ),
      ),
    );
  }
  out.append(
    panel(
      "Summary",
      h(
        "div",
        { class: "body" },
        h(
          "div",
          { class: "stats" },
          stat("Clients", session.status.clients),
          stat("Connections", session.status.connections),
          stat("Messages routed", session.status.routed),
          stat("User accounts", session.status.users),
          stat("Data packages", session.status.files),
          stat("Memory in use", session.status.memoryMB + " MB"),
        ),
      ),
    ),
    h(
      "div",
      { class: "grid" },
      panel(
        "Server",
        kv([
          ["Name", session.status.name],
          ["Version", session.status.version],
          ["Node ID", h("span", { class: "mono" }, session.status.nodeId)],
          ["Started", fmtTime(session.status.started)],
          ["Uptime", fmtUptime(session.status.uptimeSeconds)],
          ["Java", session.status.java],
        ]),
      ),
      panel(
        "Listeners",
        kv(
          [
            ["Streaming TLS", session.status.ports.tls],
            ["Streaming TCP", session.status.ports.tcp],
            ["UDP", session.status.ports.udp],
            ["HTTPS", session.status.ports.https],
            ["Enrollment", session.status.ports.enroll],
            ["HTTP", session.status.ports.http],
          ].map(([k, v]) => [
            k,
            v > 0 ? h("span", { class: "status-on" }, "Port " + v) : h("span", { class: "status-off" }, "Off"),
          ]),
        ),
      ),
      panel(
        "Certificate authority",
        kv([
          ["Fingerprint (SHA-256)", h("span", { class: "mono" }, session.status.caFingerprint)],
          ["Expires", fmtTime(session.status.caExpires)],
          ["Download", h("a", { href: "/api/ca.pem" }, "ca.pem")],
        ]),
      ),
    ),
  );
  if (session.me.admin) out.append(await controlPanel(), await updatesPanel(), await systemPanels());
  return out;
}
