import { btn, field, flash, h, kv, message, panel, table } from "../dom.js";
import { route } from "../router.js";
import { api } from "../session.js";
import { runAction } from "./control.js";

export async function pageRemote() {
  const c = await api("GET", "/api/control");
  const note = h("div");
  if (!c.agent) {
    return panel(
      "Remote access",
      h(
        "div",
        { class: "body" },
        h(
          "p",
          null,
          "Tailscale and ZeroTier let devices reach this server from anywhere without opening ports on your router.",
        ),
        h(
          "p",
          { class: "hint" },
          "Joining needs the JTAK control service. Run the install command again on this computer to add it, or use the command line: sudo jtak tailscale up, sudo jtak zerotier join NETWORK_ID.",
        ),
      ),
    );
  }
  const tailscale = c.agent.vpn.tailscale || {};
  const zerotier = c.agent.vpn.zerotier || {};
  const key = h("input", { type: "password", autocomplete: "off", placeholder: "tskey-auth-..." });
  const host = h("input", { type: "text", maxlength: 63, placeholder: "jtak" });
  const net = h("input", { type: "text", maxlength: 16, placeholder: "16 hexadecimal characters" });
  const go = (action, args) => async () => {
    try {
      await runAction(note, action, args);
      route();
    } catch (ex) {
      flash(note, "error", ex.message);
    }
  };
  return h(
    "div",
    null,
    note,
    c.certNeedsRestart
      ? message(
          "notice",
          "New VPN addresses were added. Restart the server from Server status so its certificate includes them.",
        )
      : null,
    h(
      "div",
      { class: "grid" },
      panel(
        "Tailscale",
        h(
          "div",
          { class: "body" },
          kv([
            ["Installed", tailscale.installed ? "Yes" : "No, it is installed when you connect"],
            tailscale.installed
              ? [
                  "State",
                  tailscale.state === "Running"
                    ? h("span", { class: "status-on" }, "Connected")
                    : tailscale.state || "Not connected",
                ]
              : null,
            tailscale.dnsName ? ["Name", h("span", { class: "mono" }, tailscale.dnsName)] : null,
            (tailscale.addresses || []).length ? ["Addresses", (tailscale.addresses || []).join(", ")] : null,
            tailscale.tailnet ? ["Tailnet", tailscale.tailnet] : null,
          ]),
          h(
            "form",
            {
              class: "fields",
              onsubmit: (e) => {
                e.preventDefault();
                const args = {};
                if (key.value.trim()) args.authKey = key.value.trim();
                if (host.value.trim()) args.hostname = host.value.trim();
                go("tailscale-up", args)();
              },
            },
            field(
              "Auth key",
              key,
              "Create one in the Tailscale admin console under Settings, Keys. Without a key, the result shows a sign-in link.",
            ),
            field("Device name", host, "Optional. The name this server gets on your tailnet."),
            h(
              "div",
              { class: "actions" },
              h("button", { class: "primary", type: "submit" }, "Connect"),
              " ",
              tailscale.state === "Running" ? btn("Disconnect", { onclick: go("tailscale-down", {}) }) : null,
            ),
          ),
        ),
      ),
      panel(
        "ZeroTier",
        h(
          "div",
          { class: "body" },
          kv([
            ["Installed", zerotier.installed ? "Yes" : "No, it is installed when you join"],
            zerotier.node ? ["Node id", h("span", { class: "mono" }, zerotier.node)] : null,
          ]),
          table(
            [
              ["Network", (n) => h("span", { class: "mono" }, n.id)],
              ["Name", (n) => n.name],
              [
                "Status",
                (n) =>
                  n.status === "OK"
                    ? h("span", { class: "status-on" }, "Connected")
                    : n.status === "ACCESS_DENIED"
                      ? "Waiting for approval"
                      : n.status,
              ],
              ["Addresses", (n) => (n.addresses || []).join(", ")],
              [
                "",
                (n) =>
                  btn("Leave", {
                    class: "danger",
                    onclick: () => confirm("Leave network " + n.id + "?") && go("zerotier-leave", { network: n.id })(),
                  }),
              ],
            ],
            zerotier.networks || [],
            "Not in any network.",
          ),
          h(
            "form",
            {
              class: "fields",
              onsubmit: (e) => {
                e.preventDefault();
                go("zerotier-join", { network: net.value.trim() })();
              },
            },
            field(
              "Network id",
              net,
              "From my.zerotier.com. On a private network, approve this server's node id in the member list.",
            ),
            h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Join")),
          ),
        ),
      ),
    ),
  );
}
