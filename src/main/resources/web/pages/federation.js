import { btn, field, flash, h, kv, message, panel, table } from "../dom.js";
import { commaList, fmtTime } from "../format.js";
import { route } from "../router.js";
import { api } from "../session.js";
import { DEFAULT_PORT, MAX_PORT, MS_PER_DAY } from "../units.js";
import { clusterPanel } from "./cluster.js";
import { fedHubPanel } from "./fedhub.js";

const DEFAULT_TOKEN_DAYS = 30;

export async function pageFederation() {
  const [cfgR, connR, outR, caR, links] = await Promise.all([
    api("GET", "/Marti/api/federationconfig"),
    api("GET", "/Marti/api/activeconnections"),
    api("GET", "/Marti/api/outgoingconnections"),
    api("GET", "/Marti/api/federatecertificates"),
    api("GET", "/api/links"),
  ]);
  const cfg = cfgR.data,
    conns = connR.data || [],
    outs = outR.data || [],
    cas = caR.data || [];
  const note = h("div");
  const act = (fn) => async () => {
    try {
      await fn();
      route();
    } catch (ex) {
      flash(note, "error", ex.message);
    }
  };
  const settings = federationSettingsPanel(cfg, act);
  const live = connectedFederatesPanel(cfg, conns);
  const outgoing = outgoingConnectionsPanel(outs, act);
  const trust = trustedAuthoritiesPanel(cas, act);
  const tokens = federationTokensPanel();
  const serverLinks = serverLinksPanel(links, act);
  return h(
    "div",
    null,
    note,
    settings,
    live,
    serverLinks,
    await fedHubPanel(),
    await clusterPanel(),
    outgoing,
    trust,
    tokens,
  );
}

function federationSettingsPanel(cfg, act) {
  const tok = (cfg.federationTokenAuthentication || [])[0] || { enabled: false, port: 9002 };
  const on = checkbox(cfg.enabled),
    v1On = checkbox(cfg.serverPortEnabled),
    v2On = checkbox(cfg.serverPortEnabledv2),
    tokOn = checkbox(tok.enabled);
  const v1 = numberInput(cfg.serverPortv1 || DEFAULT_PORT.federationV1),
    v2 = numberInput(cfg.serverPortv2 || DEFAULT_PORT.federationV2),
    tokPort = numberInput(tok.port || DEFAULT_PORT.federationToken),
    hops = numberInput(cfg.maxHops || 4);
  const groups = h("input", { type: "text", value: (cfg.groups || []).join(", ") });
  return panel(
    "Settings",
    h(
      "div",
      { class: "body" },
      h(
        "p",
        null,
        "Federation shares positions, chat and contacts with other TAK servers. Each side trusts the other's certificate authority, then one side connects to the other.",
      ),
      kv([
        ["Federation v1", listenText(cfg.enabled && cfg.serverPortEnabled, cfg.listeningPort)],
        ["Federation v2", listenText(cfg.enabled && cfg.serverPortEnabledv2, cfg.listeningPortv2)],
        ["Token sign-in", listenText(cfg.enabled && tok.enabled, cfg.listeningTokenPort)],
        [
          "This server's CA",
          h("a", { href: "/api/ca.pem", download: "ca.pem" }, "Download ca.pem to give to the other server"),
        ],
      ]),
      h(
        "form",
        {
          class: "fields",
          onsubmit: (e) => {
            e.preventDefault();
            act(() =>
              api("PUT", "/Marti/api/federationconfig", {
                enabled: on.checked,
                serverPortEnabled: v1On.checked,
                serverPortv1: Number(v1.value),
                serverPortEnabledv2: v2On.checked,
                serverPortv2: Number(v2.value),
                maxHops: Number(hops.value),
                federationTokenAuthentication: [{ enabled: tokOn.checked, port: Number(tokPort.value) }],
                groups: commaList(groups.value),
              }),
            )();
          },
        },
        field("Federation", h("label", { class: "check" }, on, " Turned on")),
        field(
          "Version 1 port",
          h("span", { class: "inline" }, h("label", { class: "check" }, v1On, " Listen "), v1),
          "TCP port for the older protocol, 9000 by default.",
        ),
        field(
          "Version 2 port",
          h("span", { class: "inline" }, h("label", { class: "check" }, v2On, " Listen "), v2),
          "gRPC port that current TAK servers use, 9001 by default.",
        ),
        field(
          "Token port",
          h("span", { class: "inline" }, h("label", { class: "check" }, tokOn, " Listen "), tokPort),
          "Lets a federate connect with a token instead of a certificate, 9002 by default.",
        ),
        field("Shared groups", groups, "Groups whose traffic is sent to federates, separated by commas."),
        field("Most hops", hops, "How many servers a message may pass through."),
        h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save")),
      ),
    ),
  );
}

