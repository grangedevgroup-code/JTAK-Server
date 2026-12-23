import { btn, field, flash, h, kv, message, panel, table } from "../dom.js";
import { fmtTime } from "../format.js";
import { route } from "../router.js";
import { api } from "../session.js";
import { DEFAULT_PORT, MS_PER_DAY } from "../units.js";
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
  const tok = (cfg.federationTokenAuthentication || [])[0] || { enabled: false, port: 9002 };
  const num = (v, min) => h("input", { type: "number", min: min || 1, max: 65535, value: v });
  const check = (on) => h("input", { type: "checkbox", checked: on });
  const on = check(cfg.enabled),
    v1On = check(cfg.serverPortEnabled),
    v2On = check(cfg.serverPortEnabledv2),
    tokOn = check(tok.enabled);
  const v1 = num(cfg.serverPortv1 || DEFAULT_PORT.federationV1),
    v2 = num(cfg.serverPortv2 || DEFAULT_PORT.federationV2),
    tokPort = num(tok.port || DEFAULT_PORT.federationToken),
    hops = num(cfg.maxHops || 4);
  const groups = h("input", { type: "text", value: (cfg.groups || []).join(", ") });
  const listen = (port, enabled) =>
    !cfg.enabled
      ? "Off"
      : !enabled
        ? "Off"
        : port > 0
          ? h("span", { class: "status-on" }, "Listening on " + port)
          : "Not listening, check the event log";
  const settings = panel(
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
        ["Federation v1", listen(cfg.listeningPort, cfg.serverPortEnabled)],
        ["Federation v2", listen(cfg.listeningPortv2, cfg.serverPortEnabledv2)],
        ["Token sign-in", listen(cfg.listeningTokenPort, tok.enabled)],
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
                groups: groups.value
                  .split(",")
                  .map((g) => g.trim())
                  .filter((g) => g),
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
  const live = panel(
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
  const oName = h("input", { type: "text", maxlength: 100 }),
    oAddr = h("input", { type: "text", maxlength: 255 });
  const oPort = num(DEFAULT_PORT.federationV2),
    oVer = h("select", null, h("option", { value: 2 }, "Version 2 (gRPC)"), h("option", { value: 1 }, "Version 1"));
  oVer.onchange = () => {
    oPort.value = oVer.value === "2" ? DEFAULT_PORT.federationV2 : DEFAULT_PORT.federationV1;
  };
  const oAuth = h(
    "select",
    null,
    h("option", { value: "cert" }, "This server's certificate"),
    h("option", { value: "auto" }, "Token requested with this server's certificate"),
    h("option", { value: "token" }, "Token from the other server"),
  );
  const oToken = h("input", { type: "password", autocomplete: "off", placeholder: "Paste the token" });
  const outgoing = panel(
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
          [
            "Status",
            (o) => {
              const st = o.connectionInfoSummary || {};
              const v = st.connectionStatusValue || "DISABLED";
              return v === "CONNECTED"
                ? h("span", { class: "status-on" }, "Connected")
                : h(
                    "span",
                    null,
                    { DISABLED: "Turned off", CONNECTING: "Connecting" }[v] || "Retrying",
                    st.lastError ? h("div", { class: "hint" }, st.lastError) : null,
                  );
            },
          ],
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
              displayName: oName.value.trim(),
              address: oAddr.value.trim(),
              port: Number(oPort.value),
              protocolVersion: Number(oVer.value),
              enabled: true,
            };
            if (oAuth.value === "auto") body.useToken = true;
            if (oAuth.value === "token") {
              body.useToken = true;
              body.connectionToken = oToken.value.trim();
            }
            act(() => api("POST", "/Marti/api/outgoingconnections", body))();
          },
        },
        field("Name", oName, "A name for the other server."),
        field("Address", oAddr, "Its host name or IP address."),
        field("Protocol", oVer),
        field("Port", oPort),
        field("Sign in with", oAuth),
        field("Token", oToken, "Only for a token from the other server."),
        h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Add connection")),
      ),
    ),
  );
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
  const trust = panel(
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
  const tName = h("input", { type: "text", maxlength: 100 });
  const tDays = h(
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
  const tOut = h("div", { class: "token-out" });
  const tokens = panel(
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
              const d = Number(tDays.value);
              const r = await api("POST", "/Marti/api/generateAndSaveFederationJwtToken", {
                attributes: { name: tName.value.trim() },
                expiration: d < 0 ? -1 : Date.now() + d * MS_PER_DAY,
              });
              tOut.replaceChildren(
                message("notice", "Copy this token now. It is not shown again."),
                h("pre", { class: "codes token" }, r.data.token),
              );
            } catch (ex) {
              tOut.replaceChildren(message("error", ex.message));
            }
          },
        },
        field("Federate name", tName, "The name the other server appears under here."),
        field("Valid for", tDays),
        h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Create token")),
      ),
      tOut,
    ),
  );
  const iName = h("input", { type: "text", maxlength: 40, placeholder: "hq" });
  const iGroups = h("input", { type: "text", placeholder: "Blue, Red" });
  const iOut = h("div", { class: "token-out" });
  const jCode = h("textarea", { rows: 4, placeholder: "jtak-link:..." });
  const jName = h("input", { type: "text", maxlength: 40 });
  const jGroups = h("input", { type: "text", placeholder: "Blue, Red" });
  const groupList = (el) =>
    el.value
      .split(",")
      .map((g) => g.trim())
      .filter((g) => g);
  const linkState = (l) =>
    l.state === "connected"
      ? h("span", { class: "status-on" }, "Connected")
      : h(
          "span",
          null,
          { waiting: "Waiting for the other server", stopped: "Stopped" }[l.state] || "Retrying",
          l.error ? h("div", { class: "hint" }, l.error) : null,
        );
  const serverLinks = panel(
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
      h(
        "form",
        {
          class: "fields",
          onsubmit: async (e) => {
            e.preventDefault();
            try {
              const r = await api("POST", "/api/links/invite", {
                name: iName.value.trim(),
                groups: groupList(iGroups),
              });
              const box = h("textarea", { readonly: true, rows: 4, class: "mono link-code" });
              box.value = r.code;
              const copied = h("span", { class: "hint" });
              const file = URL.createObjectURL(new Blob([r.code + "\n"], { type: "text/plain" }));
              iOut.replaceChildren(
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
              iOut.replaceChildren(message("error", ex.message));
            }
          },
        },
        field("Other server's name", iName, "Used for its sign-in here, for example hq or partner-team."),
        field("Groups", iGroups, "Groups it may read and write, separated by commas. Empty uses the default groups."),
        h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Create link code")),
      ),
      iOut,
      h("h3", null, "Join another server"),
      h(
        "form",
        {
          class: "fields",
          onsubmit: (e) => {
            e.preventDefault();
            act(() =>
              api("POST", "/api/links/join", {
                code: jCode.value.trim(),
                name: jName.value.trim(),
                groups: groupList(jGroups),
              }),
            )();
          },
        },
        field("Link code", jCode, "A code from another JTAK Server or GolangTAKServer."),
        field("Name", jName, "Optional. Defaults to the other server's name."),
        field("Groups", jGroups, "Groups to share over this link, separated by commas."),
        h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Join")),
      ),
    ),
  );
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
