"use strict";

(() => {
  const app = document.getElementById("app");
  let me = null;
  let status = null;
  let timer = null;

  function h(tag, attrs, ...kids) {
    const el = document.createElement(tag);
    for (const [k, v] of Object.entries(attrs || {})) {
      if (v === null || v === undefined || v === false) continue;
      if (k.startsWith("on")) el.addEventListener(k.slice(2), v);
      else if (k === "class") el.className = v;
      else if (k === "value") el.value = v;
      else if (k === "checked") el.checked = !!v;
      else el.setAttribute(k, v === true ? "" : v);
    }
    for (const kid of kids.flat()) {
      if (kid === null || kid === undefined || kid === false) continue;
      el.append(kid instanceof Node ? kid : document.createTextNode(String(kid)));
    }
    return el;
  }

  async function api(method, path, body) {
    const opt = { method, credentials: "same-origin", headers: {} };
    if (body !== undefined) {
      opt.headers["Content-Type"] = "application/json";
      opt.body = JSON.stringify(body);
    }
    const r = await fetch(path, opt);
    if (r.status === 401 && path !== "/login") {
      const wasSignedIn = me !== null;
      me = null;
      renderLogin(wasSignedIn ? "Your session has ended. Sign in again." : null);
      throw new Error("signed out");
    }
    const text = await r.text();
    let data = text;
    if ((r.headers.get("Content-Type") || "").includes("json") && text) data = JSON.parse(text);
    if (!r.ok) throw new Error(typeof data === "string" && data ? data : (data && data.error) || "request failed (" + r.status + ")");
    return data;
  }

  function fmtTime(s) {
    if (!s) return "";
    const d = new Date(s);
    if (isNaN(d)) return s;
    const p = n => String(n).padStart(2, "0");
    return d.getFullYear() + "-" + p(d.getMonth() + 1) + "-" + p(d.getDate()) + " " + p(d.getHours()) + ":" + p(d.getMinutes()) + ":" + p(d.getSeconds());
  }

  function fmtAgo(s) {
    const sec = Math.max(0, Math.round((Date.now() - new Date(s).getTime()) / 1000));
    if (sec < 60) return sec + " s ago";
    if (sec < 3600) return Math.round(sec / 60) + " min ago";
    if (sec < 86400) return Math.round(sec / 3600) + " h ago";
    return Math.round(sec / 86400) + " d ago";
  }

  function fmtUptime(sec) {
    const d = Math.floor(sec / 86400), hr = Math.floor(sec % 86400 / 3600), m = Math.floor(sec % 3600 / 60);
    return (d ? d + "d " : "") + hr + "h " + m + "m";
  }

  function fmtSize(n) {
    if (n < 1024) return n + " B";
    if (n < 1048576) return (n / 1024).toFixed(1) + " KB";
    return (n / 1048576).toFixed(1) + " MB";
  }

  function fmtPos(lat, lon) {
    if (lat === undefined || Math.abs(lat) > 90 || (lat === 0 && lon === 0)) return "";
    return lat.toFixed(5) + ", " + lon.toFixed(5);
  }

  function panel(title, body, tools) {
    return h("div", { class: "panel" },
      h("div", { class: "head" }, h("span", null, title), tools ? h("span", null, tools) : null),
      body);
  }

  function table(cols, rows, emptyText) {
    if (!rows.length) return h("div", { class: "empty" }, emptyText || "No records.");
    return h("div", { class: "scroll" }, h("table", { class: "data" },
      h("thead", null, h("tr", null, cols.map(c => h("th", null, c[0])))),
      h("tbody", null, rows.map(r => h("tr", null, cols.map(c => {
        const v = c[1](r);
        return h("td", { class: c[2] || null }, v);
      }))))));
  }

  function kv(pairs) {
    return h("table", { class: "data kv" }, h("tbody", null,
      pairs.filter(p => p).map(([k, v]) => h("tr", null, h("th", null, k), h("td", null, v)))));
  }

  function message(kind, text) {
    return h("div", { class: kind }, text);
  }

  function flash(host, kind, text) {
    host.replaceChildren(message(kind, text));
  }

  function field(label, input, hint) {
    return [h("label", null, label), h("div", null, input, hint ? h("div", { class: "hint" }, hint) : null)];
  }

  const PAGES = [
    { group: "Operations" },
    { id: "overview", title: "Server status", render: pageOverview },
    { id: "clients", title: "Connected clients", admin: true, render: pageClients },
    { id: "devices", title: "Device history", render: pageDevices },
    { id: "connect", title: "Connect a device", render: pageConnect },
    { group: "Data" },
    { id: "files", title: "Data packages", admin: true, render: pageFiles },
    { group: "Administration", admin: true },
    { id: "users", title: "User accounts", admin: true, render: pageUsers },
    { id: "groups", title: "Groups", admin: true, render: pageGroups },
    { id: "certificates", title: "Certificates", admin: true, render: pageCertificates },
    { id: "settings", title: "Configuration", admin: true, render: pageSettings },
    { id: "logs", title: "Event log", admin: true, render: pageLogs },
    { group: "Account" },
    { id: "account", title: "My account", render: pageAccount },
  ];

  function visiblePages() {
    return PAGES.filter(p => !p.admin || me.admin);
  }

  function renderLogin(note) {
    clearInterval(timer);
    const err = h("div");
    if (note) err.append(message("notice", note));
    const user = h("input", { type: "text", name: "username", autocomplete: "username", required: true });
    const pass = h("input", { type: "password", name: "password", autocomplete: "current-password", required: true });
    const form = h("form", {
      onsubmit: async e => {
        e.preventDefault();
        try {
          await api("POST", "/login", { username: user.value, password: pass.value });
          await start();
        } catch (ex) {
          flash(err, "error", ex.message);
          pass.value = "";
          pass.focus();
        }
      },
    },
      err,
      h("label", null, "User name"), user,
      h("label", null, "Password"), pass,
      h("div", null, h("button", { class: "primary", type: "submit" }, "Sign in")));
    app.replaceChildren(
      h("div", { class: "login" },
        h("div", { class: "head" }, "JTAK Server Administration"),
        h("div", { class: "crest" }, h("img", { src: "/web/logo.png", alt: "JTAK", width: 160, height: 160 })),
        form),
      h("div", { class: "footer" }, "Authorized users only. Activity on this system is logged."));
    user.focus();
  }

  function renderShell() {
    const nav = h("div", { class: "side" });
    for (const p of visiblePages()) {
      if (p.group) nav.append(h("div", { class: "group" }, p.group));
      else nav.append(h("a", { href: "#/" + p.id, "data-page": p.id }, p.title));
    }
    const main = h("div", { class: "main", id: "main" });
    app.replaceChildren(
      h("div", { class: "masthead" },
        h("div", { class: "title" }, h("img", { src: "/web/logo-96.png", alt: "", width: 34, height: 34 }),
          status ? status.name : "JTAK Server", h("small", null, "Administration Console")),
        h("div", { class: "who" }, "Signed in as ", h("b", null, me.name), me.admin ? " (administrator)" : "",
          h("a", { href: "#", onclick: logout }, "Sign out"))),
      h("div", { class: "toolbar", id: "toolbar" }, ""),
      h("div", { class: "layout" }, nav, main),
      h("div", { class: "footer" }, "JTAK Server " + (status ? status.version : "") + " | Authorized users only. Activity on this system is logged."));
    updateToolbar();
  }

  function updateToolbar() {
    const bar = document.getElementById("toolbar");
    if (!bar || !status) return;
    bar.textContent = "Host: " + status.host + "   |   Up " + fmtUptime(status.uptimeSeconds) + "   |   " +
      status.clients + " client(s) connected   |   Updated " + fmtTime(new Date().toISOString());
  }

  async function logout(e) {
    e.preventDefault();
    try { await api("POST", "/logout"); } catch (ex) { }
    me = null;
    renderLogin("You have signed out.");
  }

  async function route() {
    if (!me) return;
    const id = (location.hash.replace(/^#\//, "") || "overview").split("/")[0];
    const page = visiblePages().find(p => p.id === id) || PAGES[1];
    for (const a of document.querySelectorAll(".side a")) a.classList.toggle("active", a.dataset.page === page.id);
    const main = document.getElementById("main");
    main.replaceChildren(h("h1", null, page.title), h("div", { class: "empty" }, "Loading..."));
    document.title = page.title + " - JTAK Server";
    try {
      const body = await page.render();
      main.replaceChildren(h("h1", null, page.title), body);
    } catch (ex) {
      if (ex.message !== "signed out") main.replaceChildren(h("h1", null, page.title), message("error", ex.message));
    }
  }

  async function pageOverview() {
    status = await api("GET", "/api/status");
    updateToolbar();
    const emergencies = await api("GET", "/api/emergencies");
    const stat = (label, value) => h("div", { class: "stat" }, h("div", { class: "label" }, label), h("div", { class: "value" }, value));
    const out = h("div");
    if (emergencies.length) {
      out.append(panel("Active emergencies", table([
        ["Callsign", r => h("span", { class: "status-alert" }, r.callsign || r.uid)],
        ["Type", r => r.type, "mono"],
        ["Since", r => fmtTime(r.time)],
        ["Position", r => fmtPos(r.lat, r.lon), "mono"],
        ["", r => me.admin ? h("button", {
          class: "danger", onclick: async () => {
            if (!confirm("Stop repeating the emergency for " + (r.callsign || r.uid) + "?")) return;
            await api("DELETE", "/api/emergencies/" + encodeURIComponent(r.uid));
            route();
          },
        }, "Clear") : ""],
      ], emergencies)));
    }
    out.append(
      panel("Summary", h("div", { class: "body" }, h("div", { class: "stats" },
        stat("Clients", status.clients),
        stat("Connections", status.connections),
        stat("Messages routed", status.routed),
        stat("User accounts", status.users),
        stat("Data packages", status.files),
        stat("Memory in use", status.memoryMB + " MB")))),
      h("div", { class: "grid" },
        panel("Server", kv([
          ["Name", status.name],
          ["Version", status.version],
          ["Node ID", h("span", { class: "mono" }, status.nodeId)],
          ["Started", fmtTime(status.started)],
          ["Uptime", fmtUptime(status.uptimeSeconds)],
          ["Java", status.java],
        ])),
        panel("Listeners", kv([
          ["Streaming TLS", status.ports.tls],
          ["Streaming TCP", status.ports.tcp],
          ["UDP", status.ports.udp],
          ["HTTPS", status.ports.https],
          ["Enrollment", status.ports.enroll],
          ["HTTP", status.ports.http],
        ].map(([k, v]) => [k, v > 0 ? h("span", { class: "status-on" }, "Port " + v) : h("span", { class: "status-off" }, "Off")]))),
        panel("Certificate authority", kv([
          ["Fingerprint (SHA-256)", h("span", { class: "mono" }, status.caFingerprint)],
          ["Expires", fmtTime(status.caExpires)],
          ["Download", h("a", { href: "/api/ca.pem" }, "ca.pem")],
        ]))));
    return out;
  }

  async function pageClients() {
    const list = await api("GET", "/api/clients");
    return panel(list.length + " connection(s)", h("div", { class: "body flush" }, table([
      ["Callsign", r => r.callsign || h("i", null, "(not identified)")],
      ["User", r => r.user],
      ["Team / Role", r => [r.team, r.role].filter(Boolean).join(" / ")],
      ["Link", r => r.kind + (r.protobuf ? " (protobuf)" : "")],
      ["Address", r => r.remote, "mono"],
      ["Client", r => r.takv],
      ["Connected", r => fmtTime(r.connected)],
      ["Last seen", r => fmtAgo(r.lastSeen)],
      ["In / Out", r => r.received + " / " + r.sent + (r.dropped ? " (" + r.dropped + " dropped)" : ""), "num"],
      ["", r => h("button", {
        class: "danger", onclick: async () => {
          if (!confirm("Disconnect " + (r.callsign || r.remote) + "?")) return;
          await api("DELETE", "/api/clients/" + encodeURIComponent(r.id));
          route();
        },
      }, "Disconnect")],
    ], list, "No clients are connected.")), h("button", { onclick: route }, "Refresh"));
  }

  async function pageDevices() {
    const list = await api("GET", "/api/devices");
    return panel(list.length + " device(s) seen", h("div", { class: "body flush" }, table([
      ["Status", r => r.online ? h("span", { class: "status-on" }, "Online") : h("span", { class: "status-off" }, "Offline")],
      ["Callsign", r => r.callsign],
      ["Team", r => r.team],
      ["Client", r => r.takv],
      ["Last position", r => fmtPos(r.lat, r.lon), "mono"],
      ["Last report", r => fmtTime(r.lastSeen)],
      ["UID", r => r.uid, "mono"],
    ], list, "No devices have reported yet.")));
  }

  async function pageConnect() {
    const c = await api("GET", "/api/connect");
    const users = me.admin ? await api("GET", "/api/users") : [{ name: me.name }];
    const pick = h("select", null, users.map(u => h("option", { value: u.name, selected: u.name === me.name }, u.name)));
    const host = h("input", { type: "text", value: c.host });
    const link = kind => "/api/packages/" + kind + "?user=" + encodeURIComponent(pick.value) + "&host=" + encodeURIComponent(host.value.trim());
    const dl = (kind, label) => h("button", { type: "button", onclick: () => { location.href = link(kind); } }, label);
    return h("div", null,
      panel("Connection packages", h("div", { class: "body" },
        h("p", null, "Download a package and import it in ATAK, WinTAK or TAKX (Import Manager, then Local SD). The device connects with no further setup."),
        h("form", { class: "fields", onsubmit: e => e.preventDefault() },
          field("Server address", host, "The name or address devices use to reach this server."),
          field("For user", pick),
          h("div", { class: "actions" },
            dl("cert", "Package with certificate"), " ",
            dl("enroll", "Enrollment package"), " ",
            dl("tcp", "Unencrypted TCP package"))))),
      panel("Manual settings", kv([
        ["Server", c.host],
        ["Streaming (TLS)", c.host + ":" + c.tlsPort + ":ssl"],
        ["Enrollment port", c.enrollPort],
        ["iTAK server string", h("span", { class: "mono" }, c.itakTls)],
        ["ATAK enrollment link", h("span", { class: "mono" }, c.atakEnroll)],
        ["CA fingerprint", h("span", { class: "mono" }, c.caFingerprint)],
      ])));
  }

  async function pageFiles() {
    const list = await api("GET", "/api/files");
    list.sort((a, b) => String(b.submissionTime).localeCompare(String(a.submissionTime)));
    return panel(list.length + " file(s)", h("div", { class: "body flush" }, table([
      ["Name", r => h("a", { href: "/Marti/sync/content?hash=" + encodeURIComponent(r.hash) }, r.name || r.uid)],
      ["Size", r => fmtSize(r.size), "num"],
      ["Type", r => r.mimeType],
      ["Tool", r => r.tool],
      ["Submitted by", r => r.submitter],
      ["Submitted", r => fmtTime(r.submissionTime)],
      ["Groups", r => (r.groups || []).join(", ")],
      ["", r => h("button", {
        class: "danger", onclick: async () => {
          if (!confirm("Delete " + (r.name || r.uid) + "?")) return;
          await api("DELETE", "/api/files/" + encodeURIComponent(r.uid));
          route();
        },
      }, "Delete")],
    ], list, "No data packages have been uploaded.")));
  }

  async function pageUsers() {
    const [list, groups] = await Promise.all([api("GET", "/api/users"), api("GET", "/api/groups")]);
    const note = h("div");
    const name = h("input", { type: "text", autocomplete: "off" });
    const pw = h("input", { type: "password", autocomplete: "new-password" });
    const admin = h("input", { type: "checkbox" });
    const grp = h("input", { type: "text", placeholder: groups.map(g => g.name).slice(0, 3).join(", ") });
    const save = async e => {
      e.preventDefault();
      try {
        const groupsList = grp.value.split(",").map(s => s.trim()).filter(Boolean);
        await api("POST", "/api/users", { name: name.value.trim(), password: pw.value, admin: admin.checked, groups: groupsList });
        route();
      } catch (ex) {
        flash(note, "error", ex.message);
      }
    };
    const edit = u => {
      name.value = u.name;
      pw.value = "";
      admin.checked = u.admin;
      grp.value = u.inGroups.join(", ");
      flash(note, "notice", "Editing " + u.name + ". Leave the password empty to keep it.");
      name.focus();
    };
    return h("div", null,
      panel(list.length + " account(s)", h("div", { class: "body flush" }, table([
        ["User name", r => r.name],
        ["Role", r => r.admin ? "Administrator" : "User"],
        ["Groups (in)", r => r.inGroups.join(", ")],
        ["Groups (out)", r => r.outGroups.join(", ")],
        ["State", r => r.disabled ? h("span", { class: "status-alert" }, "Disabled") : h("span", { class: "status-on" }, "Active")],
        ["Created", r => fmtTime(r.created)],
        ["", r => [
          h("button", { onclick: () => edit(r) }, "Edit"), " ",
          h("button", {
            onclick: async () => {
              await api("POST", "/api/users/" + encodeURIComponent(r.name) + "/disabled", { disabled: !r.disabled });
              route();
            },
          }, r.disabled ? "Enable" : "Disable"), " ",
          r.name === me.name ? "" : h("button", {
            class: "danger", onclick: async () => {
              if (!confirm("Delete the account " + r.name + "?")) return;
              await api("DELETE", "/api/users/" + encodeURIComponent(r.name));
              route();
            },
          }, "Delete")]],
      ], list)), h("a", { class: "button", href: "/api/users/export" }, "Export UserAuthenticationFile.xml")),
      panel("Add or update an account", h("div", { class: "body" }, note,
        h("form", { class: "fields", onsubmit: save },
          field("User name", name),
          field("Password", pw, "At least 8 characters."),
          field("Groups", grp, "Comma separated. Empty uses the default groups."),
          field("Administrator", admin),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save account"))))));
  }

  async function pageGroups() {
    const list = await api("GET", "/api/groups");
    const note = h("div");
    const name = h("input", { type: "text" });
    const desc = h("input", { type: "text" });
    return h("div", null,
      panel(list.length + " group(s)", h("div", { class: "body flush" }, table([
        ["Group", r => r.name],
        ["Description", r => r.description],
        ["Members", r => r.members, "num"],
        ["", r => h("button", {
          class: "danger", onclick: async () => {
            if (!confirm("Delete the group " + r.name + "?")) return;
            try {
              await api("DELETE", "/api/groups/" + encodeURIComponent(r.name));
              route();
            } catch (ex) {
              flash(note, "error", ex.message);
            }
          },
        }, "Delete")],
      ], list))),
      panel("Add a group", h("div", { class: "body" }, note,
        h("form", {
          class: "fields", onsubmit: async e => {
            e.preventDefault();
            try {
              await api("POST", "/api/groups", { name: name.value.trim(), description: desc.value });
              route();
            } catch (ex) {
              flash(note, "error", ex.message);
            }
          },
        },
          field("Name", name),
          field("Description", desc),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Add group"))))));
  }

  async function pageCertificates() {
    const list = await api("GET", "/api/certificates");
    list.sort((a, b) => String(b.issued).localeCompare(String(a.issued)));
    return panel(list.length + " certificate(s) issued", h("div", { class: "body flush" }, table([
      ["User", r => r.user],
      ["Serial", r => r.serial, "mono"],
      ["Issued", r => fmtTime(r.issued)],
      ["Expires", r => fmtTime(r.expires)],
      ["Issued by", r => r.how],
      ["State", r => r.revoked ? h("span", { class: "status-alert" }, "Revoked") : h("span", { class: "status-on" }, "Valid")],
      ["", r => r.revoked ? "" : h("button", {
        class: "danger", onclick: async () => {
          if (!confirm("Revoke certificate " + r.serial + " for " + r.user + "? Its device is disconnected.")) return;
          await api("POST", "/api/certificates/" + encodeURIComponent(r.serial) + "/revoke");
          route();
        },
      }, "Revoke")],
    ], list, "No certificates have been issued.")));
  }

  async function pageSettings() {
    const cfg = await api("GET", "/api/config");
    const note = h("div");
    const text = h("input", { type: "text" });
    const num = v => h("input", { type: "number", value: v, min: 0, max: 65535 });
    const f = {
      name: Object.assign(text.cloneNode(), { value: cfg.name }),
      address: Object.assign(text.cloneNode(), { value: cfg.address }),
      tls: num(cfg.ports.tls), tcp: num(cfg.ports.tcp), udp: num(cfg.ports.udp),
      https: num(cfg.ports.https), enroll: num(cfg.ports.enroll), http: num(cfg.ports.http),
      anon: h("input", { type: "checkbox", checked: cfg.auth.allowAnonymous }),
      groups: Object.assign(text.cloneNode(), { value: cfg.auth.defaultGroups.join(", ") }),
      protobuf: h("input", { type: "checkbox", checked: cfg.protobuf }),
      latest: h("input", { type: "checkbox", checked: cfg.sendLatestSa }),
      historyDays: num(cfg.retention.historyDays), fileDays: num(cfg.retention.fileDays),
    };
    const raw = h("textarea", { rows: 18 });
    raw.value = JSON.stringify(cfg, null, 2);
    const submit = async body => {
      try {
        await api("PUT", "/api/config", body);
        flash(note, "ok", "Settings saved. Restart the service for port changes to take effect.");
      } catch (ex) {
        flash(note, "error", ex.message);
      }
    };
    return h("div", null, note,
      panel("General", h("div", { class: "body" },
        h("form", {
          class: "fields", onsubmit: e => {
            e.preventDefault();
            const c = JSON.parse(JSON.stringify(cfg));
            c.name = f.name.value.trim();
            c.address = f.address.value.trim();
            for (const k of ["tls", "tcp", "udp", "https", "enroll", "http"]) c.ports[k] = Number(f[k].value);
            c.auth.allowAnonymous = f.anon.checked;
            c.auth.defaultGroups = f.groups.value.split(",").map(s => s.trim()).filter(Boolean);
            c.protobuf = f.protobuf.checked;
            c.sendLatestSa = f.latest.checked;
            c.retention.historyDays = Number(f.historyDays.value);
            c.retention.fileDays = Number(f.fileDays.value);
            submit(c);
          },
        },
          field("Server name", f.name),
          field("Public address", f.address, "Host name or IP address put in certificates and packages. Empty detects it."),
          field("Streaming TLS port", f.tls),
          field("Streaming TCP port", f.tcp, "0 turns the listener off."),
          field("UDP port", f.udp),
          field("HTTPS port", f.https),
          field("Enrollment port", f.enroll),
          field("HTTP port", f.http),
          field("Default groups", f.groups),
          field("Anonymous access", f.anon, "Lets unsigned clients on plain TCP and HTTP in."),
          field("TAK protocol (protobuf)", f.protobuf),
          field("Send latest positions", f.latest, "New clients receive the last known position of everyone."),
          field("Keep history (days)", f.historyDays),
          field("Keep files (days)", f.fileDays, "0 keeps files until deleted."),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save settings"))))),
      panel("All settings (config.json)", h("div", { class: "body" },
        h("p", { class: "hint" }, "Passwords are not shown and are kept when left out."),
        raw,
        h("p", null, h("button", {
          onclick: () => {
            let c;
            try { c = JSON.parse(raw.value); } catch (ex) { flash(note, "error", "The settings are not valid JSON: " + ex.message); return; }
            submit(c);
          },
        }, "Save all settings")))));
  }

  async function pageLogs() {
    const pre = h("pre", { class: "log" });
    let last = 0;
    const load = async () => {
      const lines = await api("GET", "/api/logs?after=" + last);
      const atEnd = pre.scrollTop + pre.clientHeight >= pre.scrollHeight - 4;
      for (const l of lines) {
        last = l.seq;
        pre.append(h("span", { class: l.level }, fmtTime(l.time) + "  " + l.level.padEnd(7) + " " + l.source.padEnd(14) + " " + l.message + "\n"));
      }
      if (atEnd) pre.scrollTop = pre.scrollHeight;
    };
    await load();
    const poll = setInterval(() => {
      if (!document.body.contains(pre)) { clearInterval(poll); return; }
      load().catch(() => clearInterval(poll));
    }, 3000);
    return panel("Recent server events", h("div", { class: "body flush" }, pre));
  }

  async function pageAccount() {
    const info = await api("GET", "/api/me");
    const note = h("div");
    const cur = h("input", { type: "password", autocomplete: "current-password" });
    const nw = h("input", { type: "password", autocomplete: "new-password" });
    const again = h("input", { type: "password", autocomplete: "new-password" });
    return h("div", null,
      panel("Account", kv([
        ["User name", info.name],
        ["Role", info.admin ? "Administrator" : "User"],
        ["Signed in with", info.via],
        ["Groups (in)", info.inGroups.join(", ")],
        ["Groups (out)", info.outGroups.join(", ")],
      ])),
      panel("Change password", h("div", { class: "body" }, note,
        h("form", {
          class: "fields", onsubmit: async e => {
            e.preventDefault();
            if (nw.value !== again.value) { flash(note, "error", "The new passwords do not match."); return; }
            try {
              await api("POST", "/api/me/password", { current: cur.value, password: nw.value });
              flash(note, "ok", "Password changed.");
              cur.value = nw.value = again.value = "";
            } catch (ex) {
              flash(note, "error", ex.message);
            }
          },
        },
          field("Current password", cur),
          field("New password", nw, "At least 8 characters."),
          field("New password again", again),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Change password"))))));
  }

  async function start() {
    try {
      me = await api("GET", "/api/me");
    } catch (ex) {
      if (ex.message !== "signed out") renderLogin();
      return;
    }
    try { status = await api("GET", "/api/status"); } catch (ex) { status = null; }
    renderShell();
    route();
    clearInterval(timer);
    timer = setInterval(async () => {
      try { status = await api("GET", "/api/status"); updateToolbar(); } catch (ex) { }
    }, 15000);
  }

  window.addEventListener("hashchange", route);
  start();
})();