function connectedFederatesPanel(cfg, conns) {
  return panel(
    "Connected federates",
    table(
      [
        ["Name", (c) => c.name],
        ["Direction", (c) => (c.direction === "INBOUND" ? "They connected" : "We connected")],
        ["Version", (c) => c.version],
        ["Since", (c) => fmtTime(c.since)],
        ["Received", (c) => c.messagesReceived],
        ["Sent", (c) => c.messagesSent],
        ["Contacts", (c) => c.contacts],
      ],
      conns,
      cfg.enabled ? "No federate is connected." : "Federation is off.",
    ),
  );
}

function outgoingConnectionsPanel(outs, act) {
  const name = h("input", { type: "text", maxlength: 100 }),
    address = h("input", { type: "text", maxlength: 255 });
  const port = numberInput(DEFAULT_PORT.federationV2),
    version = h("select", null, h("option", { value: 2 }, "Version 2 (gRPC)"), h("option", { value: 1 }, "Version 1"));
  version.onchange = () => {
    port.value = version.value === "2" ? DEFAULT_PORT.federationV2 : DEFAULT_PORT.federationV1;
  };
  const signIn = h(
    "select",
    null,
    h("option", { value: "cert" }, "This server's certificate"),
    h("option", { value: "auto" }, "Token requested with this server's certificate"),
    h("option", { value: "token" }, "Token from the other server"),
  );
  const token = h("input", { type: "password", autocomplete: "off", placeholder: "Paste the token" });
  return panel(
    "Outgoing connections",
    h(
      "div",
      { class: "body" },
      table(
        [
          ["Name", (o) => o.outgoingConnection.displayName],
          [
            "Address",
            (o) => h("span", { class: "mono" }, o.outgoingConnection.address + ":" + o.outgoingConnection.port),
          ],
          ["Version", (o) => "v" + o.outgoingConnection.protocolVersion],
          ["Sign-in", (o) => (o.outgoingConnection.useToken ? "Token" : "Certificate")],
          ["Status", (o) => outgoingState(o.connectionInfoSummary || {})],
          [
            "",
            (o) => {
              const n = o.outgoingConnection.displayName,
                en = o.outgoingConnection.enabled;
              return h(
                "span",
                null,
                btn(en ? "Turn off" : "Turn on", {
                  onclick: act(() =>
                    api("POST", "/Marti/api/outgoingconnectionstatus/" + encodeURIComponent(n) + "?newStatus=" + !en),
                  ),
                }),
                " ",
                btn("Delete", {
                  class: "danger",
                  onclick: () =>
                    confirm("Delete the connection to " + n + "?") &&
                    act(() => api("DELETE", "/Marti/api/outgoingconnections/" + encodeURIComponent(n)))(),
                }),
              );
            },
          ],
        ],
        outs,
        "No outgoing connections.",
      ),
      h(
        "form",
        {
          class: "fields",
          onsubmit: (e) => {
            e.preventDefault();
            const body = {
              displayName: name.value.trim(),
              address: address.value.trim(),
              port: Number(port.value),
              protocolVersion: Number(version.value),
              enabled: true,
            };
            if (signIn.value === "auto") body.useToken = true;
            if (signIn.value === "token") {
              body.useToken = true;
              body.connectionToken = token.value.trim();
            }
            act(() => api("POST", "/Marti/api/outgoingconnections", body))();
          },
        },
        field("Name", name, "A name for the other server."),
        field("Address", address, "Its host name or IP address."),
        field("Protocol", version),
        field("Port", port),
        field("Sign in with", signIn),
        field("Token", token, "Only for a token from the other server."),
        h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Add connection")),
      ),
    ),
  );
}

function trustedAuthoritiesPanel(cas, act) {
  const pem = h("textarea", { rows: 5, placeholder: "-----BEGIN CERTIFICATE-----" });
  const file = h("input", { type: "file", accept: ".pem,.crt,.cer,.der" });
  const uploadCa = async () => {
    const body = file.files[0] ? await file.files[0].arrayBuffer() : pem.value.trim();
    if (!body || (typeof body === "string" && !body.includes("BEGIN CERTIFICATE")))
      throw new Error("Choose a certificate file or paste a PEM certificate.");
    const r = await fetch("/Marti/api/federatecertificates", {
      method: "POST",
      credentials: "same-origin",
      headers: { "Content-Type": "application/octet-stream" },
      body,
    });
    if (!r.ok) throw new Error((await r.text()) || "upload failed (" + r.status + ")");
  };
  return panel(
    "Trusted certificate authorities",
    h(
      "div",
      { class: "body" },
      table(
        [
          ["Subject", (c) => c.subjectDn],
          ["Fingerprint", (c) => h("span", { class: "mono" }, c.fingerprint)],
          ["Expires", (c) => fmtTime(c.notAfter)],
          [
            "Token sign-in",
            (c) =>
              h(
                "label",
                { class: "check" },
                h("input", {
                  type: "checkbox",
                  checked: c.allowTokenAuth,
                  onchange: (e) =>
                    act(() =>
                      api("POST", "/Marti/api/federatecatokenauth", {
                        caId: c.fingerprint,
                        allowTokenAuth: e.target.checked,
                        tokenAuthDuration: c.tokenAuthDuration || DEFAULT_TOKEN_DAYS,
                      }),
                    )(),
                }),
                " Allowed",
              ),
          ],
          [
            "",
            (c) =>
              btn("Remove", {
                class: "danger",
                onclick: () =>
                  confirm("Stop trusting " + c.subjectDn + "?") &&
                  act(() => api("DELETE", "/Marti/api/federatecertificates/" + encodeURIComponent(c.fingerprint)))(),
              }),
          ],
        ],
        cas,
        "No certificate authority is trusted yet. Add the other server's CA certificate.",
      ),
      h(
        "form",
        {
          class: "fields",
          onsubmit: (e) => {
            e.preventDefault();
            act(uploadCa)();
          },
        },
        field("CA certificate", file, "The other server's CA certificate file, PEM or DER."),
        field("Or paste PEM", pem),
        h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Trust this CA")),
      ),
    ),
  );
}

function federationTokensPanel() {
  const name = h("input", { type: "text", maxlength: 100 });
  const days = h(
    "select",
    null,
    [
      [1, "1 day"],
      [7, "7 days"],
      [30, "30 days"],
      [365, "1 year"],
      [-1, "Never expires"],
    ].map(([v, t]) => h("option", { value: v, selected: v === DEFAULT_TOKEN_DAYS }, t)),
  );
  const out = h("div", { class: "token-out" });
  return panel(
    "Federation tokens",
    h(
      "div",
      { class: "body" },
      h("p", null, "A token lets another server connect to the token port without a certificate from a trusted CA."),
      h(
        "form",
        {
          class: "fields",
          onsubmit: async (e) => {
            e.preventDefault();
            try {
              const d = Number(days.value);
              const r = await api("POST", "/Marti/api/generateAndSaveFederationJwtToken", {
                attributes: { name: name.value.trim() },
                expiration: d < 0 ? -1 : Date.now() + d * MS_PER_DAY,
              });
              out.replaceChildren(
                message("notice", "Copy this token now. It is not shown again."),
                h("pre", { class: "codes token" }, r.data.token),
              );
            } catch (ex) {
              out.replaceChildren(message("error", ex.message));
            }
          },
        },
        field("Federate name", name, "The name the other server appears under here."),
        field("Valid for", days),
        h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Create token")),
      ),
      out,
    ),
  );
}

function serverLinksPanel(links, act) {
  const out = h("div", { class: "token-out" });
  return panel(
    "Server links",
    h(
      "div",
      { class: "body" },
      h(
        "p",
        null,
        "A server link joins two servers with one code and no certificate setup. One server creates a code for the other, which pastes it to connect. Positions, chat and markers in the chosen groups then pass both ways.",
      ),
      table(
        [
          ["Name", (l) => l.name],
          ["Role", (l) => (l.role === "joined" ? "We joined" : "They joined")],
          ["Address", (l) => h("span", { class: "mono" }, l.url)],
          ["Status", linkState],
          ["Contacts", (l) => l.contacts],
          ["Received", (l) => l.received],
          ["Sent", (l) => l.sent],
          [
            "",
            (l) =>
              btn("Remove", {
                class: "danger",
                onclick: () =>
                  confirm("Remove the link " + l.name + "?") &&
                  act(() => api("DELETE", "/api/links/" + encodeURIComponent(l.name)))(),
              }),
          ],
        ],
        links || [],
        "No server links.",
      ),
      h("h3", null, "Invite another server"),
      inviteForm(out),
      out,
      h("h3", null, "Join another server"),
      joinForm(act),
    ),
  );
}

function numberInput(value, min) {
  return h("input", { type: "number", min: min || 1, max: MAX_PORT, value: value });
}

function checkbox(isChecked) {
  return h("input", { type: "checkbox", checked: isChecked });
}

function listenText(isOn, port) {
  if (!isOn) return "Off";
  if (port > 0) return h("span", { class: "status-on" }, "Listening on " + port);
  return "Not listening, check the event log";
}

function inviteForm(out) {
  const name = h("input", { type: "text", maxlength: 40, placeholder: "hq" });
  const groups = h("input", { type: "text", placeholder: "Blue, Red" });
  return h(
    "form",
    {
      class: "fields",
      onsubmit: async (e) => {
        e.preventDefault();
        try {
          const r = await api("POST", "/api/links/invite", {
            name: name.value.trim(),
            groups: commaList(groups.value),
          });
          const box = h("textarea", { readonly: true, rows: 4, class: "mono link-code" });
          box.value = r.code;
          const copied = h("span", { class: "hint" });
          const file = URL.createObjectURL(new Blob([r.code + "\n"], { type: "text/plain" }));
          out.replaceChildren(
            message(
              "notice",
              "Give this code to the other server. It holds a key, so send it privately. It is not shown again.",
            ),
            box,
            h(
              "div",
              { class: "actions" },
              btn("Copy code", {
                onclick: async () => {
                  try {
                    await navigator.clipboard.writeText(r.code);
                    copied.textContent = " Copied.";
                  } catch (ex) {
                    box.select();
                    copied.textContent = " Press Ctrl+C to copy.";
                  }
                },
              }),
              " ",
              h("a", { class: "button", href: file, download: r.user + "-link-code.txt" }, "Download code"),
              copied,
            ),
          );
        } catch (ex) {
          out.replaceChildren(message("error", ex.message));
        }
      },
    },
    field("Other server's name", name, "Used for its sign-in here, for example hq or partner-team."),
    field("Groups", groups, "Groups it may read and write, separated by commas. Empty uses the default groups."),
    h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Create link code")),
  );
}

function joinForm(act) {
  const code = h("textarea", { rows: 4, placeholder: "jtak-link:..." });
  const name = h("input", { type: "text", maxlength: 40 });
  const groups = h("input", { type: "text", placeholder: "Blue, Red" });
  return h(
    "form",
    {
      class: "fields",
      onsubmit: (e) => {
        e.preventDefault();
        act(() =>
          api("POST", "/api/links/join", {
            code: code.value.trim(),
            name: name.value.trim(),
            groups: commaList(groups.value),
          }),
        )();
      },
    },
    field("Link code", code, "A code from another JTAK Server or GolangTAKServer."),
    field("Name", name, "Optional. Defaults to the other server's name."),
    field("Groups", groups, "Groups to share over this link, separated by commas."),
    h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Join")),
  );
}

function linkState(link) {
  if (link.state === "connected") return h("span", { class: "status-on" }, "Connected");
  const text = { waiting: "Waiting for the other server", stopped: "Stopped" }[link.state] || "Retrying";
  return h("span", null, text, link.error ? h("div", { class: "hint" }, link.error) : null);
}

function outgoingState(summary) {
  const state = summary.connectionStatusValue || "DISABLED";
  if (state === "CONNECTED") return h("span", { class: "status-on" }, "Connected");
  const text = { DISABLED: "Turned off", CONNECTING: "Connecting" }[state] || "Retrying";
  return h("span", null, text, summary.lastError ? h("div", { class: "hint" }, summary.lastError) : null);
}
