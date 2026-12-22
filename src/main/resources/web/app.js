"use strict";

(() => {
  const app = document.getElementById("app");
  const THEME_KEY = "jtak-theme";
  // Set once a blocked save has been reported, so the warning shows only once.
  let storageWarned = false;

  const SECONDS_PER_HOUR = 3600;
  const SECONDS_PER_DAY = 86400;
  const MS_PER_DAY = SECONDS_PER_DAY * 1000;
  const BYTES_PER_KB = 1024;
  const BYTES_PER_MB = 1024 * 1024;
  const MAX_LATITUDE_DEGREES = 90;
  const KMH_PER_METER_PER_SECOND = 3.6;

  // Ports the server uses when the matching setting is empty.
  const DEFAULT_PORT = {
    federationV1: 9000,
    federationV2: 9001,
    federationToken: 9002,
    callRelay: 3478,
    voice: 64738,
    acmeChallenge: 80,
  };
  const DEFAULT_VOICE_USERS = 200;
  const DEFAULT_TOKEN_DAYS = 30;

  // Percent used that turns a meter amber or red, and the temperature that counts as hot.
  const METER_MID_PERCENT = 70;
  const METER_HIGH_PERCENT = 90;
  const HOT_CELSIUS = 85;

  // How often live panels reload, in milliseconds.
  const LIVE_REFRESH_MS = 3000;
  const PAGE_REFRESH_MS = 5000;
  const LOG_REFRESH_MS = 4000;

  // Waiting for a restarted server, checked every RESTART_POLL_MS up to RESTART_POLL_TRIES times.
  const RESTART_POLL_MS = 2000;
  const RESTART_POLL_TRIES = 300;

  // Calls reconnect with growing delays up to this, ring for this long, and beep on this beat.
  const CALL_RECONNECT_MAX_MS = 30000;
  const CALL_RING_MS = 45000;
  const CALL_BEEP_EVERY_MS = 1500;
  const CALL_BEEP_SECONDS = 0.4;
  const NOTICE_MS = 5000;

  // Icon sizes in pixels.
  const ICON_SIZE_PX = { toolbar: 26, nav: 44 };

  // Widths of the level and source columns in a copied log, in characters.
  const LOG_COLUMN_CHARS = { level: 7, source: 14 };
  const CALL_ID_BYTES = 12;
  const STREET_ZOOM = 13;
  const SCROLL_SLACK_PX = 20;

  // Live video keeps this many seconds buffered, and jumps ahead when it falls too far behind.
  const VIDEO_BUFFER_SECONDS = 30;
  const VIDEO_BUFFER_KEEP_SECONDS = 10;
  const VIDEO_MAX_LAG_SECONDS = 3;
  const VIDEO_CATCH_UP_SECONDS = 0.5;

  // Charts leave room above the peak, draw grid lines on half pixels to keep them sharp, and label the peak here.
  const CHART_HEADROOM = 1.15;
  const HALF_PIXEL_PX = 0.5;
  const CHART_LABEL_PX = { x: 6, y: 13 };

  // Reads a saved setting, or the fallback when nothing is saved or the browser blocks storage.
  function stored(key, fallback) {
    try {
      const v = localStorage.getItem(key);
      return v === null ? fallback : v;
    } catch (ex) {
      return fallback;
    }
  }

  // Saves a setting; when the browser blocks storage the choice lasts only until the page reloads.
  function store(key, value) {
    try {
      localStorage.setItem(key, value);
    } catch (ex) {
      if (!storageWarned)
        console.warn("This browser blocks saved settings, so choices last until the page reloads.", ex);
      storageWarned = true;
    }
  }

  function theme() {
    return stored(THEME_KEY, "dark") === "light" ? "light" : "dark";
  }

  function applyTheme(t) {
    document.documentElement.dataset.theme = t;
    for (const b of document.querySelectorAll(".themetoggle")) {
      b.setAttribute("aria-label", t === "dark" ? "Switch to light mode" : "Switch to dark mode");
      b.title = b.getAttribute("aria-label");
      b.setAttribute("aria-pressed", String(t === "dark"));
    }
    window.dispatchEvent(new Event("jtak-theme"));
  }

  function themeToggle() {
    const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
    svg.setAttribute("viewBox", "0 0 24 24");
    svg.setAttribute("width", "22");
    svg.setAttribute("height", "22");
    svg.setAttribute("aria-hidden", "true");
    svg.innerHTML =
      '<path class="moon" d="M20.5 14.6A8.5 8.5 0 0 1 9.4 3.5a8.5 8.5 0 1 0 11.1 11.1z"/>' +
      '<g class="sun"><circle cx="12" cy="12" r="4.2"/><path d="M12 1.8v2.6M12 19.6v2.6M1.8 12h2.6M19.6 12h2.6M4.8 4.8l1.8 1.8M17.4 17.4l1.8 1.8M4.8 19.2l1.8-1.8M17.4 6.6l1.8-1.8"/></g>';
    const b = h(
      "button",
      {
        type: "button",
        class: "themetoggle",
        onclick: () => {
          const next = theme() === "dark" ? "light" : "dark";
          store(THEME_KEY, next);
          applyTheme(next);
        },
      },
      svg,
    );
    return b;
  }

  document.documentElement.dataset.theme = theme();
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

  const PUBLIC_API = [
    "/login",
    "/api/login/verify",
    "/api/password/forgot",
    "/api/password/reset",
    "/api/register",
    "/api/register/verify",
    "/api/auth/options",
  ];

  async function api(method, path, body) {
    const opt = { method, credentials: "same-origin", headers: {} };
    if (body !== undefined) {
      opt.headers["Content-Type"] = "application/json";
      opt.body = JSON.stringify(body);
    }
    const r = await fetch(path, opt);
    if (r.status === 401 && !PUBLIC_API.includes(path)) {
      const wasSignedIn = me !== null;
      me = null;
      stopCalls();
      renderLogin(wasSignedIn ? "Your session has ended. Log in again." : null);
      throw new Error("signed out");
    }
    const text = await r.text();
    let data = text;
    if ((r.headers.get("Content-Type") || "").includes("json") && text) data = JSON.parse(text);
    if (!r.ok)
      throw new Error(
        typeof data === "string" && data
          ? data
          : (data && (data.error || (data.type === "error" && data.data))) || "request failed (" + r.status + ")",
      );
    return data;
  }

  function fmtTime(s) {
    if (!s) return "";
    const d = new Date(s);
    if (isNaN(d)) return s;
    const p = (n) => String(n).padStart(2, "0");
    return (
      d.getFullYear() +
      "-" +
      p(d.getMonth() + 1) +
      "-" +
      p(d.getDate()) +
      " " +
      p(d.getHours()) +
      ":" +
      p(d.getMinutes()) +
      ":" +
      p(d.getSeconds())
    );
  }

  function fmtAgo(s) {
    const sec = Math.max(0, Math.round((Date.now() - new Date(s).getTime()) / 1000));
    if (sec < 60) return sec + " s ago";
    if (sec < 3600) return Math.round(sec / 60) + " min ago";
    if (sec < SECONDS_PER_DAY) return Math.round(sec / SECONDS_PER_HOUR) + " h ago";
    return Math.round(sec / SECONDS_PER_DAY) + " d ago";
  }

  function fmtUptime(sec) {
    const d = Math.floor(sec / SECONDS_PER_DAY),
      hr = Math.floor((sec % SECONDS_PER_DAY) / SECONDS_PER_HOUR),
      m = Math.floor((sec % 3600) / 60);
    return (d ? d + "d " : "") + hr + "h " + m + "m";
  }

  function fmtSize(n) {
    if (n < 1024) return n + " B";
    if (n < BYTES_PER_MB) return (n / BYTES_PER_KB).toFixed(1) + " KB";
    return (n / BYTES_PER_MB).toFixed(1) + " MB";
  }

  function fmtPos(lat, lon) {
    if (lat === undefined || Math.abs(lat) > MAX_LATITUDE_DEGREES || (lat === 0 && lon === 0)) return "";
    return lat.toFixed(5) + ", " + lon.toFixed(5);
  }

  function panel(title, body, tools) {
    return h(
      "div",
      { class: "panel" },
      h("div", { class: "head" }, h("span", null, title), tools ? h("span", null, tools) : null),
      body,
    );
  }

  function table(cols, rows, emptyText) {
    if (!rows.length) return h("div", { class: "empty" }, emptyText || "No records.");
    return h(
      "div",
      { class: "scroll" },
      h(
        "table",
        { class: "data" },
        h(
          "thead",
          null,
          h(
            "tr",
            null,
            cols.map((c) => h("th", null, c[0])),
          ),
        ),
        h(
          "tbody",
          null,
          rows.map((r) =>
            h(
              "tr",
              null,
              cols.map((c) => {
                const v = c[1](r);
                return h("td", { class: c[2] || null }, v);
              }),
            ),
          ),
        ),
      ),
    );
  }

  function kv(pairs) {
    return h(
      "table",
      { class: "data kv" },
      h(
        "tbody",
        null,
        pairs.filter((p) => p).map(([k, v]) => h("tr", null, h("th", null, k), h("td", null, v))),
      ),
    );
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
    { id: "map", title: "Situation map", icon: "map", render: pageMap },
    { id: "overview", title: "Server status", icon: "status", render: pageServerStatus },
    { id: "clients", title: "Connected clients", icon: "clients", admin: true, render: pageClients },
    { id: "devices", title: "Device history", icon: "devices", render: pageDevices },
    { id: "chat", title: "Chat", icon: "chat", render: pageChat },
    { id: "calls", title: "Calls", icon: "phone", render: pageCalls },
    { id: "voice", title: "Voice", icon: "headset", render: pageVoice },
    { id: "video", title: "Live video", icon: "video", render: pageVideo },
    { id: "videofeeds", title: "Video feeds", icon: "video", render: pageVideoFeeds },
    { id: "emergency", title: "Emergency alerts", icon: "emergency", render: pageEmergency },
    { id: "connect", title: "Connect a device", icon: "connect", render: pageConnect },
    { id: "missions", title: "Missions", icon: "missions", render: pageMissions },
    { id: "checklists", title: "Checklists", icon: "checklists", render: pageChecklists },
    { id: "reports", title: "Incident reports", icon: "reports", render: pageReports },
    { id: "files", title: "Data packages", icon: "packages", admin: true, render: pageDataPackages },
    { id: "annotate", title: "Image annotation", icon: "annotate", render: pageAnnotate },
    { id: "maplayers", title: "Map layers", icon: "layers", admin: true, render: pageMapLayers },
    { id: "search", title: "Message search", icon: "search", render: pageSearch },
    { id: "users", title: "User accounts", icon: "users", admin: true, render: pageUsers },
    { id: "groups", title: "Groups", icon: "groups", admin: true, render: pageGroups },
    { id: "certificates", title: "Certificates", icon: "certificates", admin: true, render: pageCertificates },
    { id: "security", title: "Security and LDAP", icon: "security", admin: true, render: pageSecurity },
    { id: "remote", title: "Remote access", icon: "remote", admin: true, render: pageRemote },
    { id: "federation", title: "Federation", icon: "federation", admin: true, render: pageFederation },
    { id: "profiles", title: "Device profiles", icon: "profiles", admin: true, render: pageProfiles },
    { id: "feeds", title: "Data feeds and inputs", icon: "feeds", admin: true, render: pageFeeds },
    { id: "plugins", title: "Server plugins", icon: "plugins", admin: true, render: pagePlugins },
    { id: "atakplugins", title: "ATAK plugins", icon: "apps", admin: true, render: pageAtakPlugins },
    { id: "settings", title: "Settings", icon: "configuration", admin: true, render: pageSettings },
    { id: "retention", title: "Data retention", icon: "retention", admin: true, render: pageRetention },
    { id: "backup", title: "Backup", icon: "backup", admin: true, render: pageBackup },
    { id: "performance", title: "Performance", icon: "performance", admin: true, render: pagePerformance },
    { id: "logs", title: "Event log", icon: "logs", admin: true, render: pageLogs },
    { id: "database", title: "Database", icon: "database", admin: true, render: pageDatabase },
    { id: "injectors", title: "Injectors", icon: "inject", admin: true, render: pageInjectors },
    { id: "vbm", title: "VBM settings", icon: "banner", admin: true, render: pageVbm },
    { id: "issuedtokens", title: "Issued tokens", icon: "tokens", admin: true, render: pageIssuedTokens },
    { id: "account", title: "My account", icon: "profile", render: pageAccount },
    { id: "tokens", title: "API tokens", icon: "tokens", render: pageTokens },
    { id: "help", title: "Help", icon: "help", render: pageHelp },
  ];

  let pluginPages = [];

  function visiblePages() {
    const extra = pluginPages.map((p) => ({
      id: "plugin-" + p.name,
      title: p.page,
      icon: "plugins",
      render: () => pagePluginView(p),
    }));
    return PAGES.filter((p) => !p.admin || me.admin).concat(extra);
  }

  function pagePluginView(p) {
    return h(
      "div",
      { class: "pluginview" },
      h("iframe", { src: p.url, title: p.page, class: "pluginframe" }),
      h(
        "div",
        { class: "actions" },
        h("a", { class: "button", href: p.url, target: "_blank", rel: "noopener" }, "Open in a new tab"),
      ),
    );
  }

  function loginFrame(...content) {
    clearInterval(timer);
    document.body.classList.remove("menu-docked", "page-full");
    app.replaceChildren(
      h("div", { class: "loginbar" }, themeToggle()),
      h(
        "div",
        { class: "login" },
        h("div", { class: "head" }, "JTAK Server Administration"),
        h("div", { class: "crest" }, h("img", { src: "/web/logo.png", alt: "JTAK", width: 160, height: 160 })),
        ...content,
      ),
      h("div", { class: "footer" }, "Authorized users only. Activity on this system is logged."),
    );
    applyTheme(theme());
  }

  function loginLink(text, hash) {
    return h("a", { href: hash }, text);
  }

  function renderLogin(note) {
    const err = h("div");
    if (note) err.append(message("notice", note));
    const user = h("input", { type: "text", name: "username", autocomplete: "username", required: true });
    const pass = h("input", { type: "password", name: "password", autocomplete: "current-password", required: true });
    const links = h("div", { class: "loginlinks" });
    const form = h(
      "form",
      {
        onsubmit: async (e) => {
          e.preventDefault();
          try {
            const r = await api("POST", "/login", { username: user.value, password: pass.value });
            if (r && r.challenge) {
              renderSecondStep(r);
              return;
            }
            await start();
          } catch (ex) {
            flash(err, "error", ex.message);
            pass.value = "";
            pass.focus();
          }
        },
      },
      err,
      h("label", null, "User name"),
      user,
      h("label", null, "Password"),
      pass,
      h("div", { class: "login-submit" }, h("button", { class: "primary", type: "submit" }, "Log in")),
      links,
    );
    loginFrame(form);
    user.focus();
    api("GET", "/api/auth/options")
      .then((o) => {
        if (o.passwordReset) links.append(loginLink("Forgot your password?", "#/forgot"));
        if (o.registration) links.append(loginLink("Create an account", "#/register"));
        if (o.external)
          form.insertBefore(
            h(
              "div",
              { class: "external-login" },
              h(
                "a",
                { class: "button", href: "/login/auth?next=" + encodeURIComponent("/" + location.hash) },
                "Log in with " + o.external,
              ),
            ),
            links,
          );
      })
      .catch(() => {});
  }

  function renderSecondStep(r) {
    const err = h("div");
    const code = h("input", {
      type: "text",
      inputmode: "numeric",
      autocomplete: "one-time-code",
      required: true,
      maxlength: 11,
    });
    const how =
      r.twoFactor === "email"
        ? "Enter the 6-digit code we emailed you."
        : "Enter the 6-digit code from your authenticator app.";
    loginFrame(
      h(
        "form",
        {
          onsubmit: async (e) => {
            e.preventDefault();
            try {
              await api("POST", "/api/login/verify", { challenge: r.challenge, code: code.value });
              await start();
            } catch (ex) {
              flash(err, "error", ex.message);
              code.value = "";
              code.focus();
            }
          },
        },
        err,
        h("p", null, how),
        h("label", null, "Code"),
        code,
        h("p", { class: "hint" }, "Lost your device? Enter one of your recovery codes instead."),
        h("div", { class: "login-submit" }, h("button", { class: "primary", type: "submit" }, "Verify")),
        h("div", { class: "loginlinks" }, loginLink("Start over", "#/")),
      ),
    );
    code.focus();
  }

  function renderForgot() {
    const err = h("div");
    const login = h("input", { type: "text", autocomplete: "username", required: true });
    loginFrame(
      h(
        "form",
        {
          onsubmit: async (e) => {
            e.preventDefault();
            try {
              const r = await api("POST", "/api/password/forgot", { login: login.value.trim() });
              flash(err, "ok", r.message);
            } catch (ex) {
              flash(err, "error", ex.message);
            }
          },
        },
        err,
        h("label", null, "User name or email address"),
        login,
        h("div", { class: "login-submit" }, h("button", { class: "primary", type: "submit" }, "Send a reset link")),
        h("div", { class: "loginlinks" }, loginLink("Back to log in", "#/")),
      ),
    );
    login.focus();
  }

  function renderReset(token) {
    const err = h("div");
    const pw = h("input", { type: "password", autocomplete: "new-password", required: true, minlength: 8 });
    const again = h("input", { type: "password", autocomplete: "new-password", required: true });
    loginFrame(
      h(
        "form",
        {
          onsubmit: async (e) => {
            e.preventDefault();
            if (pw.value !== again.value) {
              flash(err, "error", "The passwords do not match.");
              return;
            }
            try {
              await api("POST", "/api/password/reset", { token, password: pw.value });
              history.replaceState(null, "", "#/");
              renderLogin("Your password was changed. Log in with the new one.");
            } catch (ex) {
              flash(err, "error", ex.message);
            }
          },
        },
        err,
        h("label", null, "New password"),
        pw,
        h("label", null, "New password again"),
        again,
        h("div", { class: "login-submit" }, h("button", { class: "primary", type: "submit" }, "Change password")),
        h("div", { class: "loginlinks" }, loginLink("Back to log in", "#/")),
      ),
    );
    pw.focus();
  }

  function renderRegister() {
    const err = h("div");
    const user = h("input", {
      type: "text",
      autocomplete: "username",
      required: true,
      pattern: "[A-Za-z0-9._@\\-]{1,64}",
    });
    const email = h("input", { type: "email", autocomplete: "email", required: true });
    const pw = h("input", { type: "password", autocomplete: "new-password", required: true, minlength: 8 });
    const token = h("input", { type: "text", autocomplete: "off" });
    loginFrame(
      h(
        "form",
        {
          onsubmit: async (e) => {
            e.preventDefault();
            try {
              const r = await api("POST", "/api/register", {
                username: user.value.trim(),
                email: email.value.trim(),
                password: pw.value,
                token: token.value.trim(),
              });
              flash(err, "ok", r.message);
            } catch (ex) {
              flash(err, "error", ex.message);
            }
          },
        },
        err,
        h("label", null, "User name"),
        user,
        h("label", null, "Email address"),
        email,
        h("label", null, "Password"),
        pw,
        h("label", null, "Invitation code (if you have one)"),
        token,
        h("div", { class: "login-submit" }, h("button", { class: "primary", type: "submit" }, "Create account")),
        h("div", { class: "loginlinks" }, loginLink("Back to log in", "#/")),
      ),
    );
    user.focus();
  }

  async function renderVerify(token) {
    loginFrame(h("div", { class: "empty" }, "Confirming..."));
    let note;
    try {
      note = (await api("POST", "/api/register/verify", { token })).message;
    } catch (ex) {
      note = ex.message;
    }
    history.replaceState(null, "", "#/");
    renderLogin(note);
  }

  /** Shows a screen that works without signing in, returning true when the address asked for one. */
  function publicScreen() {
    const [id, arg] = location.hash.replace(/^#\//, "").split("/");
    if (id === "reset" && arg) {
      renderReset(arg);
      return true;
    }
    if (id === "verify" && arg) {
      renderVerify(arg);
      return true;
    }
    if (me) return false;
    if (id === "forgot") {
      renderForgot();
      return true;
    }
    if (id === "register") {
      renderRegister();
      return true;
    }
    return false;
  }

  function renderShell() {
    const nav = h("nav", { class: "navmenu", id: "navmenu", hidden: true, "aria-label": "Tools" });
    const viewButton = h("button", { type: "button", class: "menuaction" });
    const setView = (v) => {
      nav.classList.toggle("view-grid", v === "grid");
      nav.classList.toggle("view-list", v === "list");
      const next = v === "grid" ? "list" : "grid";
      viewButton.dataset.view = next;
      viewButton.title = next === "list" ? "List" : "Grid";
      viewButton.setAttribute("aria-label", next === "list" ? "Show tools as a list" : "Show tools as a grid");
      viewButton.replaceChildren(Icon(next === "list" ? "viewlist" : "viewgrid", ICON_SIZE_PX.toolbar));
      store("jtak-menu-view", v);
    };
    viewButton.addEventListener("click", (e) => {
      e.stopPropagation();
      setView(viewButton.dataset.view);
    });
    const closeButton = h(
      "button",
      { type: "button", class: "menuaction", title: "Close", "aria-label": "Close tools" },
      Icon("close", ICON_SIZE_PX.toolbar),
    );
    nav.append(
      h(
        "div",
        { class: "menuhead" },
        h("b", null, "Tools"),
        h("div", { class: "menuactions" }, viewButton, closeButton),
      ),
    );
    const items = h("div", { class: "items" });
    for (const p of visiblePages()) {
      items.append(
        h(
          "a",
          { href: "#/" + p.id, "data-page": p.id, title: p.title },
          Icon(p.icon, ICON_SIZE_PX.nav),
          h("span", null, p.title),
        ),
      );
    }
    items.append(
      h(
        "a",
        { class: "signout", href: "#", onclick: logout, title: "Sign out" },
        Icon("signout", ICON_SIZE_PX.nav),
        h("span", null, "Sign out"),
      ),
    );
    nav.append(
      items,
      h("div", { class: "who" }, "Signed in as ", h("b", null, me.name), me.admin ? " (administrator)" : ""),
    );
    const saved = stored("jtak-menu-view", "grid");
    setView(saved === "list" ? "list" : "grid");
    const main = h("div", { class: "main", id: "main" });
    const toggle = h(
      "button",
      {
        type: "button",
        class: "navtoggle",
        "aria-label": "Menu",
        "aria-expanded": "false",
        "aria-controls": "navmenu",
      },
      h("span"),
      h("span"),
      h("span"),
    );
    const wide = window.matchMedia("(min-width: 1100px)");
    const setOpen = (open) => {
      nav.hidden = !open;
      toggle.setAttribute("aria-expanded", String(open));
      document.body.classList.toggle("menu-docked", open && wide.matches);
      store("jtak-menu-open", open ? "1" : "0");
      window.dispatchEvent(new Event("resize"));
    };
    const close = () => setOpen(false);
    toggle.addEventListener("click", (e) => {
      e.stopPropagation();
      setOpen(nav.hidden);
    });
    closeButton.addEventListener("click", (e) => {
      e.stopPropagation();
      close();
    });
    nav.addEventListener("click", (e) => {
      if (e.target.closest("a") && !wide.matches) close();
    });
    document.addEventListener("click", (e) => {
      if (!nav.hidden && !wide.matches && !nav.contains(e.target)) close();
    });
    document.addEventListener("keydown", (e) => {
      if (e.key === "Escape" && !nav.hidden) close();
    });
    wide.addEventListener("change", () => {
      document.body.classList.toggle("menu-docked", !nav.hidden && wide.matches);
      window.dispatchEvent(new Event("resize"));
    });
    app.replaceChildren(
      h(
        "div",
        { class: "navbar" },
        h(
          "a",
          { class: "brand", href: "#/overview", "aria-label": "JTAK Server" },
          h("img", { src: "/web/logo-96.png", alt: "JTAK", width: 42, height: 42 }),
        ),
        h("div", { class: "navtools" }, themeToggle(), toggle),
        nav,
      ),
      main,
      h("div", { class: "footer", id: "footer" }),
    );
    applyTheme(theme());
    const wasOpen = stored("jtak-menu-open", "0") === "1";
    setOpen(wasOpen && wide.matches);
    updateToolbar();
  }

  function updateToolbar() {
    const foot = document.getElementById("footer");
    if (!foot || !status) return;
    foot.replaceChildren(
      h("div", null, "JTAK Server " + status.version),
      h("div", { class: "node" }, "Node ID: " + status.nodeId),
    );
  }

  async function logout(e) {
    e.preventDefault();
    try {
      await api("POST", "/logout");
    } catch (ex) {
      // Signing out still clears this page when the server cannot be reached.
    }
    stopCalls();
    me = null;
    renderLogin("You have signed out.");
  }

  async function route() {
    if (!me) return;
    const id = (location.hash.replace(/^#\//, "") || "overview").split("/")[0];
    const page = visiblePages().find((p) => p.id === id) || PAGES.find((p) => p.id === "overview");
    for (const a of document.querySelectorAll(".navmenu a[data-page]"))
      a.classList.toggle("active", a.dataset.page === page.id);
    const main = document.getElementById("main");
    const title = () => h("h1", null, page.title);
    document.body.classList.toggle("page-full", page.id === "map");
    main.replaceChildren(title(), h("div", { class: "empty" }, "Loading..."));
    document.title = page.title + " - JTAK Server";
    try {
      const body = await page.render();
      main.replaceChildren(title(), body);
    } catch (ex) {
      if (ex.message !== "signed out") main.replaceChildren(title(), message("error", ex.message));
    }
  }

  async function pageServerStatus() {
    status = await api("GET", "/api/status");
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
                  me.admin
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
            stat("Clients", status.clients),
            stat("Connections", status.connections),
            stat("Messages routed", status.routed),
            stat("User accounts", status.users),
            stat("Data packages", status.files),
            stat("Memory in use", status.memoryMB + " MB"),
          ),
        ),
      ),
      h(
        "div",
        { class: "grid" },
        panel(
          "Server",
          kv([
            ["Name", status.name],
            ["Version", status.version],
            ["Node ID", h("span", { class: "mono" }, status.nodeId)],
            ["Started", fmtTime(status.started)],
            ["Uptime", fmtUptime(status.uptimeSeconds)],
            ["Java", status.java],
          ]),
        ),
        panel(
          "Listeners",
          kv(
            [
              ["Streaming TLS", status.ports.tls],
              ["Streaming TCP", status.ports.tcp],
              ["UDP", status.ports.udp],
              ["HTTPS", status.ports.https],
              ["Enrollment", status.ports.enroll],
              ["HTTP", status.ports.http],
            ].map(([k, v]) => [
              k,
              v > 0 ? h("span", { class: "status-on" }, "Port " + v) : h("span", { class: "status-off" }, "Off"),
            ]),
          ),
        ),
        panel(
          "Certificate authority",
          kv([
            ["Fingerprint (SHA-256)", h("span", { class: "mono" }, status.caFingerprint)],
            ["Expires", fmtTime(status.caExpires)],
            ["Download", h("a", { href: "/api/ca.pem" }, "ca.pem")],
          ]),
        ),
      ),
    );
    if (me.admin) out.append(await controlPanel(), await updatesPanel(), await systemPanels());
    return out;
  }

  async function runAction(note, action, args, doneText) {
    flash(note, "notice", "Working on it...");
    const r = await api("POST", "/api/control/actions", { action, args: args || {} });
    for (let i = 0; i < RESTART_POLL_TRIES; i++) {
      await new Promise((res) => setTimeout(res, RESTART_POLL_MS));
      let res;
      try {
        res = await api("GET", "/api/control/actions/" + r.id);
      } catch (ex) {
        continue;
      }
      if (res.pending || res.running) continue;
      note.replaceChildren(
        message(res.ok ? "ok" : "error", res.message || doneText || "Done."),
        res.output ? h("pre", { class: "log" }, res.output) : null,
      );
      return res;
    }
    flash(note, "notice", "Still working. Check back in a minute.");
    return null;
  }

  async function updatesPanel() {
    const u = await api("GET", "/api/update").catch(() => null);
    if (!u) return h("div");
    const note = h("div");
    const auto = h("input", { type: "checkbox", checked: !!u.settings.auto });
    const hour = h("select", null, [
      h("option", { value: -1, selected: u.settings.hour === -1 }, "Any hour"),
      ...Array.from({ length: 24 }, (_, i) =>
        h("option", { value: i, selected: i === u.settings.hour }, String(i).padStart(2, "0") + ":00"),
      ),
    ]);
    const wrap = (fn) => async () => {
      try {
        await fn();
      } catch (ex) {
        flash(note, "error", ex.message);
      }
    };
    const latest = u.latest
      ? u.url
        ? h("a", { href: u.url, target: "_blank", rel: "noopener" }, u.latest)
        : u.latest
      : u.checked
        ? "Unknown"
        : "Not checked yet";
    return panel(
      "Updates",
      h(
        "div",
        { class: "body" },
        note,
        u.blocked ? message("notice", "This server does not update itself: " + u.blocked + ".") : null,
        kv([
          ["Installed", u.current],
          ["Newest release", latest],
          u.published ? ["Released", fmtTime(u.published)] : null,
          ["Last check", u.checked ? fmtTime(u.checked) : "Never"],
          u.error ? ["Last error", u.error] : null,
        ]),
        h(
          "p",
          { class: "actions" },
          btn("refresh", "Check now", {
            onclick: wrap(async () => {
              await api("POST", "/api/update/check");
              route();
            }),
          }),
          " ",
          u.available && !u.blocked
            ? btn("download", "Install " + u.latest, {
                class: "primary",
                onclick: wrap(async () => {
                  if (!confirm("Download JTAK Server " + u.latest + ", check it, and restart into it?")) return;
                  flash(note, "notice", "Downloading and checking the release...");
                  const r = await api("POST", "/api/update/install");
                  flash(
                    note,
                    "ok",
                    "Version " +
                      r.version +
                      " is installing. The server restarts and this page reloads when it is back.",
                  );
                }),
              })
            : null,
        ),
        h(
          "form",
          {
            class: "fields",
            onsubmit: (e) => {
              e.preventDefault();
              wrap(async () => {
                const c = await api("GET", "/api/config");
                c.updates = Object.assign({}, c.updates || {}, { auto: auto.checked, hour: Number(hour.value) });
                await api("PUT", "/api/config", c);
                flash(note, "ok", "Update settings saved.");
              })();
            },
          },
          field(
            "Automatic updates",
            h("label", { class: "check" }, auto, " Check every hour and install new releases on their own"),
          ),
          field(
            "At",
            hour,
            "When an automatic update may restart the server, in server time. Any hour installs at the next check.",
          ),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save")),
        ),
      ),
    );
  }

  async function controlPanel() {
    const c = await api("GET", "/api/control");
    const note = h("div");
    if (!c.agent) {
      return panel(
        "Server control",
        h(
          "div",
          { class: "body" },
          h(
            "p",
            null,
            "Restart, reboot, update and VPN settings need the JTAK control service, which runs with administrator rights.",
          ),
          h(
            "p",
            { class: "hint" },
            "It is set up by the install command. Run the install command again on this computer to add it.",
          ),
        ),
      );
    }
    const pick = h("input", { type: "file", accept: ".jar" });
    const wrap = (fn) => async () => {
      try {
        await fn();
      } catch (ex) {
        flash(note, "error", ex.message);
      }
    };
    return panel(
      "Server control",
      h(
        "div",
        { class: "body" },
        note,
        c.certNeedsRestart
          ? message("notice", "New addresses were added for this server. Restart it so its certificate includes them.")
          : null,
        kv([
          ["Version", c.version],
          ["Control service", h("span", { class: "status-on" }, "Running")],
          ["Service manager", c.agent.serviceManager],
          ["Operating system", c.agent.os],
        ]),
        h(
          "p",
          { class: "actions" },
          btn("refresh", "Restart JTAK Server", {
            class: "primary",
            onclick: wrap(async () => {
              if (!confirm("Restart JTAK Server? Connected devices reconnect on their own within a minute.")) return;
              await runAction(note, "restart", {}, "Restarting. This page reloads when the server is back.");
            }),
          }),
          " ",
          btn("power", "Reboot this computer", {
            class: "danger",
            onclick: wrap(async () => {
              if (prompt("This reboots the whole computer. Type REBOOT to go ahead.") !== "REBOOT") return;
              await runAction(note, "reboot", {});
            }),
          }),
        ),
        h(
          "form",
          {
            class: "inline",
            onsubmit: (e) => {
              e.preventDefault();
              const f = pick.files[0];
              if (!f) return;
              wrap(async () => {
                if (!confirm("Install " + f.name + " and restart the server?")) return;
                flash(note, "notice", "Uploading...");
                const r = await fetch("/api/control/update", {
                  method: "POST",
                  credentials: "same-origin",
                  headers: { "Content-Type": "application/java-archive" },
                  body: f,
                });
                const j = await r.json().catch(() => ({}));
                if (!r.ok) throw new Error(j.error || "upload failed (" + r.status + ")");
                flash(
                  note,
                  "ok",
                  "Update uploaded. The server installs it and restarts; this page reloads when it is back.",
                );
              })();
            },
          },
          h("label", null, "Update from file "),
          pick,
          " ",
          h("button", { type: "submit" }, "Install update"),
        ),
        h(
          "p",
          { class: "hint" },
          "Use lib/jtak-server.jar from a JTAK Server release. The previous version is kept next to it as jtak-server.jar.prev.",
        ),
      ),
    );
  }

  async function pageRemote() {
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
                tailscale.state === "Running"
                  ? btn("remove", "Disconnect", { onclick: go("tailscale-down", {}) })
                  : null,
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
                    btn("remove", "Leave", {
                      class: "danger",
                      onclick: () =>
                        confirm("Leave network " + n.id + "?") && go("zerotier-leave", { network: n.id })(),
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

  async function pageFederation() {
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
                  btn("toggle", en ? "Turn off" : "Turn on", {
                    onclick: act(() =>
                      api("POST", "/Marti/api/outgoingconnectionstatus/" + encodeURIComponent(n) + "?newStatus=" + !en),
                    ),
                  }),
                  " ",
                  btn("remove", "Delete", {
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
                btn("remove", "Remove", {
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
                btn("remove", "Remove", {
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
                    btn("copy", "Copy code", {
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

  async function fedHubPanel() {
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
            [
              "Matches nodes",
              (r) => (r.nodes.length ? r.nodes.map((id) => nodeNames.get(id) || id).join(", ") : "None"),
            ],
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

  async function clusterPanel() {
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
          btn("add", "Create join code", {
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
                  btn("copy", "Copy code", {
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
              btn("remove", "Leave the cluster", {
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

  function fmtBytes(n) {
    if (n === undefined || n < 0) return "n/a";
    const u = ["B", "KB", "MB", "GB", "TB"];
    let i = 0;
    while (n >= 1024 && i < u.length - 1) {
      n /= 1024;
      i++;
    }
    if (i === 0) return n + " " + u[i];
    return n.toFixed(n < 10 ? 2 : 1) + " " + u[i];
  }

  function fmtRate(n) {
    return n === undefined || n < 0 ? "measuring" : fmtBytes(n) + "/s";
  }

  function meter(label, pct, text) {
    const known = pct !== undefined && pct >= 0;
    const p = known ? Math.max(0, Math.min(100, pct)) : 0;
    let level = "low";
    if (p >= METER_HIGH_PERCENT) level = "high";
    else if (p >= METER_MID_PERCENT) level = "mid";
    const fill = h("div", { class: "meter-fill " + level });
    fill.style.width = p + "%";
    return h(
      "div",
      { class: "meter" },
      h("div", { class: "meter-label" }, h("span", null, label), h("span", null, known ? text : "n/a")),
      h(
        "div",
        {
          class: "meter-bar",
          role: "progressbar",
          "aria-label": label,
          "aria-valuemin": 0,
          "aria-valuemax": 100,
          "aria-valuenow": Math.round(p),
        },
        fill,
      ),
    );
  }

  async function systemPanels() {
    const host = h("div", { class: "system" });
    const render = (s) => {
      const cpu = s.cpu,
        memory = s.memory,
        disk = s.disk,
        proc = s.process;
      const loadWindows = cpu.load.length === 3 ? " (1, 5, 15 min)" : "";
      const openFilesLimit = proc.maxOpenFiles > 0 ? " of " + proc.maxOpenFiles : "";
      const pctOf = (a, b) => (b > 0 ? (a * 100) / b : -1);
      const meters = [
        meter("CPU, whole system", cpu.systemPercent, cpu.systemPercent + "% of " + cpu.cores + " cores"),
        meter("CPU, JTAK Server", cpu.processPercent, cpu.processPercent + "%"),
        meter(
          "Memory",
          pctOf(memory.usedBytes, memory.totalBytes),
          fmtBytes(memory.usedBytes) + " of " + fmtBytes(memory.totalBytes),
        ),
        memory.swapTotalBytes > 0
          ? meter(
              "Swap",
              pctOf(memory.swapUsedBytes, memory.swapTotalBytes),
              fmtBytes(memory.swapUsedBytes) + " of " + fmtBytes(memory.swapTotalBytes),
            )
          : null,
        meter(
          "Java heap",
          pctOf(memory.heapUsedBytes, memory.heapMaxBytes),
          fmtBytes(memory.heapUsedBytes) + " of " + fmtBytes(memory.heapMaxBytes),
        ),
        meter(
          "Disk (data folder)",
          pctOf(disk.usedBytes, disk.totalBytes),
          fmtBytes(disk.usedBytes) + " of " + fmtBytes(disk.totalBytes),
        ),
      ];
      for (const g of s.gpus) {
        meters.push(meter(g.name + " load", g.busyPercent, g.busyPercent + "%"));
        if (g.memoryTotalBytes > 0)
          meters.push(
            meter(
              g.name + " memory",
              pctOf(g.memoryUsedBytes, g.memoryTotalBytes),
              fmtBytes(g.memoryUsedBytes) + " of " + fmtBytes(g.memoryTotalBytes),
            ),
          );
      }
      host.replaceChildren(
        h(
          "div",
          { class: "grid" },
          panel("Resource use", h("div", { class: "body" }, meters)),
          panel(
            "Host",
            kv([
              ["Host name", s.hostname],
              ["Operating system", s.os],
              ["Processor", cpu.model || cpu.cores + " cores"],
              ["Load average", cpu.load.length ? cpu.load.map((x) => x.toFixed(2)).join(", ") + loadWindows : "n/a"],
              ["Disk reads", fmtRate(disk.readBytesPerSecond)],
              ["Disk writes", fmtRate(disk.writeBytesPerSecond)],
              ["Free disk space", fmtBytes(disk.freeBytes)],
            ]),
          ),
          panel(
            "Server process",
            kv([
              ["Process ID", String(proc.pid)],
              ["Resident memory", fmtBytes(memory.processResidentBytes)],
              ["Non-heap memory", fmtBytes(memory.nonHeapUsedBytes)],
              ["Threads", proc.threads + " (peak " + proc.peakThreads + ")"],
              ["Open files", proc.openFiles < 0 ? "n/a" : proc.openFiles + openFilesLimit],
              ["Garbage collection", proc.gcCount + " runs, " + (proc.gcMillis / 1000).toFixed(1) + " s total"],
            ]),
          ),
        ),
        h(
          "div",
          { class: "grid" },
          panel(
            "Network",
            h(
              "div",
              { class: "body flush" },
              table(
                [
                  ["Interface", (r) => r.name],
                  [
                    "State",
                    (r) =>
                      r.state === "up"
                        ? h("span", { class: "status-on" }, "Up")
                        : h("span", { class: "status-off" }, r.state || "unknown"),
                  ],
                  ["Speed", (r) => (r.speedMbps > 0 ? r.speedMbps + " Mb/s" : "")],
                  ["Receiving", (r) => fmtRate(r.rxBytesPerSecond), "num"],
                  ["Sending", (r) => fmtRate(r.txBytesPerSecond), "num"],
                  ["Received", (r) => fmtBytes(r.rxBytes), "num"],
                  ["Sent", (r) => fmtBytes(r.txBytes), "num"],
                ],
                s.network,
                "No network interfaces could be read.",
              ),
            ),
          ),
          s.gpus.length
            ? panel(
                "Graphics",
                h(
                  "div",
                  { class: "body flush" },
                  table(
                    [
                      ["GPU", (g) => g.name],
                      ["Load", (g) => (g.busyPercent >= 0 ? g.busyPercent + "%" : "n/a"), "num"],
                      [
                        "Memory",
                        (g) =>
                          g.memoryTotalBytes > 0
                            ? fmtBytes(g.memoryUsedBytes) + " of " + fmtBytes(g.memoryTotalBytes)
                            : "n/a",
                        "num",
                      ],
                      ["Temperature", (g) => (g.temperatureC >= 0 ? g.temperatureC + " °C" : "n/a"), "num"],
                      ["Power", (g) => (g.powerWatts >= 0 ? g.powerWatts.toFixed(1) + " W" : "n/a"), "num"],
                    ],
                    s.gpus,
                  ),
                ),
              )
            : panel("Graphics", h("div", { class: "empty" }, "No graphics card readings are available on this host.")),
          panel(
            "Temperatures",
            h(
              "div",
              { class: "body flush" },
              table(
                [
                  ["Sensor", (t) => t.sensor],
                  ["Reading", (t) => t.label],
                  [
                    "Temperature",
                    (t) =>
                      h(
                        "span",
                        { class: t.celsius >= HOT_CELSIUS ? "status-alert" : null },
                        t.celsius.toFixed(1) + " °C",
                      ),
                    "num",
                  ],
                ],
                s.temperatures,
                "No temperature sensors could be read.",
              ),
            ),
          ),
        ),
      );
    };
    render(await api("GET", "/api/system"));
    const poll = setInterval(async () => {
      if (!document.body.contains(host)) {
        clearInterval(poll);
        return;
      }
      try {
        render(await api("GET", "/api/system"));
      } catch (ex) {
        clearInterval(poll);
      }
    }, LIVE_REFRESH_MS);
    return host;
  }

  async function pageClients() {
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
    const port = h("input", { type: "number", required: true, min: 1, max: 65535 });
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
                btn("remove", "Delete", {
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

  async function pageDevices() {
    const list = await api("GET", "/api/devices");
    return panel(
      list.length + " device(s) seen",
      h(
        "div",
        { class: "body flush" },
        table(
          [
            [
              "Status",
              (r) =>
                r.online ? h("span", { class: "status-on" }, "Online") : h("span", { class: "status-off" }, "Offline"),
            ],
            ["Callsign", (r) => r.callsign],
            ["Team", (r) => r.team],
            ["Client", (r) => r.takv],
            ["Last position", (r) => fmtPos(r.lat, r.lon), "mono"],
            ["Last report", (r) => fmtTime(r.lastSeen)],
            ["UID", (r) => r.uid, "mono"],
          ],
          list,
          "No devices have reported yet.",
        ),
      ),
    );
  }

  async function pageConnect() {
    const c = await api("GET", "/api/connect");
    const users = me.admin ? await api("GET", "/api/users") : [{ name: me.name }];
    const pick = h(
      "select",
      null,
      users.map((u) => h("option", { value: u.name, selected: u.name === me.name }, u.name)),
    );
    const host = h("input", { type: "text", value: c.host });
    const link = (kind) =>
      "/api/packages/" +
      kind +
      "?user=" +
      encodeURIComponent(pick.value) +
      "&host=" +
      encodeURIComponent(host.value.trim());
    const dl = (kind, label) =>
      h(
        "button",
        {
          type: "button",
          onclick: () => {
            location.href = link(kind);
          },
        },
        label,
      );
    return h(
      "div",
      null,
      panel(
        "Connection packages",
        h(
          "div",
          { class: "body" },
          h(
            "p",
            null,
            "Download a package and import it in ATAK, WinTAK or TAKX (Import Manager, then Local SD). The device connects with no further setup.",
          ),
          h(
            "form",
            { class: "fields", onsubmit: (e) => e.preventDefault() },
            field("Server address", host, "The name or address devices use to reach this server."),
            field("For user", pick),
            h(
              "div",
              { class: "actions" },
              dl("cert", "Package with certificate"),
              " ",
              dl("enroll", "Enrollment package"),
              " ",
              dl("tcp", "Unencrypted TCP package"),
            ),
          ),
        ),
      ),
      qrPanel(pick, host),
      linkPanel(pick, host),
      panel(
        "Manual settings",
        kv([
          ["Server", c.host],
          ["Streaming (TLS)", c.host + ":" + c.tlsPort + ":ssl"],
          ["Enrollment port", c.enrollPort],
          ["iTAK server string", h("span", { class: "mono" }, c.itakTls)],
          ["ATAK enrollment link", h("span", { class: "mono" }, c.atakEnroll)],
          ["CA fingerprint", h("span", { class: "mono" }, c.caFingerprint)],
        ]),
      ),
    );
  }

  function linkPanel(pick, host) {
    const out = h("div", { class: "qr-out" });
    const minutes = h(
      "select",
      null,
      [
        [30, "30 minutes"],
        [240, "4 hours"],
        [1440, "1 day"],
        [10080, "7 days"],
      ].map(([v, t]) => h("option", { value: v }, t)),
    );
    const make = async (kind) => {
      try {
        const r = await api("POST", "/api/package/link", {
          type: kind,
          user: pick.value,
          host: host.value.trim(),
          minutes: Number(minutes.value),
        });
        out.replaceChildren(
          h("img", {
            class: "qr",
            alt: "QR code for the download link",
            src: "data:image/svg+xml;charset=utf-8," + encodeURIComponent(r.qr),
          }),
          h(
            "div",
            null,
            kv([
              ["Link", h("span", { class: "mono" }, r.url)],
              ["Expires", fmtTime(r.expires)],
            ]),
            h(
              "p",
              { class: "hint" },
              "The link works once and needs no sign-in, so send it only to the person it is for.",
            ),
          ),
        );
      } catch (ex) {
        out.replaceChildren(message("error", ex.message));
      }
    };
    return panel(
      "Download link",
      h(
        "div",
        { class: "body" },
        h("p", null, "Make a one-time link to a connection package, to open on the device or send to its user."),
        h(
          "form",
          { class: "fields", onsubmit: (e) => e.preventDefault() },
          field("Link works for", minutes),
          h(
            "div",
            { class: "actions" },
            h("button", { type: "button", onclick: () => make("cert") }, "Link to package with certificate"),
            " ",
            h("button", { type: "button", onclick: () => make("enroll") }, "Link to enrollment package"),
          ),
        ),
        out,
      ),
    );
  }

  function qrPanel(pick, host) {
    const out = h("div", { class: "qr-out" }, h("p", { class: "hint" }, "Pick a code, then scan it with the device."));
    const show = async (kind) => {
      out.replaceChildren(h("p", { class: "hint" }, "Making the code..."));
      try {
        const r = await api("POST", "/api/connect/qr", { kind, user: pick.value, host: host.value.trim() });
        const notes = {
          atak:
            "ATAK or TAKX: Settings, Network preferences, Manage server connections, Add, then scan. The code signs the device in as " +
            pick.value +
            " and works until " +
            fmtTime(r.expires) +
            ".",
          itak: "iTAK: Settings, Network, Servers, Add, Scan QR. iTAK then asks for the user name and password.",
          dashboard: "Opens this dashboard on a phone or tablet.",
        };
        out.replaceChildren(
          h("img", {
            class: "qr",
            alt: "QR code",
            src: "data:image/svg+xml;charset=utf-8," + encodeURIComponent(r.svg),
          }),
          h(
            "div",
            null,
            h("p", null, notes[kind]),
            h("p", { class: "mono" }, kind === "atak" ? r.text.replace(/token=[^&]+/, "token=(hidden)") : r.text),
          ),
        );
      } catch (ex) {
        out.replaceChildren(h("div", { class: "error" }, ex.message));
      }
    };
    return panel(
      "Scan to connect",
      h(
        "div",
        { class: "body" },
        h(
          "div",
          { class: "actions" },
          h("button", { type: "button", onclick: () => show("atak") }, "ATAK or TAKX code"),
          " ",
          h("button", { type: "button", onclick: () => show("itak") }, "iTAK code"),
          " ",
          h("button", { type: "button", onclick: () => show("dashboard") }, "Dashboard link"),
        ),
        out,
      ),
    );
  }

  async function pageDataPackages() {
    const list = await api("GET", "/api/files");
    list.sort((a, b) => String(b.submissionTime).localeCompare(String(a.submissionTime)));
    return h("div", null, filesPanel(list), await uploadPanel());
  }

  async function uploadPanel() {
    const cfg = await api("GET", "/files/api/config");
    const note = h("div");
    const file = h("input", { type: "file", required: true });
    const limit = h("input", { type: "number", min: 1, max: 100000, value: cfg.uploadSizeLimit });
    return panel(
      "Upload",
      h(
        "div",
        { class: "body" },
        note,
        h(
          "form",
          {
            class: "fields",
            onsubmit: async (e) => {
              e.preventDefault();
              const f = file.files[0];
              if (!f) return;
              try {
                const r = await fetch("/api/files?" + new URLSearchParams({ name: f.name }), {
                  method: "POST",
                  credentials: "same-origin",
                  headers: { "Content-Type": f.type || "application/octet-stream" },
                  body: f,
                });
                if (!r.ok) throw new Error((await r.text()) || "upload failed");
                route();
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field(
            "File",
            file,
            "A data package (.zip) or any other file. Uploads are limited to " + cfg.uploadSizeLimit + " MB.",
          ),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Upload")),
        ),
        h(
          "form",
          {
            class: "fields",
            onsubmit: async (e) => {
              e.preventDefault();
              try {
                const r = await fetch("/files/api/config", {
                  method: "POST",
                  credentials: "same-origin",
                  headers: { "Content-Type": "application/json" },
                  body: JSON.stringify({ uploadSizeLimit: Number(limit.value) }),
                });
                if (!r.ok) throw new Error((await r.text()) || "save failed");
                route();
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field("Upload limit (MB)", limit, "The largest file a device or this page can upload."),
          h("div", { class: "actions" }, h("button", { type: "submit" }, "Save limit")),
        ),
      ),
    );
  }

  function filesPanel(list) {
    return panel(
      list.length + " file(s)",
      h(
        "div",
        { class: "body flush" },
        table(
          [
            [
              "Name",
              (r) => h("a", { href: "/Marti/sync/content?hash=" + encodeURIComponent(r.hash) }, r.name || r.uid),
            ],
            ["Size", (r) => fmtSize(r.size), "num"],
            ["Type", (r) => r.mimeType],
            ["Tool", (r) => r.tool],
            ["Submitted by", (r) => r.submitter],
            ["Submitted", (r) => fmtTime(r.submissionTime)],
            ["Groups", (r) => (r.groups || []).join(", ")],
            [
              "",
              (r) =>
                h(
                  "button",
                  {
                    class: "danger",
                    onclick: async () => {
                      if (!confirm("Delete " + (r.name || r.uid) + "?")) return;
                      await api("DELETE", "/api/files/" + encodeURIComponent(r.uid));
                      route();
                    },
                  },
                  "Delete",
                ),
            ],
          ],
          list,
          "No data packages have been uploaded.",
        ),
      ),
    );
  }

  async function pageUsers() {
    const [list, groups] = await Promise.all([api("GET", "/api/users"), api("GET", "/api/groups")]);
    const note = h("div");
    const name = h("input", { type: "text", autocomplete: "off" });
    const passwordInput = h("input", { type: "password", autocomplete: "new-password" });
    const admin = h("input", { type: "checkbox" });
    const grp = h("input", {
      type: "text",
      placeholder: groups
        .map((g) => g.name)
        .slice(0, 3)
        .join(", "),
    });
    const save = async (e) => {
      e.preventDefault();
      try {
        const groupsList = grp.value
          .split(",")
          .map((s) => s.trim())
          .filter(Boolean);
        await api("POST", "/api/users", {
          name: name.value.trim(),
          password: passwordInput.value,
          admin: admin.checked,
          groups: groupsList,
        });
        route();
      } catch (ex) {
        flash(note, "error", ex.message);
      }
    };
    const edit = (u) => {
      name.value = u.name;
      passwordInput.value = "";
      admin.checked = u.admin;
      grp.value = u.inGroups.join(", ");
      flash(note, "notice", "Editing " + u.name + ". Leave the password empty to keep it.");
      name.focus();
    };
    return h(
      "div",
      null,
      panel(
        list.length + " account(s)",
        h(
          "div",
          { class: "body flush" },
          table(
            [
              ["User name", (r) => r.name],
              ["Role", (r) => (r.admin ? "Administrator" : "User")],
              ["Groups (in)", (r) => r.inGroups.join(", ")],
              ["Groups (out)", (r) => r.outGroups.join(", ")],
              ["Email", (r) => r.email || ""],
              ["Two-step", (r) => ({ totp: "App", email: "Email" })[r.twoFactor] || "Off"],
              [
                "State",
                (r) =>
                  r.pending === "verify"
                    ? h("span", { class: "status-alert" }, "Email not confirmed")
                    : r.pending === "approval"
                      ? h("span", { class: "status-alert" }, "Waiting for approval")
                      : r.disabled
                        ? h("span", { class: "status-alert" }, "Disabled")
                        : h("span", { class: "status-on" }, "Active"),
              ],
              ["Created", (r) => fmtTime(r.created)],
              [
                "",
                (r) => [
                  r.pending
                    ? [
                        h(
                          "button",
                          { class: "primary", onclick: () => userAction(note, "POST", r.name, "approve") },
                          "Approve",
                        ),
                        " ",
                      ]
                    : "",
                  h("button", { onclick: () => edit(r) }, "Edit"),
                  " ",
                  r.twoFactor
                    ? [
                        h(
                          "button",
                          {
                            onclick: () =>
                              confirm(
                                "Turn off two-step sign-in for " +
                                  r.name +
                                  "? They can sign in with the password alone until they turn it on again.",
                              ) && userAction(note, "DELETE", r.name, "2fa"),
                          },
                          "Reset two-step",
                        ),
                        " ",
                      ]
                    : "",
                  h(
                    "button",
                    {
                      onclick: async () => {
                        await api("POST", "/api/users/" + encodeURIComponent(r.name) + "/disabled", {
                          disabled: !r.disabled,
                        });
                        route();
                      },
                    },
                    r.disabled ? "Enable" : "Disable",
                  ),
                  " ",
                  r.name === me.name
                    ? ""
                    : h(
                        "button",
                        {
                          class: "danger",
                          onclick: async () => {
                            if (!confirm("Delete the account " + r.name + "?")) return;
                            await api("DELETE", "/api/users/" + encodeURIComponent(r.name));
                            route();
                          },
                        },
                        "Delete",
                      ),
                ],
              ],
            ],
            list,
          ),
        ),
        h("a", { class: "button", href: "/api/users/export" }, "Export UserAuthenticationFile.xml"),
      ),
      panel(
        "Add or update an account",
        h(
          "div",
          { class: "body" },
          note,
          h(
            "form",
            { class: "fields", onsubmit: save },
            field("User name", name),
            field("Password", passwordInput, "At least 8 characters."),
            field("Groups", grp, "Comma separated. Empty uses the default groups."),
            field("Administrator", admin),
            h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save account")),
          ),
        ),
      ),
      invitePanel(),
    );
  }

  async function userAction(note, method, name, action) {
    try {
      await api(method, "/api/users/" + encodeURIComponent(name) + "/" + action);
      route();
    } catch (ex) {
      flash(note, "error", ex.message);
    }
  }

  function invitePanel() {
    const note = h("div");
    const email = h("input", { type: "email", autocomplete: "off" });
    const groups = h("input", { type: "text" });
    return panel(
      "Invite by email",
      h(
        "div",
        { class: "body" },
        note,
        h(
          "p",
          { class: "hint" },
          "Sends a link that creates the account. The link works once, for 7 days. Email must be set up under Settings.",
        ),
        h(
          "form",
          {
            class: "fields",
            onsubmit: async (e) => {
              e.preventDefault();
              const q = new URLSearchParams({ emailAddress: email.value.trim() });
              for (const g of groups.value
                .split(",")
                .map((x) => x.trim())
                .filter(Boolean))
                q.append("group", g);
              try {
                await api("POST", "/register/admin/invite?" + q);
                flash(note, "ok", "Invitation sent to " + email.value.trim() + ".");
                email.value = "";
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field("Email address", email),
          field("Groups", groups, "Comma separated. Empty uses the anonymous group."),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Send invitation")),
        ),
      ),
    );
  }

  async function pageGroups() {
    const list = await api("GET", "/api/groups");
    const note = h("div");
    const name = h("input", { type: "text" });
    const desc = h("input", { type: "text" });
    return h(
      "div",
      null,
      panel(
        list.length + " group(s)",
        h(
          "div",
          { class: "body flush" },
          table(
            [
              ["Group", (r) => r.name],
              ["Description", (r) => r.description],
              ["Members", (r) => r.members, "num"],
              [
                "",
                (r) =>
                  h(
                    "button",
                    {
                      class: "danger",
                      onclick: async () => {
                        if (!confirm("Delete the group " + r.name + "?")) return;
                        try {
                          await api("DELETE", "/api/groups/" + encodeURIComponent(r.name));
                          route();
                        } catch (ex) {
                          flash(note, "error", ex.message);
                        }
                      },
                    },
                    "Delete",
                  ),
              ],
            ],
            list,
          ),
        ),
      ),
      panel(
        "Add a group",
        h(
          "div",
          { class: "body" },
          note,
          h(
            "form",
            {
              class: "fields",
              onsubmit: async (e) => {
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
            h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Add group")),
          ),
        ),
      ),
    );
  }

  async function pageCertificates() {
    const list = await api("GET", "/api/certificates");
    list.sort((a, b) => String(b.issued).localeCompare(String(a.issued)));
    return panel(
      list.length + " certificate(s) issued",
      h(
        "div",
        { class: "body flush" },
        table(
          [
            ["User", (r) => r.user],
            ["Serial", (r) => r.serial, "mono"],
            ["Issued", (r) => fmtTime(r.issued)],
            ["Expires", (r) => fmtTime(r.expires)],
            ["Issued by", (r) => r.how],
            [
              "State",
              (r) =>
                r.revoked
                  ? h("span", { class: "status-alert" }, "Revoked")
                  : h("span", { class: "status-on" }, "Valid"),
            ],
            [
              "",
              (r) =>
                r.revoked
                  ? ""
                  : h(
                      "button",
                      {
                        class: "danger",
                        onclick: async () => {
                          if (
                            !confirm(
                              "Revoke certificate " + r.serial + " for " + r.user + "? Its device is disconnected.",
                            )
                          )
                            return;
                          await api("POST", "/api/certificates/" + encodeURIComponent(r.serial) + "/revoke");
                          route();
                        },
                      },
                      "Revoke",
                    ),
            ],
          ],
          list,
          "No certificates have been issued.",
        ),
      ),
    );
  }

  async function pageSettings() {
    const cfg = await api("GET", "/api/config");
    const note = h("div");
    const text = h("input", { type: "text" });
    const num = (v) => h("input", { type: "number", value: v, min: 0, max: 65535 });
    const fields = {
      name: Object.assign(text.cloneNode(), { value: cfg.name }),
      address: Object.assign(text.cloneNode(), { value: cfg.address }),
      tls: num(cfg.ports.tls),
      tcp: num(cfg.ports.tcp),
      udp: num(cfg.ports.udp),
      https: num(cfg.ports.https),
      enroll: num(cfg.ports.enroll),
      http: num(cfg.ports.http),
      anon: h("input", { type: "checkbox", checked: cfg.auth.allowAnonymous }),
      groups: Object.assign(text.cloneNode(), { value: cfg.auth.defaultGroups.join(", ") }),
      protobuf: h("input", { type: "checkbox", checked: cfg.protobuf }),
      latest: h("input", { type: "checkbox", checked: cfg.sendLatestSa }),
      historyDays: num(cfg.retention.historyDays),
      fileDays: num(cfg.retention.fileDays),
    };
    const raw = h("textarea", { rows: 18 });
    raw.value = JSON.stringify(cfg, null, 2);
    const submit = async (body) => {
      try {
        await api("PUT", "/api/config", body);
        flash(note, "ok", "Settings saved. Restart the service for port changes to take effect.");
      } catch (ex) {
        flash(note, "error", ex.message);
      }
    };
    return h(
      "div",
      null,
      note,
      panel(
        "General",
        h(
          "div",
          { class: "body" },
          h(
            "form",
            {
              class: "fields",
              onsubmit: (e) => {
                e.preventDefault();
                const c = JSON.parse(JSON.stringify(cfg));
                c.name = fields.name.value.trim();
                c.address = fields.address.value.trim();
                for (const k of ["tls", "tcp", "udp", "https", "enroll", "http"]) c.ports[k] = Number(fields[k].value);
                c.auth.allowAnonymous = fields.anon.checked;
                c.auth.defaultGroups = fields.groups.value
                  .split(",")
                  .map((s) => s.trim())
                  .filter(Boolean);
                c.protobuf = fields.protobuf.checked;
                c.sendLatestSa = fields.latest.checked;
                c.retention.historyDays = Number(fields.historyDays.value);
                c.retention.fileDays = Number(fields.fileDays.value);
                submit(c);
              },
            },
            field("Server name", fields.name),
            field(
              "Public address",
              fields.address,
              "Host name or IP address put in certificates and packages. Empty detects it.",
            ),
            field("Streaming TLS port", fields.tls),
            field("Streaming TCP port", fields.tcp, "0 turns the listener off."),
            field("UDP port", fields.udp),
            field("HTTPS port", fields.https),
            field("Enrollment port", fields.enroll),
            field("HTTP port", fields.http),
            field("Default groups", fields.groups),
            field("Anonymous access", fields.anon, "Lets unsigned clients on plain TCP and HTTP in."),
            field("TAK protocol (protobuf)", fields.protobuf),
            field("Send latest positions", fields.latest, "New clients receive the last known position of everyone."),
            field("Keep history (days)", fields.historyDays),
            field("Keep files (days)", fields.fileDays, "0 keeps files until deleted."),
            h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save settings")),
          ),
        ),
      ),
      emailSettings(cfg, submit),
      panel(
        "All settings (config.json)",
        h(
          "div",
          { class: "body" },
          h("p", { class: "hint" }, "Passwords are not shown and are kept when left out."),
          raw,
          h(
            "p",
            null,
            h(
              "button",
              {
                onclick: () => {
                  let c;
                  try {
                    c = JSON.parse(raw.value);
                  } catch (ex) {
                    flash(note, "error", "The settings are not valid JSON: " + ex.message);
                    return;
                  }
                  submit(c);
                },
              },
              "Save all settings",
            ),
          ),
        ),
      ),
    );
  }

  function emailSettings(cfg, submit) {
    const mail = cfg.email || {};
    const list = (v) => (v || []).join(", ");
    const split = (v) =>
      v
        .split(",")
        .map((x) => x.trim())
        .filter(Boolean);
    const input = (type, value, extra) =>
      h("input", Object.assign({ type, value: value == null ? "" : value }, extra || {}));
    const fields = {
      enabled: h("input", { type: "checkbox", checked: !!mail.enabled }),
      host: input("text", mail.host),
      port: input("number", mail.port || "", { min: 0, max: 65535, placeholder: "587, or 465 for TLS" }),
      security: h(
        "select",
        null,
        [
          ["starttls", "STARTTLS"],
          ["tls", "TLS"],
          ["none", "None (local relay only)"],
        ].map(([v, t]) => h("option", { value: v, selected: mail.security === v }, t)),
      ),
      username: input("text", mail.username, { autocomplete: "off" }),
      password: input("password", "", { autocomplete: "new-password", placeholder: "Unchanged" }),
      from: input("text", mail.from, { placeholder: "JTAK Server <tak@example.com>" }),
      publicUrl: input("text", mail.publicUrl, { placeholder: "https://tak.example.com:8443" }),
      allowReg: h("input", { type: "checkbox", checked: !!mail.allowRegistration }),
      approve: h("input", { type: "checkbox", checked: !!mail.approveRegistrations }),
      allowed: input("text", list(mail.allowedDomains)),
      blocked: input("text", list(mail.blockedDomains)),
      groups: input("text", list(mail.registrationGroups)),
    };
    const note = h("div");
    const testTo = input("email", "", { autocomplete: "email" });
    return panel(
      "Email and sign-up",
      h(
        "div",
        { class: "body" },
        note,
        h(
          "form",
          {
            class: "fields",
            onsubmit: (e) => {
              e.preventDefault();
              const email = {
                enabled: fields.enabled.checked,
                host: fields.host.value.trim(),
                port: Number(fields.port.value) || 0,
                security: fields.security.value,
                username: fields.username.value.trim(),
                from: fields.from.value.trim(),
                publicUrl: fields.publicUrl.value.trim(),
                allowRegistration: fields.allowReg.checked,
                approveRegistrations: fields.approve.checked,
                allowedDomains: split(fields.allowed.value),
                blockedDomains: split(fields.blocked.value),
                registrationGroups: split(fields.groups.value),
              };
              if (fields.password.value) email.password = fields.password.value;
              submit({ email });
            },
          },
          field("Send email", fields.enabled),
          field("Mail server", fields.host),
          field("Port", fields.port, "Empty uses 587, or 465 with TLS."),
          field("Encryption", fields.security),
          field("User name", fields.username),
          field("Password", fields.password, "Leave empty to keep the saved password."),
          field("From address", fields.from),
          field(
            "Public address",
            fields.publicUrl,
            "Where links in emails point. Empty uses the address the request came in on.",
          ),
          field("Allow sign-up", fields.allowReg, "Anyone with an allowed email address can create an account."),
          field(
            "Approve new accounts",
            fields.approve,
            "An administrator approves each new account before it can sign in.",
          ),
          field("Allowed domains", fields.allowed, "Comma separated. Empty allows every domain not blocked."),
          field("Blocked domains", fields.blocked),
          field("Groups for new accounts", fields.groups),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save email settings")),
        ),
        h(
          "form",
          {
            class: "fields",
            onsubmit: async (e) => {
              e.preventDefault();
              try {
                await api("POST", "/api/settings/email/test", { to: testTo.value.trim() });
                flash(note, "ok", "Test message sent to " + testTo.value.trim() + ".");
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field("Send a test to", testTo, "Save the settings first."),
          h("div", { class: "actions" }, h("button", { type: "submit" }, "Send test message")),
        ),
      ),
    );
  }

  async function pageLogs() {
    const pre = h("pre", { class: "log" });
    let last = 0;
    const load = async () => {
      const lines = await api("GET", "/api/logs?after=" + last);
      const atEnd = pre.scrollTop + pre.clientHeight >= pre.scrollHeight - 4;
      for (const l of lines) {
        last = l.seq;
        pre.append(
          h(
            "span",
            { class: l.level },
            fmtTime(l.time) +
              "  " +
              l.level.padEnd(LOG_COLUMN_CHARS.level) +
              " " +
              l.source.padEnd(LOG_COLUMN_CHARS.source) +
              " " +
              l.message +
              "\n",
          ),
        );
      }
      if (atEnd) pre.scrollTop = pre.scrollHeight;
    };
    await load();
    const poll = setInterval(() => {
      if (!document.body.contains(pre)) {
        clearInterval(poll);
        return;
      }
      load().catch(() => clearInterval(poll));
    }, LIVE_REFRESH_MS);
    return h(
      "div",
      null,
      panel("Recent server events", h("div", { class: "body flush" }, pre)),
      await clientLogsPanel(),
    );
  }

  async function clientLogsPanel() {
    const list = await api("GET", "/Marti/ErrorLog");
    const note = h("div");
    list.sort((a, b) => String(b.time).localeCompare(String(a.time)));
    return panel(
      list.length + " device log(s)",
      h(
        "div",
        { class: "body flush" },
        note,
        table(
          [
            ["Device", (r) => r.callsign || r.uid],
            ["Client", (r) => [r.platform, r.majorVersion, r.minorVersion].filter(Boolean).join(" ")],
            ["File", (r) => h("a", { href: "/Marti/ErrorLog?id=" + encodeURIComponent(r.id) }, r.filename)],
            ["Size", (r) => fmtSize(r.size), "num"],
            ["Received", (r) => fmtTime(r.time)],
            [
              "",
              (r) =>
                btn("remove", "Delete", {
                  class: "danger",
                  onclick: async () => {
                    if (!confirm("Delete this log from " + (r.callsign || r.uid) + "?")) return;
                    try {
                      await api("DELETE", "/Marti/ErrorLog?id=" + encodeURIComponent(r.id));
                      route();
                    } catch (ex) {
                      flash(note, "error", ex.message);
                    }
                  },
                }),
            ],
          ],
          list,
          "No device has sent a log. ATAK sends its logs from Settings, Support, Upload logs.",
        ),
      ),
      list.length
        ? h(
            "p",
            { class: "actions" },
            btn("download", "Download all", {
              onclick: () => {
                location.href = "/Marti/ErrorLog?id=ALL";
              },
            }),
          )
        : null,
    );
  }

  async function pageInjectors() {
    const list = (await api("GET", "/Marti/api/injectors/cot/uid")).data || [];
    const note = h("div");
    const uid = h("input", { type: "text", required: true, maxlength: 200 });
    const xml = h("textarea", {
      rows: 5,
      required: true,
      maxlength: 8192,
      class: "mono",
      placeholder: '<__video url="rtsp://camera/stream"/>',
    });
    return h(
      "div",
      null,
      note,
      panel(
        list.length + " injector(s)",
        h(
          "div",
          { class: "body flush" },
          table(
            [
              ["Device UID", (r) => r.uid, "mono"],
              ["Added to every message", (r) => h("code", null, r.toInject)],
              [
                "",
                (r) =>
                  btn("remove", "Delete", {
                    class: "danger",
                    onclick: async () => {
                      if (!confirm("Stop adding this element to messages from " + r.uid + "?")) return;
                      try {
                        await api(
                          "DELETE",
                          "/Marti/api/injectors/cot/uid?" + new URLSearchParams({ uid: r.uid, toInject: r.toInject }),
                        );
                        route();
                      } catch (ex) {
                        flash(note, "error", ex.message);
                      }
                    },
                  }),
              ],
            ],
            list,
            "No injectors. An injector adds an XML element to every message one device sends.",
          ),
        ),
      ),
      panel(
        "Add an injector",
        h(
          "div",
          { class: "body" },
          h(
            "form",
            {
              class: "fields",
              onsubmit: async (e) => {
                e.preventDefault();
                try {
                  await api("POST", "/Marti/api/injectors/cot/uid", {
                    uid: uid.value.trim(),
                    toInject: xml.value.trim(),
                  });
                  route();
                } catch (ex) {
                  flash(note, "error", ex.message);
                }
              },
            },
            field("Device UID", uid, "The UID of the device whose messages get the element."),
            field("XML element", xml, "One element, added to the detail of each message from that device."),
            h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Add")),
          ),
        ),
      ),
    );
  }

  async function pageVbm() {
    const cfg = await api("GET", "/vbm/api/config");
    const note = h("div");
    const on = h("input", { type: "checkbox", checked: cfg.vbmEnabled });
    const sipr = h("input", { type: "checkbox", checked: cfg.sipShVbmEnabled });
    const cls = h("textarea", { rows: 4, value: (cfg.classifications || []).join("\n") });
    return panel(
      "VBM settings",
      h(
        "div",
        { class: "body" },
        note,
        h(
          "form",
          {
            class: "fields",
            onsubmit: async (e) => {
              e.preventDefault();
              try {
                await api("POST", "/vbm/api/config", {
                  vbmEnabled: on.checked,
                  sipShVbmEnabled: sipr.checked,
                  classifications: cls.value
                    .split("\n")
                    .map((s) => s.trim())
                    .filter(Boolean),
                });
                flash(note, "ok", "Saved.");
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field(
            "VBM",
            h("label", { class: "check" }, on, " Turn on VBM mode"),
            "Clients that support VBM show the classification banners below.",
          ),
          field("SIPR to SHIPR", h("label", { class: "check" }, sipr, " Allow SIPR to SHIPR traffic"), null),
          field("Classifications", cls, "One per line, from lowest to highest."),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save")),
        ),
      ),
    );
  }

  async function pageMapLayers() {
    const list = (await api("GET", "/Marti/api/maplayers/all")).data || [];
    const note = h("div");
    const name = h("input", { type: "text", required: true, maxlength: 200 });
    const url = h("input", { type: "url", required: true, placeholder: "https://tile.example.com/{z}/{x}/{y}.png" });
    const type = h(
      "select",
      null,
      ["XYZ", "WMS", "WMTS", "KML"].map((t) => h("option", { value: t }, t)),
    );
    const desc = h("input", { type: "text", maxlength: 500 });
    const minZ = h("input", { type: "number", min: 0, max: 24, value: 0 });
    const maxZ = h("input", { type: "number", min: 0, max: 24, value: 19 });
    const def = h("input", { type: "checkbox" });
    const save = async (layer, change) => {
      try {
        await api("PUT", "/Marti/api/maplayers", Object.assign({}, layer, change));
        route();
      } catch (ex) {
        flash(note, "error", ex.message);
      }
    };
    return h(
      "div",
      null,
      note,
      panel(
        list.length + " map layer(s)",
        h(
          "div",
          { class: "body flush" },
          table(
            [
              ["Name", (r) => r.name],
              ["Type", (r) => r.type || ""],
              ["Address", (r) => r.url, "mono"],
              ["Zoom", (r) => (r.minZoom ?? "") + " to " + (r.maxZoom ?? ""), "num"],
              [
                "Default",
                (r) =>
                  h(
                    "label",
                    { class: "check tap" },
                    h("input", {
                      type: "radio",
                      name: "deflayer",
                      checked: !!r.defaultLayer,
                      "aria-label": "Default layer",
                      onchange: () => save(r, { defaultLayer: true }),
                    }),
                  ),
              ],
              [
                "Enabled",
                (r) =>
                  h(
                    "label",
                    { class: "check tap" },
                    h("input", {
                      type: "checkbox",
                      checked: r.enabled !== false,
                      "aria-label": "Enabled",
                      onchange: (e) => save(r, { enabled: e.target.checked }),
                    }),
                  ),
              ],
              ["Modified", (r) => fmtTime(r.modifiedTime)],
              [
                "",
                (r) =>
                  btn("remove", "Delete", {
                    class: "danger",
                    onclick: async () => {
                      if (!confirm("Delete the map layer " + r.name + "?")) return;
                      try {
                        await api("DELETE", "/Marti/api/maplayers/" + encodeURIComponent(r.uid));
                        route();
                      } catch (ex) {
                        flash(note, "error", ex.message);
                      }
                    },
                  }),
              ],
            ],
            list,
            "No map layers. Map layers here are offered to clients and shown on the situation map.",
          ),
        ),
      ),
      panel(
        "Add a map layer",
        h(
          "div",
          { class: "body" },
          h(
            "form",
            {
              class: "fields",
              onsubmit: async (e) => {
                e.preventDefault();
                try {
                  await api("POST", "/Marti/api/maplayers", {
                    name: name.value.trim(),
                    url: url.value.trim(),
                    type: type.value,
                    description: desc.value.trim(),
                    minZoom: Number(minZ.value),
                    maxZoom: Number(maxZ.value),
                    defaultLayer: def.checked,
                    enabled: true,
                  });
                  route();
                } catch (ex) {
                  flash(note, "error", ex.message);
                }
              },
            },
            field("Name", name),
            field("Address", url, "For XYZ use {z}, {x} and {y}."),
            field("Type", type),
            field("Description", desc),
            field("Lowest zoom", minZ),
            field("Highest zoom", maxZ),
            field("Default", h("label", { class: "check" }, def, " Make this the default layer")),
            h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Add")),
          ),
        ),
      ),
    );
  }

  async function pageVideoFeeds() {
    const list = await api("GET", "/api/video");
    const note = h("div");
    const url = h("input", { type: "text", required: true, placeholder: "rtsp://camera.local:554/stream" });
    const alias = h("input", { type: "text", maxlength: 200 });
    const lat = h("input", { type: "text", inputmode: "decimal" });
    const lon = h("input", { type: "text", inputmode: "decimal" });
    return h(
      "div",
      null,
      note,
      panel(
        list.length + " video feed(s)",
        h(
          "div",
          { class: "body flush" },
          table(
            [
              ["Name", (r) => r.feed.alias],
              ["Address", (r) => r.url, "mono"],
              ["Owner", (r) => r.feed.owner || ""],
              ["Groups", (r) => (r.feed.groups || []).join(", ") || "Everyone"],
              [
                "",
                (r) =>
                  h(
                    "span",
                    null,
                    btn("send", "Send to devices", {
                      onclick: async () => {
                        try {
                          await api("POST", "/api/video/" + encodeURIComponent(r.feed.uuid) + "/share");
                          flash(note, "ok", r.feed.alias + " was sent to every device in its groups.");
                        } catch (ex) {
                          flash(note, "error", ex.message);
                        }
                      },
                    }),
                    " ",
                    btn("remove", "Delete", {
                      class: "danger",
                      onclick: async () => {
                        if (!confirm("Delete the video feed " + r.feed.alias + "?")) return;
                        try {
                          await api("DELETE", "/api/video/" + encodeURIComponent(r.feed.uuid));
                          route();
                        } catch (ex) {
                          flash(note, "error", ex.message);
                        }
                      },
                    }),
                  ),
              ],
            ],
            list,
            "No video feeds. Feeds added here appear in the video list of ATAK, iTAK and WinTAK.",
          ),
        ),
      ),
      panel(
        "Add a video feed",
        h(
          "div",
          { class: "body" },
          h(
            "form",
            {
              class: "fields",
              onsubmit: async (e) => {
                e.preventDefault();
                try {
                  await api("POST", "/api/video", {
                    url: url.value.trim(),
                    alias: alias.value.trim(),
                    latitude: lat.value.trim(),
                    longitude: lon.value.trim(),
                  });
                  route();
                } catch (ex) {
                  flash(note, "error", ex.message);
                }
              },
            },
            field("Address", url, "rtsp, rtsps, rtmp, srt, udp, rtp, http or https."),
            field("Name", alias, "Optional. The address is used when empty."),
            field("Latitude", lat, "Optional camera position."),
            field("Longitude", lon),
            h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Add")),
          ),
        ),
      ),
    );
  }

  async function pageIssuedTokens() {
    const showExpired = location.hash.endsWith("/expired");
    const list = (await api("GET", "/Marti/api/token?expired=" + showExpired)).data || [];
    const note = h("div");
    return h(
      "div",
      null,
      note,
      panel(
        list.length + " token(s)",
        h(
          "div",
          { class: "body flush" },
          table(
            [
              ["User", (r) => r.username],
              ["Name", (r) => r.name],
              ["Kind", (r) => r.scope],
              ["Issued", (r) => fmtTime(r.issuedAt)],
              ["Expires", (r) => (r.expiresAt ? fmtTime(r.expiresAt) : "Never")],
              ["State", (r) => (r.expired ? "Expired" : "Active")],
              [
                "",
                (r) =>
                  r.expired
                    ? ""
                    : btn("remove", "Revoke", {
                        class: "danger",
                        onclick: async () => {
                          if (!confirm("Revoke this token for " + r.username + "? Anything using it stops working."))
                            return;
                          try {
                            await api("DELETE", "/Marti/api/token/" + encodeURIComponent(r.token));
                            route();
                          } catch (ex) {
                            flash(note, "error", ex.message);
                          }
                        },
                      }),
              ],
            ],
            list,
            "No tokens have been issued.",
          ),
        ),
        h(
          "a",
          { href: showExpired ? "#/issuedtokens" : "#/issuedtokens/expired" },
          showExpired ? "Hide expired tokens" : "Show expired tokens",
        ),
      ),
    );
  }

  async function pageDatabase() {
    const s = await api("GET", "/api/storage");
    const note = h("div");
    const total = s.stores.reduce((a, r) => a + r.bytes, 0);
    return h(
      "div",
      null,
      note,
      panel(
        "Storage",
        h(
          "div",
          { class: "body" },
          kv([
            ["Data folder", h("span", { class: "mono" }, s.dataDir)],
            ["Latest events kept", String(s.cotEvents)],
            ["Record stores", fmtBytes(total)],
            ["Free disk space", fmtBytes(s.diskFree) + " of " + fmtBytes(s.diskTotal)],
          ]),
          h(
            "p",
            { class: "actions" },
            btn("backup", "Compact record stores", {
              onclick: async () => {
                try {
                  const r = await api("POST", "/api/storage/compact");
                  flash(note, "ok", r.compacted + " store(s) compacted.");
                  route();
                } catch (ex) {
                  flash(note, "error", ex.message);
                }
              },
            }),
          ),
          h(
            "div",
            { class: "hint" },
            "Compacting rewrites each store without deleted and replaced records. JTAK keeps its data in files, so there is no database server to set up.",
          ),
        ),
      ),
      panel(
        s.stores.length + " record store(s)",
        h(
          "div",
          { class: "body flush" },
          table(
            [
              ["Store", (r) => r.name, "mono"],
              ["Records", (r) => (r.records < 0 ? "not loaded" : String(r.records)), "num"],
              ["Size on disk", (r) => fmtBytes(r.bytes), "num"],
            ],
            s.stores,
            "No record stores.",
          ),
        ),
      ),
      panel(
        "Folders",
        h(
          "div",
          { class: "body flush" },
          table(
            [
              ["Folder", (r) => r.name, "mono"],
              ["Files", (r) => String(r.files), "num"],
              ["Size", (r) => fmtBytes(r.bytes), "num"],
            ],
            s.folders,
            "No folders.",
          ),
        ),
      ),
    );
  }

  async function pageAnnotate() {
    const files = (await api("GET", "/api/files")).filter((f) =>
      /^image\/(png|jpeg|gif|webp|bmp)$/.test(f.mimeType || ""),
    );
    const note = h("div");
    const pick = h(
      "select",
      null,
      h("option", { value: "" }, "Choose an image"),
      files.map((f) => h("option", { value: f.hash }, f.name || f.hash)),
    );
    const color = h(
      "select",
      null,
      [
        ["#e0e0e0", "White"],
        ["#111111", "Black"],
        ["#d23c3c", "Red"],
        ["#e8c23c", "Yellow"],
        ["#cdc8b0", "Tan"],
      ].map(([v, t]) => h("option", { value: v }, t)),
    );
    const width = h("input", { type: "range", min: 1, max: 24, value: 4, "aria-label": "Line width" });
    const canvas = h("canvas", { class: "annotate", width: 800, height: 500, hidden: true });
    const ctx = canvas.getContext("2d");
    let img = null,
      name = "",
      strokes = [],
      cur = null;
    const redraw = () => {
      ctx.clearRect(0, 0, canvas.width, canvas.height);
      if (img) ctx.drawImage(img, 0, 0);
      for (const s of strokes) {
        ctx.strokeStyle = s.color;
        ctx.lineWidth = s.width;
        ctx.lineCap = "round";
        ctx.lineJoin = "round";
        ctx.beginPath();
        s.points.forEach(([x, y], i) => (i ? ctx.lineTo(x, y) : ctx.moveTo(x, y)));
        ctx.stroke();
      }
    };
    const at = (e) => {
      const r = canvas.getBoundingClientRect();
      return [((e.clientX - r.left) * canvas.width) / r.width, ((e.clientY - r.top) * canvas.height) / r.height];
    };
    canvas.addEventListener("pointerdown", (e) => {
      if (!img) return;
      canvas.setPointerCapture(e.pointerId);
      cur = { color: color.value, width: Number(width.value) * Math.max(1, canvas.width / 1000), points: [at(e)] };
      strokes.push(cur);
    });
    canvas.addEventListener("pointermove", (e) => {
      if (cur) {
        cur.points.push(at(e));
        redraw();
      }
    });
    canvas.addEventListener("pointerup", () => {
      cur = null;
    });
    pick.addEventListener("change", () => {
      if (!pick.value) return;
      const i = new Image();
      i.onload = () => {
        img = i;
        canvas.hidden = false;
        canvas.width = i.naturalWidth;
        canvas.height = i.naturalHeight;
        strokes = [];
        redraw();
      };
      i.onerror = () => flash(note, "error", "The image could not be loaded.");
      i.src = "/Marti/sync/content?hash=" + encodeURIComponent(pick.value);
      name = pick.selectedOptions[0].textContent.replace(/\.[^.]+$/, "");
    });
    const save = () => {
      if (!img) {
        flash(note, "error", "Choose an image first.");
        return;
      }
      canvas.toBlob(async (blob) => {
        try {
          const r = await fetch("/api/files?" + new URLSearchParams({ name: name + "-annotated.png" }), {
            method: "POST",
            credentials: "same-origin",
            headers: { "Content-Type": "image/png" },
            body: blob,
          });
          if (!r.ok) throw new Error((await r.text()) || "upload failed");
          flash(note, "ok", "Saved as " + name + "-annotated.png in data packages.");
        } catch (ex) {
          flash(note, "error", ex.message);
        }
      }, "image/png");
    };
    return panel(
      "Image annotation",
      h(
        "div",
        { class: "body" },
        note,
        h(
          "div",
          { class: "toolbar" },
          pick,
          " ",
          h("label", null, "Color ", color),
          " ",
          h("label", null, "Width ", width),
          " ",
          btn("remove", "Undo", {
            onclick: () => {
              strokes.pop();
              redraw();
            },
          }),
          " ",
          btn("remove", "Clear", {
            onclick: () => {
              strokes = [];
              redraw();
            },
          }),
          " ",
          h("button", { class: "primary", type: "button", onclick: save }, "Save a copy"),
        ),
        files.length ? null : h("div", { class: "empty" }, "Upload an image on the data packages page to annotate it."),
        h("div", { class: "annotate-wrap" }, canvas),
      ),
    );
  }

  const CALL = {
    ws: null,
    id: "",
    ice: [],
    online: [],
    room: "",
    peers: new Map(),
    local: null,
    screen: null,
    video: true,
    ringing: null,
    overlay: null,
    grid: null,
    delay: 1000,
    tone: null,
  };
  const HTTPS_NOTE = "Calls need the HTTPS dashboard so the browser allows the camera and microphone.";

  function callSend(msg) {
    if (CALL.ws && CALL.ws.readyState === 1) CALL.ws.send(JSON.stringify(msg));
  }

  function connectCalls() {
    if (CALL.ws || !me) return;
    let ws;
    try {
      ws = new WebSocket((location.protocol === "https:" ? "wss://" : "ws://") + location.host + "/api/calls/ws");
    } catch (ex) {
      return;
    }
    CALL.ws = ws;
    ws.onopen = () => {
      CALL.delay = 1000;
    };
    ws.onmessage = (ev) => {
      try {
        onCallMessage(JSON.parse(ev.data));
      } catch (ex) {
        console.warn("ignored a call message that was not JSON", ex);
      }
    };
    ws.onclose = () => {
      CALL.ws = null;
      if (!me) return;
      setTimeout(connectCalls, CALL.delay);
      CALL.delay = Math.min(CALL.delay * 2, CALL_RECONNECT_MAX_MS);
    };
  }

  function stopCalls() {
    endCall();
    if (CALL.ws) {
      const ws = CALL.ws;
      CALL.ws = null;
      ws.onclose = null;
      ws.close();
    }
  }

  function ringTone(on) {
    if (CALL.tone) {
      clearInterval(CALL.tone.timer);
      try {
        CALL.tone.ctx.close();
      } catch (ex) {
        // The ring tone may already be closed.
      }
      CALL.tone = null;
    }
    if (!on) return;
    try {
      const ctx = new AudioContext();
      const beep = () => {
        const o = ctx.createOscillator(),
          g = ctx.createGain();
        o.frequency.value = 660;
        g.gain.value = 0.08;
        o.connect(g).connect(ctx.destination);
        o.start();
        o.stop(ctx.currentTime + CALL_BEEP_SECONDS);
      };
      beep();
      CALL.tone = { ctx, timer: setInterval(beep, CALL_BEEP_EVERY_MS) };
    } catch (ex) {
      // The ring tone is optional, so the call still shows when audio is unavailable.
    }
  }

  function callNote(text) {
    const n = h("div", { class: "call-note notice", role: "status" }, text);
    document.body.append(n);
    setTimeout(() => n.remove(), NOTICE_MS);
  }

  function onCallMessage(m) {
    switch (m.t) {
      case "hello":
        CALL.id = m.id;
        CALL.ice = m.ice || [];
        break;
      case "presence":
        CALL.online = m.users || [];
        renderCallList();
        break;
      case "ring":
        if (CALL.room) {
          callSend({ t: "decline", room: m.room });
          return;
        }
        incomingCall(m);
        break;
      case "peers":
        for (const p of m.peers || []) startPeer(p.id, p.user, true);
        break;
      case "joined":
        startPeer(m.peer, m.user, false);
        break;
      case "signal":
        onSignal(m.from, m.user, m.data);
        break;
      case "left":
        dropPeer(m.peer);
        break;
      case "declined":
        callNote(m.user + " declined the call.");
        break;
      case "error":
        callNote(m.error);
        if (!CALL.peers.size) endCall();
        break;
    }
  }

  function incomingCall(m) {
    if (CALL.ringing) CALL.ringing.close();
    ringTone(true);
    let timer = 0;
    const box = h("div", { class: "call-ring", role: "alertdialog", "aria-label": "Incoming call" });
    const close = () => {
      ringTone(false);
      box.remove();
      clearTimeout(timer);
      CALL.ringing = null;
    };
    timer = setTimeout(() => {
      callSend({ t: "decline", room: m.room });
      close();
    }, CALL_RING_MS);
    box.append(
      h("b", null, (m.video ? "Video call from " : "Voice call from ") + m.from),
      h(
        "div",
        { class: "actions" },
        h(
          "button",
          {
            type: "button",
            onclick: () => {
              callSend({ t: "decline", room: m.room });
              close();
            },
          },
          "Decline",
        ),
        " ",
        h(
          "button",
          {
            type: "button",
            class: "primary",
            onclick: () => {
              close();
              joinCall(m.room, !!m.video);
            },
          },
          "Answer",
        ),
      ),
    );
    document.body.append(box);
    CALL.ringing = { close };
  }

  async function getMedia(video) {
    try {
      return await navigator.mediaDevices.getUserMedia({
        audio: true,
        video: video ? { width: { ideal: 1280 }, height: { ideal: 720 } } : false,
      });
    } catch (ex) {
      if (!video) throw ex;
      callNote("No camera, joining with the microphone only.");
      return await navigator.mediaDevices.getUserMedia({ audio: true, video: false });
    }
  }

  async function startCall(users, video) {
    if (!users.length) return;
    if (!window.isSecureContext) {
      callNote(HTTPS_NOTE);
      return;
    }
    const b = new Uint8Array(CALL_ID_BYTES);
    crypto.getRandomValues(b);
    const room = Array.from(b, (x) => x.toString(16).padStart(2, "0")).join("");
    callSend({ t: "ring", room, to: users, video });
    await joinCall(room, video);
  }

  async function joinCall(room, video) {
    if (CALL.room) endCall();
    if (!window.isSecureContext) {
      callNote(HTTPS_NOTE);
      callSend({ t: "decline", room });
      return;
    }
    try {
      CALL.local = await getMedia(video);
    } catch (ex) {
      callNote("The microphone is not available: " + ex.message);
      callSend({ t: "decline", room });
      return;
    }
    CALL.room = room;
    CALL.video = video;
    showCallOverlay();
    callSend({ t: "join", room });
  }

  function endCall() {
    if (!CALL.room && !CALL.local) return;
    callSend({ t: "leave" });
    for (const id of [...CALL.peers.keys()]) dropPeer(id);
    for (const s of [CALL.local, CALL.screen]) if (s) for (const t of s.getTracks()) t.stop();
    CALL.local = null;
    CALL.screen = null;
    CALL.room = "";
    if (CALL.overlay) CALL.overlay.remove();
    CALL.overlay = null;
    CALL.grid = null;
  }

  function startPeer(id, user, offer) {
    if (CALL.peers.has(id) || !CALL.local) return;
    const pc = new RTCPeerConnection({ iceServers: CALL.ice });
    const tile = callTile(user, false);
    const peer = { pc, user, tile, polite: CALL.id > id, making: false, ignore: false, started: offer };
    CALL.peers.set(id, peer);
    for (const t of CALL.local.getTracks()) pc.addTrack(t, CALL.local);
    if (CALL.screen) {
      const sender = pc.getSenders().find((s) => s.track && s.track.kind === "video");
      if (sender) sender.replaceTrack(CALL.screen.getVideoTracks()[0]);
    }
    pc.ontrack = (ev) => {
      tile.video.srcObject = ev.streams[0];
    };
    pc.onicecandidate = (ev) => {
      if (ev.candidate) callSend({ t: "signal", to: id, data: { candidate: ev.candidate } });
    };
    pc.onconnectionstatechange = () => {
      tile.el.classList.toggle("weak", pc.connectionState === "disconnected" || pc.connectionState === "failed");
      if (pc.connectionState === "failed") pc.restartIce();
    };
    pc.onnegotiationneeded = async () => {
      if (!peer.started) return;
      try {
        peer.making = true;
        await pc.setLocalDescription();
        callSend({ t: "signal", to: id, data: { description: pc.localDescription } });
      } catch (ex) {
        console.warn("could not renegotiate the call", ex);
      } finally {
        peer.making = false;
      }
    };
  }

  async function onSignal(from, user, data) {
    if (!CALL.peers.has(from)) startPeer(from, user, false);
    const peer = CALL.peers.get(from);
    if (!peer) return;
    const pc = peer.pc;
    peer.started = true;
    try {
      if (data.description) {
        const collision = data.description.type === "offer" && (peer.making || pc.signalingState !== "stable");
        peer.ignore = !peer.polite && collision;
        if (peer.ignore) return;
        await pc.setRemoteDescription(data.description);
        if (data.description.type === "offer") {
          await pc.setLocalDescription();
          callSend({ t: "signal", to: from, data: { description: pc.localDescription } });
        }
      } else if (data.candidate) {
        try {
          await pc.addIceCandidate(data.candidate);
        } catch (ex) {
          if (!peer.ignore) throw ex;
        }
      }
    } catch (ex) {
      console.warn("could not apply a call signal", ex);
    }
  }

  function dropPeer(id) {
    const peer = CALL.peers.get(id);
    if (!peer) return;
    peer.pc.close();
    peer.tile.el.remove();
    CALL.peers.delete(id);
    layoutTiles();
  }

  function callTile(name, local) {
    const video = h("video", { autoplay: true, playsinline: true });
    video.muted = local;
    const el = h("div", { class: "call-tile" + (local ? " me" : "") }, video, h("span", { class: "who" }, name));
    if (CALL.grid) CALL.grid.append(el);
    layoutTiles();
    return { el, video };
  }

  function layoutTiles() {
    if (!CALL.grid) return;
    const n = CALL.grid.children.length;
    let columns = 3;
    if (n <= 1) columns = 1;
    else if (n <= 4) columns = 2;
    CALL.grid.style.gridTemplateColumns = "repeat(" + columns + ", minmax(0, 1fr))";
  }

  function videoSender(p) {
    return p.pc.getSenders().find((s) => s.track && s.track.kind === "video");
  }

  function showCallOverlay() {
    if (CALL.overlay) CALL.overlay.remove();
    CALL.grid = h("div", { class: "call-grid" });
    const me1 = callTile("You", true);
    me1.video.srcObject = CALL.local;
    let micOff = false,
      camOff = false;
    const mic = h(
      "button",
      {
        type: "button",
        onclick: () => {
          micOff = !micOff;
          for (const t of CALL.local.getAudioTracks()) t.enabled = !micOff;
          mic.textContent = micOff ? "Unmute" : "Mute";
        },
      },
      "Mute",
    );
    const cam = h(
      "button",
      {
        type: "button",
        disabled: !CALL.local.getVideoTracks().length,
        onclick: () => {
          camOff = !camOff;
          for (const t of CALL.local.getVideoTracks()) t.enabled = !camOff;
          cam.textContent = camOff ? "Camera on" : "Camera off";
        },
      },
      "Camera off",
    );
    const stopShare = () => {
      if (!CALL.screen) return;
      for (const t of CALL.screen.getTracks()) t.stop();
      CALL.screen = null;
      const cameraTrack = CALL.local && CALL.local.getVideoTracks()[0];
      for (const p of CALL.peers.values()) {
        const s = videoSender(p);
        if (s) s.replaceTrack(cameraTrack || null);
      }
      me1.video.srcObject = CALL.local;
      share.textContent = "Share screen";
    };
    const share = h(
      "button",
      {
        type: "button",
        onclick: async () => {
          if (CALL.screen) return stopShare();
          if (!navigator.mediaDevices.getDisplayMedia) {
            callNote("This browser cannot share its screen.");
            return;
          }
          try {
            CALL.screen = await navigator.mediaDevices.getDisplayMedia({ video: true });
          } catch (ex) {
            return;
          }
          const track = CALL.screen.getVideoTracks()[0];
          track.onended = stopShare;
          for (const p of CALL.peers.values()) {
            const s = videoSender(p);
            if (s) s.replaceTrack(track);
            else p.pc.addTrack(track, CALL.screen);
          }
          me1.video.srcObject = CALL.screen;
          share.textContent = "Stop sharing";
        },
      },
      "Share screen",
    );
    const pick = h("div", { class: "call-pick", hidden: true });
    const add = h(
      "button",
      {
        type: "button",
        onclick: () => {
          const others = CALL.online.filter((u) => ![...CALL.peers.values()].some((p) => p.user === u));
          pick.replaceChildren(
            ...(others.length
              ? others.map((u) => h("label", { class: "check" }, h("input", { type: "checkbox", value: u }), " ", u))
              : [h("span", null, "No one else is online.")]),
            others.length
              ? h(
                  "button",
                  {
                    type: "button",
                    class: "primary",
                    onclick: () => {
                      const to = [...pick.querySelectorAll("input:checked")].map((x) => x.value);
                      if (to.length) callSend({ t: "ring", room: CALL.room, to, video: CALL.video });
                      pick.hidden = true;
                    },
                  },
                  "Ring",
                )
              : null,
          );
          pick.hidden = !pick.hidden;
        },
      },
      "Add people",
    );
    const hang = h("button", { type: "button", class: "danger", onclick: endCall }, "Hang up");
    CALL.overlay = h(
      "div",
      { class: "call-overlay", role: "dialog", "aria-label": "Call" },
      CALL.grid,
      pick,
      h("div", { class: "call-bar" }, mic, cam, share, add, hang),
    );
    CALL.grid.append(me1.el);
    document.body.append(CALL.overlay);
    layoutTiles();
  }

  function renderCallList(target) {
    const box = target || document.getElementById("call_list");
    if (!box) return;
    if (!CALL.online.length) {
      box.replaceChildren(
        h(
          "div",
          { class: "empty" },
          "No one you can call has the dashboard open right now. People in your groups show up here while they are signed in.",
        ),
      );
      return;
    }
    box.replaceChildren(
      ...CALL.online.map((u) =>
        h(
          "div",
          { class: "call-row" },
          h("label", { class: "check" }, h("input", { type: "checkbox", value: u }), " ", h("b", null, u)),
          h("span", { class: "spacer" }),
          h("button", { type: "button", onclick: () => startCall([u], false) }, "Voice"),
          " ",
          h("button", { type: "button", class: "primary", onclick: () => startCall([u], true) }, "Video"),
        ),
      ),
    );
  }

  async function callSettingsPanel() {
    const cfg = await api("GET", "/api/config");
    const calls = cfg.calls || {};
    const note = h("div");
    const on = h("input", { type: "checkbox", checked: !calls.disabled });
    const port = h("input", { type: "number", min: -1, max: 65535, value: calls.turnPort || DEFAULT_PORT.callRelay });
    const ports = h("input", { type: "text", value: calls.relayPorts || "", placeholder: "49160-49200" });
    const addr = h("input", { type: "text", value: calls.relayAddress || "", placeholder: "Server address" });
    return panel(
      "Call settings",
      h(
        "div",
        { class: "body" },
        note,
        h(
          "form",
          {
            class: "fields",
            onsubmit: async (e) => {
              e.preventDefault();
              const next = JSON.parse(JSON.stringify(cfg));
              next.calls = Object.assign({}, calls, {
                disabled: !on.checked,
                turnPort: Number(port.value) || 0,
                relayPorts: ports.value.trim(),
                relayAddress: addr.value.trim(),
              });
              try {
                await api("PUT", "/api/config", next);
                route();
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field("Calls", h("label", { class: "check" }, on, " Turned on")),
          field(
            "Relay port",
            port,
            "UDP port for STUN and TURN, so calls work through firewalls and NAT. -1 turns the relay off.",
          ),
          field("Relayed ports", ports, "UDP port range the relay uses for call media. Open it in the firewall."),
          field(
            "Relay address",
            addr,
            "The public address devices use to reach the relay. Empty means the server address.",
          ),
          h("div", { class: "actions" }, h("button", { class: "primary" }, "Save")),
        ),
      ),
    );
  }

  async function pageCalls() {
    const info = await api("GET", "/api/calls");
    const out = h("div");
    out.append(
      h(
        "p",
        null,
        "Encrypted voice and video calls with anyone in your groups who has this dashboard open, on computers and phones. Calls go directly between devices, or through this server's relay when networks block that.",
      ),
    );
    if (!info.enabled)
      out.append(message("notice", "Calls are turned off." + (me.admin ? " Turn them on below." : "")));
    else if (!window.isSecureContext)
      out.append(
        message(
          "notice",
          "Open the dashboard over HTTPS to make calls. Browsers only allow the camera and microphone on secure pages.",
        ),
      );
    if (info.enabled) {
      const list = h("div", { id: "call_list", class: "call-list" });
      renderCallList(list);
      out.append(
        panel(
          "Online now",
          list,
          h(
            "button",
            {
              type: "button",
              class: "primary",
              onclick: () => {
                const to = [...document.querySelectorAll("#call_list input:checked")].map((x) => x.value);
                if (!to.length) {
                  callNote("Tick the people to call first.");
                  return;
                }
                startCall(to, true);
              },
            },
            "Group call",
          ),
        ),
      );
      connectCalls();
    }
    if (me.admin) {
      out.append(
        panel(
          "Relay",
          kv([
            [
              "Status",
              info.relay
                ? h("span", { class: "status-on" }, "UDP port " + info.turnPort)
                : h("span", { class: "status-off" }, "Off"),
            ],
            [
              "Relay addresses",
              info.ice.length
                ? h("span", { class: "mono" }, info.ice[1].urls.join(", "))
                : "None for this address. Open the dashboard by its network address or set the relay address.",
            ],
          ]),
        ),
        await callSettingsPanel(),
      );
    }
    return out;
  }

  async function voiceSettingsPanel() {
    const cfg = await api("GET", "/api/config");
    const voice = cfg.voice || {};
    const note = h("div");
    const on = h("input", { type: "checkbox", checked: voice.enabled === undefined ? true : !!voice.enabled });
    const port = h("input", { type: "number", min: 1, max: 65535, value: voice.port || DEFAULT_PORT.voice });
    const guests = h("input", { type: "checkbox", checked: !!voice.anonymous });
    const max = h("input", { type: "number", min: 1, max: 5000, value: voice.maxUsers || DEFAULT_VOICE_USERS });
    const welcome = h("input", {
      type: "text",
      value: voice.welcome || "",
      placeholder: "Welcome to " + (cfg.name || "JTAK Server") + " voice.",
    });
    return panel(
      "Voice settings",
      h(
        "div",
        { class: "body" },
        note,
        h(
          "form",
          {
            class: "fields",
            onsubmit: async (e) => {
              e.preventDefault();
              const next = JSON.parse(JSON.stringify(cfg));
              next.voice = Object.assign({}, voice, {
                enabled: on.checked,
                port: Number(port.value) || DEFAULT_PORT.voice,
                anonymous: guests.checked,
                maxUsers: Number(max.value) || DEFAULT_VOICE_USERS,
                welcome: welcome.value.trim(),
              });
              try {
                await api("PUT", "/api/config", next);
                route();
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field("Voice server", h("label", { class: "check" }, on, " Turned on")),
          field("Port", port, "TCP and UDP. Mumble's standard port is 64738."),
          field(
            "Guests",
            h("label", { class: "check" }, guests, " Let people without an account join with a name only"),
            "Guests get the anonymous group's channel.",
          ),
          field("Most users", max),
          field("Welcome message", welcome),
          h("div", { class: "actions" }, h("button", { class: "primary" }, "Save")),
        ),
      ),
    );
  }

  async function pageVoice() {
    const v = await api("GET", "/api/voice");
    const out = h("div");
    out.append(
      h(
        "p",
        null,
        "Push-to-talk radio for TAK teams. Mumble on computers and Mumla on Android, including TAK voice plugins, sign in with the same user name and password as TAK. Each group has its own channel, and only its members can enter it.",
      ),
    );
    if (!v.enabled) {
      out.append(
        message(
          "notice",
          "The voice server is off." + (me.admin ? " Turn it on below." : " Ask an administrator to turn it on."),
        ),
      );
    } else {
      out.append(
        panel(
          "Connect",
          kv([
            ["Server", h("span", { class: "mono" }, v.address)],
            ["Port", String(v.port)],
            ["Sign in with", "Your TAK user name and password" + (v.anonymous ? ", or any name as a guest" : "")],
            ["Link", h("a", { href: v.url }, v.url)],
            ["Voice packets relayed", String(v.packets)],
          ]),
        ),
      );
      out.append(
        panel(
          "On voice now",
          table(
            [
              ["Name", (r) => h("b", null, r.name)],
              ["Channel", (r) => r.channel || "Root"],
              [
                "Muted",
                (r) => {
                  if (r.deafened) return "Deafened";
                  return r.muted ? "Muted" : "";
                },
              ],
              ["Since", (r) => fmtTime(r.since)],
              ["Address", (r) => r.remote, "mono"],
              [
                "",
                (r) =>
                  me.admin
                    ? h(
                        "button",
                        {
                          class: "danger",
                          onclick: async () => {
                            if (!confirm("Disconnect " + r.name + " from voice?")) return;
                            await api("DELETE", "/api/voice/users/" + r.session);
                            route();
                          },
                        },
                        "Disconnect",
                      )
                    : "",
              ],
            ],
            v.users,
            "Nobody is on voice.",
          ),
          btn("refresh", "Refresh", { onclick: route }),
        ),
      );
    }
    if (me.admin) out.append(await voiceSettingsPanel());
    return out;
  }

  async function pageHelp() {
    const sec = (title, ...body) => panel(title, h("div", { class: "body help" }, body));
    const host = location.hostname;
    const p = (await api("GET", "/api/status")).ports || {};
    const port = (v, d) => (v > 0 ? String(v) : d);
    return h(
      "div",
      null,
      sec(
        "Connecting devices",
        h(
          "p",
          null,
          "Open Connect a device to download a connection package or scan its QR code with ATAK, iTAK or WinTAK. Packages either carry a certificate or ask for a user name and password and enroll on port " +
            port(p.enroll, "8446") +
            ".",
        ),
        h(
          "p",
          null,
          "To connect by hand, use ",
          h("code", null, host + ":" + port(p.tls, "8089")),
          " with SSL for certificate connections or ",
          h("code", null, host + ":" + port(p.tcp, "8087")),
          " for plain TCP.",
        ),
      ),
      sec(
        "Ports",
        table(
          [
            ["Port", (r) => r[0], "mono"],
            ["Use", (r) => r[1]],
          ],
          [
            [port(p.tls, "off"), "CoT over TLS with client certificates"],
            [port(p.tcp, "off"), "CoT over plain TCP"],
            [port(p.udp, "off"), "CoT over UDP"],
            [port(p.https, "off"), "HTTPS API and web dashboard, client certificate or password"],
            [port(p.enroll, "off"), "Certificate enrollment with user name and password"],
            [port(p.http, "off"), "Plain HTTP API and web dashboard"],
            ["9000", "Federation v1, once federation is turned on"],
            ["9001", "Federation v2 (gRPC), once federation is turned on"],
            ["9002", "Federation sign-in with a token, off unless turned on"],
          ],
        ),
      ),
      sec(
        "Users, groups and certificates",
        h(
          "p",
          null,
          "User accounts sign in with a password and get client certificates through enrollment. Groups decide who sees whose traffic: a user receives messages from the groups they read and sends to the groups they write.",
        ),
        h("p", null, "Certificates lists every certificate the server issued, and any of them can be revoked there."),
      ),
      sec(
        "Missions, data packages and checklists",
        h(
          "p",
          null,
          "Missions group map items, files and logs that subscribers keep in sync. Data packages are files sent to devices or downloaded by them. Checklists are ExCheck templates and active checklists.",
        ),
      ),
      sec(
        "Federation",
        h(
          "p",
          null,
          "Federation shares traffic with other TAK servers. Turn it on in Federation, add the other server's CA certificate, and either connect out to it or let it connect in. Federation v2 also carries missions and their content.",
        ),
      ),
      sec(
        "Command line",
        h(
          "pre",
          { class: "log" },
          [
            "jtak run                         start the server",
            "jtak user add NAME [--admin] [--groups A,B]",
            "jtak user passwd NAME",
            "jtak users import UserAuthenticationFile.xml",
            "jtak package cert --user NAME --out NAME.zip",
            "jtak plugin add NAME [--admin] [--groups A,B] -- COMMAND [ARGS...]",
            "jtak plugin list",
            "jtak plugin del NAME",
            "jtak uninstall",
          ].join("\n"),
        ),
      ),
      sec(
        "Settings files",
        h(
          "p",
          null,
          "Settings live in config.json in the data folder (/var/lib/jtak on Linux, %ProgramData%\\JTAK on Windows), and federation settings in federation.json next to it. Most settings can be changed on this page.",
        ),
      ),
    );
  }

  async function pageAccount() {
    const info = await api("GET", "/api/me");
    let acct = null;
    try {
      acct = await api("GET", "/api/account");
    } catch (ex) {
      acct = null;
    }
    const note = h("div");
    const cur = h("input", { type: "password", autocomplete: "current-password" });
    const nw = h("input", { type: "password", autocomplete: "new-password" });
    const again = h("input", { type: "password", autocomplete: "new-password" });
    return h(
      "div",
      null,
      panel(
        "Account",
        kv([
          ["User name", info.name],
          ["Role", info.admin ? "Administrator" : "User"],
          ["Signed in with", info.via],
          ["Groups (in)", info.inGroups.join(", ")],
          ["Groups (out)", info.outGroups.join(", ")],
        ]),
      ),
      panel(
        "Change password",
        h(
          "div",
          { class: "body" },
          note,
          h(
            "form",
            {
              class: "fields",
              onsubmit: async (e) => {
                e.preventDefault();
                if (nw.value !== again.value) {
                  flash(note, "error", "The new passwords do not match.");
                  return;
                }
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
            h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Change password")),
          ),
        ),
      ),
      acct ? emailPanel(acct) : null,
      acct ? twoStepPanel(acct) : null,
    );
  }

  function emailPanel(acct) {
    const note = h("div");
    const email = h("input", { type: "email", autocomplete: "email", value: acct.email });
    const pw = h("input", { type: "password", autocomplete: "current-password" });
    return panel(
      "Email address",
      h(
        "div",
        { class: "body" },
        note,
        h(
          "p",
          { class: "hint" },
          acct.emailEnabled
            ? "Used for password reset links and emailed sign-in codes."
            : "This server does not send email yet, so the address is only kept on file.",
        ),
        h(
          "form",
          {
            class: "fields",
            onsubmit: async (e) => {
              e.preventDefault();
              try {
                await api("PUT", "/api/account/email", { email: email.value.trim(), password: pw.value });
                pw.value = "";
                flash(note, "ok", email.value.trim() ? "Email address saved." : "Email address removed.");
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field("Email address", email, "Leave empty to remove it."),
          field("Current password", pw),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save email address")),
        ),
      ),
    );
  }

  function recoveryList(codes) {
    return h(
      "div",
      null,
      h(
        "p",
        null,
        "Save these recovery codes somewhere safe. Each one signs you in once if you lose your device. They are not shown again.",
      ),
      h("pre", { class: "codes" }, codes.join("\n")),
    );
  }

  function twoStepPanel(acct) {
    const note = h("div");
    const body = h("div", { class: "body" }, note);
    if (acct.twoFactor) {
      const pw = h("input", { type: "password", autocomplete: "current-password" });
      body.append(
        kv([
          ["Method", acct.twoFactor === "totp" ? "Authenticator app" : "Emailed code"],
          ["Recovery codes left", String(acct.recoveryCodes)],
        ]),
        h(
          "form",
          {
            class: "fields",
            onsubmit: async (e) => {
              e.preventDefault();
              if (!confirm("Turn off two-step sign-in?")) return;
              try {
                await api("DELETE", "/api/account/2fa", { password: pw.value });
                route();
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field("Current password", pw),
          h("div", { class: "actions" }, h("button", { class: "danger", type: "submit" }, "Turn off two-step sign-in")),
        ),
      );
      return panel("Two-step sign-in", body);
    }
    const area = h("div");
    const confirmForm = (method, intro) => {
      const code = h("input", { type: "text", inputmode: "numeric", autocomplete: "one-time-code", maxlength: 6 });
      return h(
        "form",
        {
          class: "fields",
          onsubmit: async (e) => {
            e.preventDefault();
            try {
              const r = await api("POST", "/api/account/2fa/enable", { method, code: code.value.trim() });
              area.replaceChildren(
                recoveryList(r.recoveryCodes),
                h("div", { class: "actions" }, h("button", { onclick: () => route() }, "Done")),
              );
              flash(note, "ok", "Two-step sign-in is on.");
            } catch (ex) {
              flash(note, "error", ex.message);
            }
          },
        },
        intro,
        field("Code", code),
        h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Turn on")),
      );
    };
    const useApp = async () => {
      try {
        const r = await api("POST", "/api/account/2fa/totp");
        const qr = h("img", {
          class: "qr",
          alt: "QR code for the authenticator app",
          src: "data:image/svg+xml;charset=utf-8," + encodeURIComponent(r.qr),
        });
        area.replaceChildren(
          confirmForm(
            "totp",
            h(
              "div",
              null,
              h("p", null, "Scan this with an authenticator app, then enter the 6-digit code it shows."),
              qr,
              kv([["Key", h("span", { class: "mono" }, r.secret)]]),
            ),
          ),
        );
      } catch (ex) {
        flash(note, "error", ex.message);
      }
    };
    const useEmail = async () => {
      try {
        await api("POST", "/api/account/2fa/enable", { method: "email" });
        area.replaceChildren(
          confirmForm(
            "email",
            h("p", null, "We emailed a 6-digit code to " + acct.email + ". Enter it to turn this on."),
          ),
        );
      } catch (ex) {
        flash(note, "error", ex.message);
      }
    };
    body.append(
      h(
        "p",
        null,
        "Two-step sign-in asks for a code after your password. Without the code, the password alone does not give administrator rights.",
      ),
      h(
        "div",
        { class: "actions" },
        h("button", { onclick: useApp }, "Use an authenticator app"),
        " ",
        acct.emailEnabled && acct.email ? h("button", { onclick: useEmail }, "Use emailed codes") : null,
      ),
      area,
    );
    return panel("Two-step sign-in", body);
  }

  function btn(iconName, label, attrs) {
    return h("button", Object.assign({ type: "button" }, attrs || {}), label);
  }

  async function pageMap() {
    const canvas = h("canvas", { class: "map-canvas" });
    const info = h("div", { class: "body" }, h("div", { class: "empty" }, "Select a marker or a name in the list."));
    const list = h("div", { class: "map-list" });
    const bm = await api("GET", "/api/basemaps");
    let layer = stored("jtak-basemap", "") || bm.default;
    if (!bm.basemaps.some((b) => b.id === layer)) layer = bm.default;
    const credit = h("span", { class: "hint" });
    const picker = h(
      "select",
      { "aria-label": "Base map", onchange: () => setLayer(picker.value) },
      bm.basemaps.map((b) => h("option", { value: b.id, selected: b.id === layer }, b.name)),
    );
    const map = new SlippyMap(canvas, {
      tileUrl: "/api/tiles/" + layer + "/{z}/{x}/{y}",
      lat: 39,
      lon: -98,
      zoom: 4,
      dark: true,
    });
    const setLayer = (id) => {
      layer = id;
      store("jtak-basemap", id);
      map.setTileUrl("/api/tiles/" + id + "/{z}/{x}/{y}");
      const b = bm.basemaps.find((x) => x.id === id);
      credit.textContent = (b && b.attribution) || "";
      map.setStyle("none", id !== "osm");
    };
    setLayer(layer);
    let markers = [];
    let fitted = false;
    // A point placed here is selected once the server's map feed has it.
    let justPlaced = "";
    const select = (uid) => {
      map.selected = uid;
      map.setTracks([]);
      const m = markers.find((x) => x.uid === uid);
      if (!m) {
        info.replaceChildren(h("div", { class: "empty" }, "Select a marker or a name in the list."));
        map.draw();
        return;
      }
      const d = m.v;
      info.replaceChildren(
        kv([
          ["Callsign", d.callsign || d.uid],
          ["Type", h("span", { class: "mono" }, d.type)],
          ["Team / Role", [d.team, d.role].filter(Boolean).join(" / ")],
          ["Position", h("span", { class: "mono" }, fmtPos(d.lat, d.lon))],
          d.hae !== undefined ? ["Altitude", Math.round(d.hae) + " m HAE"] : null,
          d.speed !== undefined
            ? [
                "Speed / Course",
                (d.speed * KMH_PER_METER_PER_SECOND).toFixed(1) + " km/h, " + Math.round(d.course || 0) + "°",
              ]
            : null,
          ["Last report", fmtTime(d.time) + (d.stale ? " (stale)" : "")],
          d.remarks ? ["Remarks", d.remarks] : null,
        ]),
        h(
          "p",
          null,
          btn("map", "Show track (last 6 hours)", {
            onclick: async () => {
              const t = await api("GET", "/api/tracks/" + encodeURIComponent(uid) + "?hours=6");
              map.setTracks([{ points: t.points.map((p) => ({ lat: p[0], lon: p[1] })) }]);
              map.draw();
            },
          }),
        ),
      );
      map.draw();
    };
    map.onselect = (m) => select(m ? m.uid : "");
    map.usersAsSymbols = stored("jtak-users-as-symbols", "on") === "on";
    const load = async () => {
      const data = await api("GET", "/api/map");
      markers = data.map((d) => ({
        uid: d.uid,
        lat: d.lat,
        lon: d.lon,
        label: d.callsign || "",
        kind: d.shape ? "shape" : SlippyMap.affiliation(d.type),
        shape: d.shape,
        type: d.type,
        course: d.course,
        speed: d.speed,
        v: d,
      }));
      map.setMarkers(markers);
      if (markers.some((m) => m.uid === justPlaced)) {
        select(justPlaced);
        justPlaced = "";
      }
      if (!fitted && markers.length && document.body.contains(canvas)) {
        map.resize();
        fitted = map.fit(
          markers.filter((m) => !m.shape),
          15,
        );
      }
      const units = data
        .filter((d) => !d.shape)
        .sort((a, b) => (a.callsign || a.uid).localeCompare(b.callsign || b.uid));
      list.replaceChildren(
        units.length
          ? table(
              [
                [
                  "Name",
                  (r) =>
                    h(
                      "a",
                      {
                        href: "#/map",
                        onclick: (e) => {
                          e.preventDefault();
                          select(r.uid);
                          map.setView(r.lat, r.lon, Math.max(map.zoom, STREET_ZOOM));
                        },
                      },
                      r.callsign || r.uid,
                    ),
                ],
                ["Last report", (r) => (r.stale ? h("span", { class: "status-off" }, fmtAgo(r.time)) : fmtAgo(r.time))],
              ],
              units,
            )
          : h("div", { class: "empty" }, "Nothing has reported a position in the last 24 hours."),
      );
      map.draw();
    };
    await load();
    setTimeout(() => load().catch(() => {}), 0);
    const poll = setInterval(() => {
      if (!document.body.contains(canvas)) {
        clearInterval(poll);
        map.destroy();
        return;
      }
      load().catch(() => clearInterval(poll));
    }, PAGE_REFRESH_MS);
    const dropper = PointPalettes.create({
      h: h,
      api: api,
      stored: stored,
      store: store,
      field: field,
      flash: flash,
      fmtPos: fmtPos,
      map: map,
      canvas: canvas,
      userName: me.name,
      isAdmin: me.admin,
      names: () => markers.map((m) => m.label),
      onplaced: (uid) => {
        justPlaced = uid;
        return load();
      },
    });
    const symbolsBox = h("input", {
      type: "checkbox",
      checked: map.usersAsSymbols,
      onchange: () => {
        map.usersAsSymbols = symbolsBox.checked;
        store("jtak-users-as-symbols", symbolsBox.checked ? "on" : "off");
        map.draw();
      },
    });
    const symbolsRow = h("label", { class: "check map-option" }, symbolsBox, "Show users as 2525 symbols");
    const stage = h("div", { class: "map-stage" });
    const full = h(
      "button",
      {
        type: "button",
        class: "map-full",
        "aria-label": "Full screen",
        title: "Full screen",
        onclick: () => {
          if (document.fullscreenElement) document.exitFullscreen();
          else if (stage.requestFullscreen)
            stage
              .requestFullscreen()
              .catch((ex) => flash(info, "error", "Full screen is not available: " + ex.message));
        },
      },
      "Full screen",
    );
    const onFull = () => {
      if (!document.body.contains(stage)) {
        document.removeEventListener("fullscreenchange", onFull);
        return;
      }
      const on = document.fullscreenElement === stage;
      full.textContent = on ? "Exit full screen" : "Full screen";
      full.setAttribute("aria-label", full.textContent);
      full.title = on ? "Exit full screen (Esc)" : "Full screen";
    };
    document.addEventListener("fullscreenchange", onFull);
    if (!document.fullscreenEnabled) full.hidden = true;
    stage.append(
      canvas,
      h("div", { class: "map-overlay" }, dropper.button, picker, full),
      dropper.panel,
      dropper.hint,
      h("div", { class: "map-credit" }, "Drag to pan, scroll to zoom. ", credit),
    );
    return h(
      "div",
      { class: "map-layout" },
      stage,
      h(
        "div",
        { class: "map-side" },
        panel("Units", h("div", { class: "body flush" }, symbolsRow, list)),
        panel("Selected", info),
      ),
    );
  }

  async function pageChat() {
    const log = h("div", { class: "chat-log" });
    const seen = new Set();
    const add = (m) => {
      if (seen.has(m.uid)) return;
      seen.add(m.uid);
      const none = log.querySelector(".empty");
      if (none) none.remove();
      const atEnd = log.scrollTop + log.clientHeight >= log.scrollHeight - SCROLL_SLACK_PX;
      log.append(
        h(
          "div",
          { class: "chat-msg" },
          h("div", { class: "chat-meta" }, h("b", null, m.from || "Unknown"), " to ", m.to, ", ", fmtTime(m.time)),
          h("div", null, m.text),
        ),
      );
      if (atEnd) log.scrollTop = log.scrollHeight;
    };
    log.append(h("div", { class: "empty" }, "No messages in the last 24 hours."));
    const load = async () => (await api("GET", "/api/chat?hours=24")).forEach(add);
    await load();
    const contacts = await api("GET", "/api/chat/contacts");
    const to = h(
      "select",
      null,
      h("option", { value: "" }, "All Chat Rooms"),
      contacts.map((c) => h("option", { value: c.uid }, c.callsign)),
    );
    const text = h("input", { type: "text", maxlength: 4000, autocomplete: "off", class: "chat-input" });
    const note = h("div");
    const poll = setInterval(() => {
      if (!document.body.contains(log)) {
        clearInterval(poll);
        return;
      }
      load().catch(() => clearInterval(poll));
    }, LOG_REFRESH_MS);
    setTimeout(() => {
      log.scrollTop = log.scrollHeight;
    }, 0);
    return h(
      "div",
      null,
      panel("Messages", h("div", { class: "body flush" }, log)),
      panel(
        "Send a message",
        h(
          "div",
          { class: "body" },
          note,
          h(
            "form",
            {
              class: "chat-form",
              onsubmit: async (e) => {
                e.preventDefault();
                if (!text.value.trim()) return;
                try {
                  add(await api("POST", "/api/chat", { toUid: to.value, text: text.value }));
                  text.value = "";
                  note.replaceChildren();
                  log.scrollTop = log.scrollHeight;
                } catch (ex) {
                  flash(note, "error", ex.message);
                }
              },
            },
            h("label", null, "To "),
            to,
            " ",
            text,
            " ",
            h("button", { class: "primary", type: "submit" }, "Send"),
          ),
          h("p", { class: "hint" }, "Messages go to TAK devices as GeoChat from " + me.name + "."),
        ),
      ),
      me.admin ? await telegramPanel() : null,
    );
  }

  // Plays a stream's endless fragmented MP4 through Media Source Extensions, staying near the live edge.
  function livePlayer(path, codec, note) {
    const video = h("video", { class: "live-video", controls: true, muted: true, autoplay: true, playsinline: true });
    const ctl = new AbortController();
    const mime = 'video/mp4; codecs="' + codec + '"';
    if (!window.MediaSource || !MediaSource.isTypeSupported(mime)) {
      flash(note, "error", "This browser cannot play " + codec + " video. Open the RTSP link in VLC instead.");
      return { el: video, stop: () => {} };
    }
    const ms = new MediaSource();
    video.src = URL.createObjectURL(ms);
    ms.addEventListener("sourceopen", async () => {
      const sb = ms.addSourceBuffer(mime);
      const queue = [];
      const pump = () => {
        if (sb.updating || !queue.length || ms.readyState !== "open") return;
        try {
          if (sb.buffered.length && sb.buffered.end(0) - sb.buffered.start(0) > VIDEO_BUFFER_SECONDS) {
            sb.remove(sb.buffered.start(0), sb.buffered.end(0) - VIDEO_BUFFER_KEEP_SECONDS);
            return;
          }
          sb.appendBuffer(queue.shift());
        } catch (ex) {
          queue.length = 0;
        }
      };
      sb.addEventListener("updateend", () => {
        if (sb.buffered.length) {
          const end = sb.buffered.end(sb.buffered.length - 1);
          if (end - video.currentTime > VIDEO_MAX_LAG_SECONDS) video.currentTime = end - VIDEO_CATCH_UP_SECONDS;
        }
        pump();
      });
      try {
        const r = await fetch("/api/video/live/" + path + "/live.mp4", {
          credentials: "same-origin",
          signal: ctl.signal,
        });
        if (!r.ok)
          throw new Error(
            (await r.json().catch(() => ({}))).error || "the stream could not be opened (" + r.status + ")",
          );
        const reader = r.body.getReader();
        for (;;) {
          const { done, value } = await reader.read();
          if (done) break;
          queue.push(value);
          pump();
        }
      } catch (ex) {
        if (ex.name !== "AbortError") flash(note, "error", ex.message);
      }
    });
    return {
      el: video,
      stop: () => {
        ctl.abort();
        video.removeAttribute("src");
        video.load();
      },
    };
  }

  async function pageVideo() {
    const [v, recs] = await Promise.all([
      api("GET", "/api/video/streams"),
      api("GET", "/api/video/recordings").catch(() => []),
    ]);
    const note = h("div");
    const stage = h("div", { class: "live-stage" });
    let player = null;
    const watch = async (st) => {
      if (player) player.stop();
      note.replaceChildren();
      stage.replaceChildren(h("p", { class: "hint" }, "Waiting for a key frame from " + st.path + "..."));
      const r = await fetch("/api/video/live/" + st.path + "/live.mp4", {
        method: "HEAD",
        credentials: "same-origin",
      }).catch(() => null);
      const codec = r && r.headers.get("X-Codec");
      if (!r || !r.ok || !codec) {
        stage.replaceChildren();
        flash(note, "error", "No picture yet. The stream needs H.264 video and a key frame.");
        return;
      }
      player = livePlayer(st.path, codec, note);
      stage.replaceChildren(h("div", { class: "live-title" }, st.path), player.el);
    };
    const copy = async (text) => {
      try {
        await navigator.clipboard.writeText(text);
        flash(note, "ok", "Copied " + text);
      } catch (ex) {
        flash(note, "notice", text);
      }
    };
    if (!v.enabled) {
      return panel(
        "Live video",
        h(
          "div",
          { class: "body" },
          h("p", null, "The video server is off. Turn it on under Settings with an RTSP port, then restart."),
        ),
      );
    }
    const recordButton = (st) =>
      btn("record", st.recording ? "Stop recording" : "Record", {
        onclick: async () => {
          try {
            await api(st.recording ? "DELETE" : "POST", "/api/video-record/" + st.path);
            route();
          } catch (ex) {
            flash(note, "error", ex.message);
          }
        },
      });
    const list = panel(
      "Live streams",
      h(
        "div",
        { class: "body" },
        note,
        table(
          [
            ["Path", (st) => st.path],
            ["From", (st) => st.publisher || "anonymous"],
            ["Video", (st) => (st.codecs || []).join(", ")],
            ["Watching", (st) => st.readers],
            ["Since", (st) => fmtTime(st.started)],
            [
              "",
              (st) =>
                h(
                  "span",
                  null,
                  st.browser ? btn("video", "Watch", { class: "primary", onclick: () => watch(st) }) : null,
                  " ",
                  btn("copy", "Copy RTSP link", { onclick: () => copy(st.rtsp) }),
                  " ",
                  me.admin ? recordButton(st) : null,
                  " ",
                  me.admin
                    ? btn("remove", "Stop", {
                        class: "danger",
                        onclick: async () => {
                          if (!confirm("Stop " + st.path + " and disconnect its camera?")) return;
                          try {
                            await api("DELETE", "/api/video/streams/" + st.path);
                            route();
                          } catch (ex) {
                            flash(note, "error", ex.message);
                          }
                        },
                      })
                    : null,
                ),
            ],
          ],
          v.streams,
          "No stream is live. Send one from a camera, drone or ffmpeg to the address below.",
        ),
      ),
    );
    const how = panel(
      "Send video",
      h(
        "div",
        { class: "body" },
        h(
          "p",
          null,
          "Cameras, drones and encoders publish over RTSP or RTMP with a JTAK user name and password. Readers in the publisher's groups can watch here, in ATAK's video player, or in VLC.",
        ),
        kv([
          ["RTSP", h("span", { class: "mono" }, v.publishURL)],
          v.rtmpURL
            ? ["RTMP (OBS, DJI)", h("span", { class: "mono" }, v.rtmpURL + "/NAME?user=USER&pass=PASSWORD")]
            : null,
          ["RTSP port", v.rtspPort],
          ["RTP port (UDP)", v.rtpPort || "Off"],
          ["RTMP port", v.rtmpPort || "Off"],
        ]),
        h(
          "pre",
          { class: "codes wrap" },
          "ffmpeg -re -i input.mp4 -c copy -f rtsp -rtsp_transport tcp rtsp://USER:PASSWORD@" +
            v.publishURL.replace(/^rtsp:\/\//, ""),
        ),
      ),
    );
    const recUrl = (m) => "/api/video/recordings/" + m.path + "/" + m.file;
    const recordings = panel(
      "Recordings",
      h(
        "div",
        { class: "body" },
        table(
          [
            ["Stream", (m) => m.path],
            ["Started", (m) => fmtTime(m.start)],
            ["Length", (m) => Math.round(m.duration) + " s"],
            ["Size", (m) => fmtBytes(m.size)],
            ["Picture", (m) => m.width + " x " + m.height],
            [
              "",
              (m) =>
                h(
                  "span",
                  null,
                  btn("video", "Play", {
                    onclick: () => {
                      if (player) player.stop();
                      player = null;
                      stage.replaceChildren(
                        h("div", { class: "live-title" }, m.path + " " + fmtTime(m.start)),
                        h("video", { class: "live-video", controls: true, autoplay: true, src: recUrl(m) }),
                      );
                    },
                  }),
                  " ",
                  h("a", { class: "button", href: recUrl(m) + "?download=1" }, "Download"),
                  " ",
                  me.admin
                    ? btn("remove", "Delete", {
                        class: "danger",
                        onclick: async () => {
                          if (!confirm("Delete this recording?")) return;
                          try {
                            await api("DELETE", recUrl(m));
                            route();
                          } catch (ex) {
                            flash(note, "error", ex.message);
                          }
                        },
                      })
                    : null,
                ),
            ],
          ],
          recs,
          "No recordings. Press Record on a live stream, or turn on recording for some paths under Settings.",
        ),
      ),
    );
    return h("div", null, stage, list, recordings, how);
  }

  async function telegramPanel() {
    const [st, cfg] = await Promise.all([api("GET", "/api/telegram"), api("GET", "/api/config")]);
    const telegram = cfg.telegram || {};
    const note = h("div");
    const chk = (v, d) => h("input", { type: "checkbox", checked: v === undefined ? d : !!v });
    const on = chk(telegram.enabled, false),
      chat = chk(telegram.chat, true),
      alerts = chk(telegram.alerts, true),
      locs = chk(telegram.locations, true);
    const token = h("input", {
      type: "password",
      autocomplete: "new-password",
      placeholder: st.running || telegram.enabled ? "unchanged" : "123456:ABC-DEF",
    });
    const chatId = h("input", { type: "text", value: telegram.chatId || "", placeholder: "-1001234567890" });
    const group = h("input", { type: "text", value: telegram.group || "", placeholder: "Every group" });
    let state = "Off";
    if (st.running) {
      state = h("span", { class: "status-on" }, "Running" + (st.bot ? " as @" + st.bot : ""));
    } else if (telegram.enabled) {
      state = "Not running, check the token and chat id";
    }
    return panel(
      "Telegram",
      h(
        "div",
        { class: "body" },
        note,
        h(
          "p",
          null,
          "Connects one Telegram group to TAK through a bot. Chat to All Chat Rooms and alerts go to Telegram, and Telegram messages and shared locations come back as GeoChat and map markers. Create the bot with @BotFather, add it to the group, and turn off its privacy mode so it can read messages.",
        ),
        kv([
          ["Status", state],
          ["Messages in", st.received],
          ["Messages out", st.sent],
          st.error ? ["Last error", st.error] : null,
        ]),
        h(
          "form",
          {
            class: "fields",
            onsubmit: async (e) => {
              e.preventDefault();
              const c = JSON.parse(JSON.stringify(cfg));
              c.telegram = Object.assign({}, telegram, {
                enabled: on.checked,
                chatId: chatId.value.trim(),
                group: group.value.trim(),
                chat: chat.checked,
                alerts: alerts.checked,
                locations: locs.checked,
              });
              if (token.value.trim()) c.telegram.token = token.value.trim();
              try {
                await api("PUT", "/api/config", c);
                route();
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field("Bridge", h("label", { class: "check" }, on, " Turned on")),
          field("Bot token", token, "From @BotFather."),
          field("Chat id", chatId, "The group's id. Group ids start with -100."),
          field(
            "TAK group",
            group,
            "Only this group's traffic goes to Telegram, and Telegram traffic goes only to it. Empty means everyone.",
          ),
          field(
            "Send",
            h(
              "span",
              null,
              h("label", { class: "check" }, chat, " Chat"),
              " ",
              h("label", { class: "check" }, alerts, " Alerts"),
              " ",
              h("label", { class: "check" }, locs, " Accept shared locations"),
            ),
          ),
          h(
            "div",
            { class: "actions" },
            h("button", { class: "primary", type: "submit" }, "Save"),
            " ",
            btn("send", "Send a test message", {
              onclick: async () => {
                try {
                  await api("POST", "/api/telegram");
                  flash(note, "ok", "Test message sent.");
                } catch (ex) {
                  flash(note, "error", ex.message);
                }
              },
            }),
          ),
        ),
      ),
    );
  }

  async function pageEmergency() {
    const list = await api("GET", "/api/emergencies");
    const period = await api("GET", "/Marti/api/repeater/period");
    const secs = h("input", { type: "number", min: 1, max: 3600, value: period.data });
    const note = h("div");
    return h(
      "div",
      null,
      panel(
        list.length + " active alert(s)",
        h(
          "div",
          { class: "body flush" },
          table(
            [
              ["Callsign", (r) => h("span", { class: "status-alert" }, r.callsign || r.uid)],
              ["Alert type", (r) => r.type, "mono"],
              ["Since", (r) => fmtTime(r.time)],
              ["Position", (r) => fmtPos(r.lat, r.lon), "mono"],
              [
                "",
                (r) =>
                  me.admin
                    ? btn("remove", "Stop repeating", {
                        class: "danger",
                        onclick: async () => {
                          if (!confirm("Stop repeating the alert from " + (r.callsign || r.uid) + "?")) return;
                          await api("DELETE", "/api/emergencies/" + encodeURIComponent(r.uid));
                          route();
                        },
                      })
                    : "",
              ],
            ],
            list,
            "There are no active emergency alerts.",
          ),
        ),
      ),
      me.admin
        ? panel(
            "Repeater",
            h(
              "div",
              { class: "body" },
              note,
              h(
                "form",
                {
                  class: "fields",
                  onsubmit: async (e) => {
                    e.preventDefault();
                    const r = await fetch("/Marti/api/repeater/period", {
                      method: "POST",
                      credentials: "same-origin",
                      body: secs.value,
                    });
                    if (r.ok) flash(note, "ok", "Alerts now repeat every " + secs.value + " seconds.");
                    else flash(note, "error", await r.text());
                  },
                },
                field(
                  "Repeat every (seconds)",
                  secs,
                  "Active alerts are sent again to every device at this interval until cancelled.",
                ),
                h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save")),
              ),
            ),
          )
        : "",
    );
  }

  async function pageSearch() {
    const pad = (n) => String(n).padStart(2, "0");
    const local = (d) =>
      d.getFullYear() +
      "-" +
      pad(d.getMonth() + 1) +
      "-" +
      pad(d.getDate()) +
      "T" +
      pad(d.getHours()) +
      ":" +
      pad(d.getMinutes());
    const now = new Date();
    const from = h("input", { type: "datetime-local", value: local(new Date(now - MS_PER_DAY)) });
    const to = h("input", { type: "datetime-local", value: local(now) });
    const type = h("input", { type: "text", placeholder: "a-f, b-t-f, ..." });
    const callsign = h("input", { type: "text" });
    const uid = h("input", { type: "text" });
    const results = h("div", null, h("div", { class: "empty" }, "Run a search to see results."));
    const qs = () => {
      const p = new URLSearchParams({
        from: new Date(from.value).toISOString(),
        to: new Date(to.value).toISOString(),
        limit: "1000",
      });
      if (type.value.trim()) p.set("type", type.value.trim());
      if (callsign.value.trim()) p.set("callsign", callsign.value.trim());
      if (uid.value.trim()) p.set("uid", uid.value.trim());
      return p;
    };
    const exp = (fmt) => () => {
      const p = qs();
      p.set("format", fmt);
      p.set("limit", "20000");
      location.href = "/api/cot/export?" + p;
    };
    return h(
      "div",
      null,
      panel(
        "Search",
        h(
          "div",
          { class: "body" },
          h(
            "form",
            {
              class: "fields",
              onsubmit: async (e) => {
                e.preventDefault();
                const rows = await api("GET", "/api/cot/search?" + qs());
                results.replaceChildren(
                  table(
                    [
                      ["Time", (r) => fmtTime(r.time)],
                      ["Callsign", (r) => r.callsign],
                      ["Type", (r) => r.type, "mono"],
                      ["Position", (r) => fmtPos(r.lat, r.lon), "mono"],
                      ["UID", (r) => r.uid, "mono"],
                    ],
                    rows,
                    "No messages match.",
                  ),
                );
              },
            },
            field("From", from),
            field("To", to),
            field("Type starts with", type, "CoT type prefix. a-f is friendly units, b-t-f is chat."),
            field("Callsign contains", callsign),
            field("UID", uid),
            h(
              "div",
              { class: "actions" },
              h("button", { class: "primary", type: "submit" }, "Search"),
              " ",
              btn("download", "KML tracks", { onclick: exp("kml") }),
              " ",
              btn("download", "CoT XML", { onclick: exp("xml") }),
              " ",
              btn("download", "CSV", { onclick: exp("csv") }),
            ),
          ),
        ),
      ),
      panel("Results", h("div", { class: "body flush" }, results)),
    );
  }

  async function pageSecurity() {
    const cfg = await api("GET", "/api/config");
    const l = cfg.auth.ldap;
    const note = h("div");
    const t = (v) => h("input", { type: "text", value: v || "" });
    const f = {
      urls: t((l.urls || []).join(" ")),
      bindDn: t(l.bindDn),
      bindPw: h("input", { type: "password", autocomplete: "new-password", placeholder: "unchanged" }),
      userBase: t(l.userBase),
      userFilter: t(l.userFilter),
      prefix: t(l.groupPrefix),
      anon: h("input", { type: "checkbox", checked: cfg.auth.allowAnonymous }),
      anonGroup: t(cfg.auth.anonymousGroup),
    };
    const testUser = h("input", { type: "text", autocomplete: "off" });
    const testPassword = h("input", { type: "password", autocomplete: "off" });
    const tnote = h("div");
    return h(
      "div",
      null,
      note,
      panel(
        "Directory (LDAP or Active Directory)",
        h(
          "div",
          { class: "body" },
          h(
            "form",
            {
              class: "fields",
              onsubmit: async (e) => {
                e.preventDefault();
                const c = JSON.parse(JSON.stringify(cfg));
                Object.assign(c.auth.ldap, {
                  urls: f.urls.value.split(/[\s,]+/).filter(Boolean),
                  bindDn: f.bindDn.value.trim(),
                  userBase: f.userBase.value.trim(),
                  userFilter: f.userFilter.value.trim(),
                  groupPrefix: f.prefix.value.trim(),
                });
                if (f.bindPw.value) c.auth.ldap.bindPassword = f.bindPw.value;
                c.auth.allowAnonymous = f.anon.checked;
                c.auth.anonymousGroup = f.anonGroup.value.trim() || "__ANON__";
                try {
                  await api("PUT", "/api/config", c);
                  flash(note, "ok", "Security settings saved.");
                } catch (ex) {
                  flash(note, "error", ex.message);
                }
              },
            },
            field("Server addresses", f.urls, "For example ldaps://dc1.example.org:636. Separate several with spaces."),
            field("Bind DN", f.bindDn),
            field("Bind password", f.bindPw),
            field("User search base", f.userBase),
            field("User filter", f.userFilter, "{0} is replaced by the user name."),
            field("Group prefix", f.prefix, "Only directory groups starting with this become TAK groups."),
            field("Anonymous access", f.anon, "Lets plain TCP and HTTP clients in without signing in."),
            field("Anonymous group", f.anonGroup),
            h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save security settings")),
          ),
        ),
      ),
      oidcPanel(cfg),
      await acmePanel(cfg),
      panel(
        "Test the directory",
        h(
          "div",
          { class: "body" },
          tnote,
          h(
            "form",
            {
              class: "fields",
              onsubmit: async (e) => {
                e.preventDefault();
                const r = await api("POST", "/api/ldap/test", {
                  username: testUser.value,
                  password: testPassword.value,
                });
                flash(
                  tnote,
                  r.ok ? "ok" : "error",
                  r.message + (r.groups ? ". Groups: " + (r.groups.join(", ") || "none") : ""),
                );
              },
            },
            field("User name", testUser),
            field("Password", testPassword, "Leave empty to only look the user up."),
            h("div", { class: "actions" }, h("button", { type: "submit" }, "Test")),
          ),
        ),
      ),
    );
  }

  async function acmePanel(cfg) {
    const acme = cfg.acme || {};
    const st = await api("GET", "/api/letsencrypt").catch(() => ({}));
    const note = h("div");
    const on = h("input", { type: "checkbox", checked: !!acme.enabled });
    const email = h("input", { type: "email", value: acme.email || "", placeholder: "ops@example.org" });
    const domains = h("input", {
      type: "text",
      value: (acme.domains || []).join(", "),
      placeholder: "tak.example.org",
    });
    const port = h("input", {
      type: "number",
      min: 1,
      max: 65535,
      value: acme.challengePort || DEFAULT_PORT.acmeChallenge,
    });
    const state = st.expires
      ? h("span", { class: "status-on" }, "Valid until " + fmtTime(st.expires) + " for " + (st.names || []).join(", "))
      : st.running
        ? "Requesting a certificate"
        : "No certificate yet";
    return panel(
      "Let's Encrypt",
      h(
        "div",
        { class: "body" },
        note,
        h(
          "p",
          null,
          "Gets a free, publicly trusted certificate for the enrollment port, so browsers and devices that open it by name see no warning. TAK clients that connect by address keep using this server's own certificate authority. The names must point at this server, and the challenge port must be reachable from the internet.",
        ),
        kv([
          ["Status", state],
          ["Last error", st.error || "None"],
        ]),
        h(
          "form",
          {
            class: "fields",
            onsubmit: async (e) => {
              e.preventDefault();
              const c = JSON.parse(JSON.stringify(cfg));
              c.acme = Object.assign({}, acme, {
                enabled: on.checked,
                email: email.value.trim(),
                challengePort: Number(port.value) || DEFAULT_PORT.acmeChallenge,
                domains: domains.value
                  .split(/[\s,]+/)
                  .map((d) => d.trim())
                  .filter(Boolean),
              });
              try {
                await api("PUT", "/api/config", c);
                flash(note, "ok", "Let's Encrypt settings saved.");
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field("Let's Encrypt", h("label", { class: "check" }, on, " Turned on")),
          field("Email", email, "Let's Encrypt writes here before a certificate expires."),
          field("Names", domains, "DNS names for this server, separated by commas."),
          field(
            "Challenge port",
            port,
            "Let's Encrypt checks port 80. Change it only when port 80 is forwarded to another port here.",
          ),
          h(
            "div",
            { class: "actions" },
            h("button", { class: "primary", type: "submit" }, "Save"),
            " ",
            btn("refresh", "Request now", {
              onclick: async () => {
                try {
                  await api("POST", "/api/letsencrypt");
                  flash(note, "ok", "Requesting a certificate. Reload this page in a minute to see the result.");
                } catch (ex) {
                  flash(note, "error", ex.message);
                }
              },
            }),
          ),
        ),
      ),
    );
  }

  function oidcPanel(cfg) {
    const oauth = cfg.oauth || {};
    const note = h("div");
    const t = (v, ph) => h("input", { type: "text", value: v || "", placeholder: ph || "" });
    const chk = (v) => h("input", { type: "checkbox", checked: !!v });
    const fields = {
      enabled: chk(oauth.enabled),
      name: t(oauth.name, "Keycloak"),
      issuer: t(oauth.issuer, "https://sso.example.org/realms/tak"),
      clientId: t(oauth.clientId),
      secret: h("input", { type: "password", autocomplete: "new-password", placeholder: "unchanged" }),
      audience: t(oauth.audience),
      scope: t(oauth.scope, "openid profile email"),
      groupsClaim: t(oauth.groupsClaim, "groups"),
      usernameClaim: t(oauth.usernameClaim, "preferred_username"),
      groupPrefix: t(oauth.groupPrefix),
      adminGroup: t(oauth.adminGroup),
      addAnonymous: chk(oauth.addAnonymous),
      button: chk(oauth.loginButton !== false),
    };
    return panel(
      "Identity provider (OpenID Connect)",
      h(
        "div",
        { class: "body" },
        note,
        h(
          "p",
          null,
          "Lets people sign in with an outside provider such as Keycloak, Microsoft Entra ID, Okta or Google, and lets clients send that provider's tokens. In the provider, add this redirect address: ",
          h("span", { class: "mono" }, location.origin + "/login/redirect"),
        ),
        h(
          "form",
          {
            class: "fields",
            onsubmit: async (e) => {
              e.preventDefault();
              const c = JSON.parse(JSON.stringify(cfg));
              c.oauth = Object.assign({}, oauth, {
                enabled: fields.enabled.checked,
                name: fields.name.value.trim(),
                issuer: fields.issuer.value.trim(),
                clientId: fields.clientId.value.trim(),
                audience: fields.audience.value.trim(),
                scope: fields.scope.value.trim(),
                groupsClaim: fields.groupsClaim.value.trim(),
                usernameClaim: fields.usernameClaim.value.trim(),
                groupPrefix: fields.groupPrefix.value.trim(),
                adminGroup: fields.adminGroup.value.trim(),
                addAnonymous: fields.addAnonymous.checked,
                loginButton: fields.button.checked,
              });
              if (fields.secret.value) c.oauth.clientSecret = fields.secret.value;
              try {
                await api("PUT", "/api/config", c);
                flash(note, "ok", "Identity provider settings saved.");
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field("Sign-in", h("label", { class: "check" }, fields.enabled, " Turned on")),
          field("Name", fields.name, "Shown on the sign-in button."),
          field(
            "Issuer",
            fields.issuer,
            "The provider's issuer address. Its settings are read from /.well-known/openid-configuration there.",
          ),
          field("Client id", fields.clientId),
          field("Client secret", fields.secret, "Leave empty for a public client."),
          field("Audience", fields.audience, "Tokens must name this audience. Usually the client id."),
          field("Scope", fields.scope),
          field(
            "Groups claim",
            fields.groupsClaim,
            "Claim holding the user's groups. Paths like realm_access.roles work.",
          ),
          field("User name claim", fields.usernameClaim),
          field("Group prefix", fields.groupPrefix, "Only groups starting with this become TAK groups."),
          field("Administrator group", fields.adminGroup, "Members of this group get administrator rights."),
          field(
            "Anonymous group",
            h("label", { class: "check" }, fields.addAnonymous, " Also add the anonymous group"),
          ),
          field("Sign-in button", h("label", { class: "check" }, fields.button, " Show on the sign-in page")),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save identity provider")),
        ),
      ),
    );
  }

  async function pageRetention() {
    const cfg = await api("GET", "/api/config");
    const note = h("div");
    const hd = h("input", { type: "number", min: 0, value: cfg.retention.historyDays });
    const fd = h("input", { type: "number", min: 0, value: cfg.retention.fileDays });
    return h(
      "div",
      null,
      note,
      panel(
        "Retention policy",
        h(
          "div",
          { class: "body" },
          h(
            "form",
            {
              class: "fields",
              onsubmit: async (e) => {
                e.preventDefault();
                const c = JSON.parse(JSON.stringify(cfg));
                c.retention.historyDays = Number(hd.value);
                c.retention.fileDays = Number(fd.value);
                try {
                  await api("PUT", "/api/config", c);
                  flash(note, "ok", "Retention policy saved. It runs every hour.");
                } catch (ex) {
                  flash(note, "error", ex.message);
                }
              },
            },
            field("Keep message history (days)", hd, "0 turns history off."),
            field("Keep data packages (days)", fd, "0 keeps files until they expire or are deleted."),
            h(
              "div",
              { class: "actions" },
              h("button", { class: "primary", type: "submit" }, "Save"),
              " ",
              btn("retention", "Run now", {
                onclick: async () => {
                  const r = await api("POST", "/api/retention/run");
                  flash(note, "ok", "Retention ran. " + r.filesRemoved + " file(s) removed.");
                },
              }),
            ),
          ),
        ),
      ),
    );
  }

  async function pageBackup() {
    return panel(
      "Backup",
      h(
        "div",
        { class: "body" },
        h(
          "p",
          null,
          "The backup holds the configuration, the certificate authority and its private key, user accounts, groups, API tokens and message history.",
        ),
        h(
          "div",
          { class: "notice" },
          "Keep backups somewhere safe. Anyone holding one can issue certificates that this server trusts.",
        ),
        h(
          "p",
          null,
          btn("backup", "Download backup", {
            onclick: () => {
              location.href = "/api/backup";
            },
          }),
          " ",
          btn("backup", "Download backup with data packages", {
            onclick: () => {
              location.href = "/api/backup?files=1";
            },
          }),
        ),
        h(
          "p",
          { class: "hint" },
          "To restore, stop the service, unpack the backup into the data folder and start it again.",
        ),
      ),
    );
  }

  async function pageTokens() {
    const list = await api("GET", "/api/tokens" + (me.admin ? "?all=1" : ""));
    const note = h("div");
    const name = h("input", { type: "text", maxlength: 80 });
    const days = h(
      "select",
      null,
      [
        ["30", "30 days"],
        ["90", "90 days"],
        ["365", "1 year"],
        ["0", "Never"],
      ].map(([v, t]) => h("option", { value: v, selected: v === "90" }, t)),
    );
    return h(
      "div",
      null,
      note,
      panel(
        list.length + " token(s)",
        h(
          "div",
          { class: "body flush" },
          table(
            [
              ["Name", (r) => r.name],
              me.admin ? ["User", (r) => r.user] : null,
              ["Created", (r) => fmtTime(r.created)],
              ["Expires", (r) => (r.expires ? fmtTime(r.expires) : "Never")],
              ["Last used", (r) => (r.lastUsed ? fmtAgo(r.lastUsed) : "Never")],
              [
                "",
                (r) =>
                  btn("remove", "Revoke", {
                    class: "danger",
                    onclick: async () => {
                      if (!confirm("Revoke the token " + r.name + "?")) return;
                      await api("DELETE", "/api/tokens/" + encodeURIComponent(r.id));
                      route();
                    },
                  }),
              ],
            ].filter(Boolean),
            list,
            "No API tokens.",
          ),
        ),
      ),
      panel(
        "Create a token",
        h(
          "div",
          { class: "body" },
          h(
            "form",
            {
              class: "fields",
              onsubmit: async (e) => {
                e.preventDefault();
                try {
                  const t = await api("POST", "/api/tokens", { name: name.value.trim(), days: Number(days.value) });
                  note.replaceChildren(
                    h(
                      "div",
                      { class: "ok" },
                      "Copy this token now. It is not shown again.",
                      h("br"),
                      h("span", { class: "mono" }, t.token),
                    ),
                  );
                  name.value = "";
                } catch (ex) {
                  flash(note, "error", ex.message);
                }
              },
            },
            field("Name", name, "What the token is for, such as a script name."),
            field("Expires after", days),
            h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Create token")),
          ),
        ),
        h(
          "p",
          { class: "hint" },
          "Send it as the header Authorization: Bearer TOKEN. It has the same rights as your account.",
        ),
      ),
    );
  }

  const MISSION_ROLES = [
    ["MISSION_SUBSCRIBER", "Subscriber"],
    ["MISSION_READONLY_SUBSCRIBER", "Read only"],
    ["MISSION_OWNER", "Owner"],
  ];

  function roleName(r) {
    const t = r && r.type ? r.type : r;
    const f = MISSION_ROLES.find((x) => x[0] === t);
    return f ? f[1] : t || "";
  }

  function missionPath(name) {
    return "/Marti/api/missions/" + encodeURIComponent(name);
  }

  async function pageMissions() {
    const parts = location.hash.replace(/^#\//, "").split("/");
    if (parts[1]) return pageMission(decodeURIComponent(parts.slice(1).join("/")));
    const res = await api("GET", "/Marti/api/missions?passwordProtected=true");
    const list = res.data || [];
    const groups = await api("GET", "/api/groups").catch(() => []);
    const note = h("div");
    const name = h("input", { type: "text", maxlength: 255, required: true });
    const desc = h("input", { type: "text", maxlength: 500 });
    const groupSel = h(
      "select",
      { multiple: true, size: Math.min(5, Math.max(2, groups.length)) },
      groups.map((g) => h("option", { value: g.name }, g.name)),
    );
    const role = h(
      "select",
      null,
      MISSION_ROLES.slice(0, 2).map(([v, t]) => h("option", { value: v }, t)),
    );
    const invite = h("input", { type: "checkbox" });
    const passwordInput = h("input", { type: "password", autocomplete: "new-password" });
    return h(
      "div",
      null,
      note,
      panel(
        list.length + " mission(s)",
        h(
          "div",
          { class: "body flush" },
          table(
            [
              ["Name", (r) => h("a", { href: "#/missions/" + encodeURIComponent(r.name) }, r.name)],
              ["Description", (r) => r.description],
              ["Items", (r) => String((r.uids || []).length), "num"],
              ["Files", (r) => String((r.contents || []).length), "num"],
              ["Groups", (r) => (r.groups || []).join(", ")],
              ["Default role", (r) => roleName(r.defaultRole)],
              [
                "Access",
                (r) =>
                  [r.passwordProtected ? "Password" : null, r.inviteOnly ? "Invite only" : null]
                    .filter(Boolean)
                    .join(", ") || "Open",
              ],
              ["Created", (r) => fmtTime(r.createTime)],
            ],
            list,
            "No missions yet. ATAK users create them under Data Sync, or create one below.",
          ),
        ),
      ),
      panel(
        "Create a mission",
        h(
          "div",
          { class: "body" },
          h(
            "form",
            {
              class: "fields",
              onsubmit: async (e) => {
                e.preventDefault();
                const qs = new URLSearchParams({
                  description: desc.value.trim(),
                  defaultRole: role.value,
                  inviteOnly: invite.checked,
                });
                for (const o of groupSel.selectedOptions) qs.append("groups", o.value);
                if (passwordInput.value) qs.set("password", passwordInput.value);
                try {
                  await api("PUT", missionPath(name.value.trim()) + "?" + qs);
                  location.hash = "#/missions/" + encodeURIComponent(name.value.trim());
                } catch (ex) {
                  flash(note, "error", ex.message);
                }
              },
            },
            field("Name", name),
            field("Description", desc),
            field("Groups", groupSel, "Members of these groups can see the mission. Leave empty for your own groups."),
            field("Default role", role, "The role people get when they subscribe."),
            field("Invite only", invite, "Only invited people can subscribe."),
            field("Password", passwordInput, "Optional. Subscribers must enter it."),
            h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Create mission")),
          ),
        ),
      ),
    );
  }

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
              btn("send", "Send invitation", {
                onclick: () =>
                  run(
                    (uid) => api("PUT", base + "/invite/clientUid/" + encodeURIComponent(uid) + "?role=" + role.value),
                    "Invitation sent.",
                  ),
              }),
              " ",
              btn("send", "Send as data package", {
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

  async function pageMission(name) {
    const base = missionPath(name);
    const mission = (await api("GET", base + "?logs=true")).data[0];
    const roles = (await api("GET", base + "/subscriptions/roles")).data || [];
    const mine = (await api("GET", base + "/role")).data;
    const canWrite = (mine.permissions || []).includes("MISSION_WRITE");
    const isOwner = mine.type === "MISSION_OWNER";
    const note = h("div");
    const back = h("p", { class: "back" }, h("a", { href: "#/missions" }, "All missions"));
    const act = async (fn, ok) => {
      try {
        await fn();
        if (ok) flash(note, "ok", ok);
        route();
      } catch (ex) {
        flash(note, "error", ex.message);
      }
    };
    const logText = h("textarea", { rows: 2, maxlength: 4000, "aria-label": "New log entry" });
    const files = canWrite ? await api("GET", "/api/files").catch(() => []) : [];
    const filePick = h(
      "select",
      null,
      h("option", { value: "" }, "Choose a data package"),
      files
        .filter((f) => !(mission.contents || []).some((c) => c.data.hash === f.hash))
        .map((f) => h("option", { value: f.hash }, f.name || f.hash)),
    );
    return h(
      "div",
      null,
      back,
      note,
      panel(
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
            btn("download", "Download as data package", {
              onclick: () => {
                location.href = base + "/archive";
              },
            }),
            " ",
            btn("download", "Export KML", {
              onclick: () => {
                location.href = base + "/kml";
              },
            }),
            " ",
            isOwner
              ? btn("remove", "Delete mission", {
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
      ),
      canWrite ? await missionSharePanel(base, mission, note) : null,
      panel(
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
                      btn("remove", "Remove", {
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
      ),
      panel(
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
                      btn("remove", "Remove", {
                        class: "danger",
                        onclick: () =>
                          act(() => api("DELETE", base + "/contents?hash=" + encodeURIComponent(r.data.hash))),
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
      ),
      panel(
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
                                  base +
                                    "/role?clientUid=" +
                                    encodeURIComponent(r.clientUid) +
                                    "&role=" +
                                    e.target.value,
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
      ),
      panel(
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
                      btn("remove", "Delete", {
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
      ),
    );
  }

  function xmlText(node, name) {
    const c = node.getElementsByTagName(name)[0];
    return c ? c.textContent.trim() : "";
  }

  async function pageChecklists() {
    const parse = (s) => new DOMParser().parseFromString(s, "application/xml");
    const active = Array.from(
      parse(await api("GET", "/Marti/api/excheck/checklist/active")).getElementsByTagName("checklistDetails"),
    );
    const template = (await api("GET", "/Marti/api/missions/exchecktemplates")).data[0];
    const note = h("div");
    const act = async (fn, ok) => {
      try {
        await fn();
        if (ok) flash(note, "ok", ok);
        route();
      } catch (ex) {
        flash(note, "error", ex.message);
      }
    };
    const name = h("input", { type: "text", maxlength: 200, required: true });
    const csv = h("input", { type: "file", accept: ".csv,.xml,text/csv,application/xml", required: true });
    return h(
      "div",
      null,
      note,
      panel(
        active.length + " running checklist(s)",
        h(
          "div",
          { class: "body flush" },
          table(
            [
              [
                "Name",
                (d) =>
                  h(
                    "a",
                    {
                      href: "/Marti/api/excheck/checklist/" + encodeURIComponent(xmlText(d, "uid")) + "/status",
                      target: "_blank",
                      rel: "noopener",
                    },
                    xmlText(d, "name"),
                  ),
              ],
              ["Description", (d) => xmlText(d, "description")],
              ["Started by", (d) => xmlText(d, "creatorCallsign") || xmlText(d, "creatorUid")],
              ["Started", (d) => fmtTime(xmlText(d, "startTime"))],
              [
                "",
                (d) =>
                  btn("remove", "Stop", {
                    class: "danger",
                    onclick: () =>
                      confirm("Stop the checklist " + xmlText(d, "name") + "? Its tasks are deleted.") &&
                      act(
                        () => api("POST", "/Marti/api/excheck/" + encodeURIComponent(xmlText(d, "uid")) + "/stop"),
                        "Checklist stopped.",
                      ),
                  }),
              ],
            ],
            active,
            "No checklists are running. ATAK users start them from a template in the ExCheck tool.",
          ),
        ),
      ),
      panel(
        (template.contents || []).length + " template(s)",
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
                    {
                      href: "/Marti/api/excheck/template/" + encodeURIComponent(r.data.uid),
                      target: "_blank",
                      rel: "noopener",
                    },
                    (r.data.keywords || [])[0] || r.data.uid,
                  ),
              ],
              ["Description", (r) => (r.data.keywords || [])[1] || ""],
              ["Author", (r) => r.data.submitter],
              ["Saved", (r) => fmtTime(r.timestamp)],
              [
                "",
                (r) =>
                  btn("remove", "Delete", {
                    class: "danger",
                    onclick: () =>
                      confirm("Delete this template?") &&
                      act(
                        () => api("DELETE", "/Marti/api/excheck/template/" + encodeURIComponent(r.data.uid)),
                        "Template deleted.",
                      ),
                  }),
              ],
            ],
            template.contents || [],
            "No templates.",
          ),
        ),
      ),
      panel(
        "Upload a template",
        h(
          "div",
          { class: "body" },
          h(
            "p",
            { class: "hint" },
            "A CSV template has a header row of column names, a row of column formats, then one row per task. An ExCheck XML checklist also works.",
          ),
          h(
            "form",
            {
              class: "fields",
              onsubmit: (e) => {
                e.preventDefault();
                const f = csv.files[0];
                if (!f) return;
                act(async () => {
                  const r = await fetch(
                    "/Marti/api/excheck/template?clientUid=JTAK-WEB-" +
                      encodeURIComponent(me.name) +
                      "&name=" +
                      encodeURIComponent(name.value.trim()),
                    {
                      method: "POST",
                      credentials: "same-origin",
                      headers: {
                        "Content-Type": f.name.toLowerCase().endsWith(".xml") ? "application/xml" : "text/csv",
                      },
                      body: f,
                    },
                  );
                  if (!r.ok) throw new Error((await r.text()) || "upload failed (" + r.status + ")");
                }, "Template saved.");
              },
            },
            field("Name", name),
            field("File", csv),
            h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Upload template")),
          ),
        ),
      ),
    );
  }

  async function pageReports() {
    const list = await api("GET", "/Marti/api/citrap");
    const note = h("div");
    return h(
      "div",
      null,
      note,
      panel(
        list.length + " report(s)",
        h(
          "div",
          { class: "body flush" },
          table(
            [
              ["Title", (r) => h("a", { href: "/Marti/api/citrap/" + encodeURIComponent(r.id) }, r.title || r.id)],
              ["Type", (r) => r.type],
              ["Reported by", (r) => r.userCallsign],
              ["Time", (r) => fmtTime(r.dateTime)],
              ["Location", (r) => r.locationDescription || r.location],
              ["Importance", (r) => r.importance],
              ["Status", (r) => r.status],
              [
                "",
                (r) =>
                  btn("remove", "Delete", {
                    class: "danger",
                    onclick: async () => {
                      if (!confirm("Delete the report " + (r.title || r.id) + "?")) return;
                      try {
                        await api("DELETE", "/Marti/api/citrap/" + encodeURIComponent(r.id));
                        route();
                      } catch (ex) {
                        flash(note, "error", ex.message);
                      }
                    },
                  }),
              ],
            ],
            list,
            "No incident reports. ATAK users send them with the CI-TRAP tool.",
          ),
        ),
      ),
    );
  }

  const PROFILE_TYPES = [
    ["CONNECTION", "Sent when a device connects"],
    ["ENROLLMENT", "Sent when a device enrolls"],
    ["TOOL", "Fetched by one ATAK tool"],
  ];

  async function pageProfiles() {
    const parts = location.hash.replace(/^#\//, "").split("/");
    if (parts[1]) return pageProfile(decodeURIComponent(parts.slice(1).join("/")));
    const list = (await api("GET", "/Marti/api/device/profile")).data || [];
    const groups = await api("GET", "/api/groups").catch(() => []);
    const note = h("div");
    const name = h("input", { type: "text", maxlength: 128, required: true });
    const type = h(
      "select",
      null,
      PROFILE_TYPES.map(([v, t]) => h("option", { value: v }, t)),
    );
    const tool = h("input", { type: "text", maxlength: 80, placeholder: "for example gps" });
    const gsel = h(
      "select",
      { multiple: true, size: Math.min(5, Math.max(2, groups.length)) },
      groups.map((g) => h("option", { value: g.name }, g.name)),
    );
    return h(
      "div",
      null,
      note,
      panel(
        list.length + " profile(s)",
        h(
          "div",
          { class: "body flush" },
          table(
            [
              ["Name", (r) => h("a", { href: "#/profiles/" + encodeURIComponent(r.name) }, r.name)],
              [
                "When",
                (r) => {
                  if (r.type === "TOOL") return "Tool " + r.tool;
                  const when = [];
                  if (r.applyOnConnect) when.push("On connect");
                  if (r.applyOnEnrollment) when.push("On enrollment");
                  return when.join(", ") || "Never";
                },
              ],
              ["Groups", (r) => (r.groupNames || []).join(", ") || "Everyone"],
              ["Status", (r) => (r.active ? "Active" : "Off")],
              ["Changed", (r) => fmtTime(r.updated)],
            ],
            list,
            "No device profiles. A profile sends files such as preferences, maps or certificates to devices.",
          ),
        ),
      ),
      panel(
        "Create a profile",
        h(
          "div",
          { class: "body" },
          h(
            "form",
            {
              class: "fields",
              onsubmit: async (e) => {
                e.preventDefault();
                const qs = new URLSearchParams({ type: type.value });
                if (type.value === "TOOL") qs.set("tool", tool.value.trim());
                for (const o of gsel.selectedOptions) qs.append("group", o.value);
                try {
                  await api("POST", "/Marti/api/device/profile/" + encodeURIComponent(name.value.trim()) + "?" + qs);
                  location.hash = "#/profiles/" + encodeURIComponent(name.value.trim());
                } catch (ex) {
                  flash(note, "error", ex.message);
                }
              },
            },
            field("Name", name),
            field("Type", type),
            field("Tool", tool, "Only for tool profiles."),
            field("Groups", gsel, "Devices in these groups get the profile. Leave empty for everyone."),
            h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Create profile")),
          ),
        ),
      ),
    );
  }

  async function pageProfile(name) {
    const base = "/Marti/api/device/profile/" + encodeURIComponent(name);
    const p = (await api("GET", base)).data;
    const files = (await api("GET", base + "/files")).data || [];
    const note = h("div");
    const act = async (fn, ok) => {
      try {
        await fn();
        if (ok) flash(note, "ok", ok);
        route();
      } catch (ex) {
        flash(note, "error", ex.message);
      }
    };
    const pick = h("input", { type: "file", required: true });
    const active = h("input", { type: "checkbox", checked: p.active });
    const onConnect = h("input", { type: "checkbox", checked: p.applyOnConnect });
    const onEnroll = h("input", { type: "checkbox", checked: p.applyOnEnrollment });
    const profileType = { TOOL: "Tool " + p.tool, ENROLLMENT: "Enrollment" }[p.type] || "Connection";
    return h(
      "div",
      null,
      h("p", { class: "back" }, h("a", { href: "#/profiles" }, "All profiles")),
      note,
      panel(
        p.name,
        h(
          "div",
          { class: "body" },
          h(
            "form",
            {
              class: "fields",
              onsubmit: (e) => {
                e.preventDefault();
                act(
                  () =>
                    api("PUT", base, {
                      active: active.checked,
                      applyOnConnect: onConnect.checked,
                      applyOnEnrollment: onEnroll.checked,
                    }),
                  "Profile saved.",
                );
              },
            },
            field("Type", profileType),
            field("Groups", (p.groupNames || []).join(", ") || "Everyone"),
            field("Active", active),
            p.type === "TOOL" ? null : field("Send on connect", onConnect),
            p.type === "TOOL" ? null : field("Send on enrollment", onEnroll),
            h(
              "div",
              { class: "actions" },
              h("button", { class: "primary", type: "submit" }, "Save"),
              " ",
              files.length
                ? btn("download", "Download as data package", {
                    onclick: () => {
                      location.href = base + "/missionpackage";
                    },
                  })
                : null,
              " ",
              btn("remove", "Delete profile", {
                class: "danger",
                onclick: () =>
                  confirm("Delete the profile " + p.name + " and its files?") &&
                  act(async () => {
                    await api("DELETE", base);
                    location.hash = "#/profiles";
                  }),
              }),
            ),
          ),
        ),
      ),
      panel(
        files.length + " file(s)",
        h(
          "div",
          { class: "body flush" },
          table(
            [
              ["Name", (f) => h("a", { href: base + "/file/" + f.id }, f.name)],
              ["Size", (f) => fmtSize(f.size), "num"],
              [
                "",
                (f) =>
                  btn("remove", "Remove", {
                    class: "danger",
                    onclick: () => act(() => api("DELETE", base + "/file/" + f.id), "File removed."),
                  }),
              ],
            ],
            files,
            "No files yet. Add ATAK preference files (.pref), maps, or anything a device should receive.",
          ),
          h(
            "div",
            { class: "body" },
            h(
              "form",
              {
                class: "inline",
                onsubmit: (e) => {
                  e.preventDefault();
                  const f = pick.files[0];
                  if (!f) return;
                  act(async () => {
                    const r = await fetch(base + "/file?filename=" + encodeURIComponent(f.name), {
                      method: "PUT",
                      credentials: "same-origin",
                      body: f,
                    });
                    if (!r.ok) throw new Error((await r.text()) || "upload failed (" + r.status + ")");
                  }, "File added.");
                },
              },
              pick,
              " ",
              h("button", { type: "submit" }, "Add file"),
            ),
          ),
        ),
      ),
    );
  }

  async function pagePlugins() {
    const list = await api("GET", "/api/server-plugins");
    const note = h("div");
    const act = async (fn, ok) => {
      try {
        await fn();
        if (ok) flash(note, "ok", ok);
        route();
      } catch (ex) {
        flash(note, "error", ex.message);
      }
    };
    const out = h("div", null, note);
    if (!list.length) {
      out.append(
        panel(
          "No server plugins",
          h(
            "div",
            { class: "body" },
            h(
              "p",
              null,
              "A server plugin is a program the server starts, keeps running and gives its own API token. For safety, only someone signed in to the server computer can add one:",
            ),
            h("pre", { class: "mono" }, "jtak plugin add NAME -- COMMAND [ARGS...]"),
            h(
              "p",
              { class: "hint" },
              "Put the plugin's files in the plugins/NAME folder of the data folder. It appears here within a few seconds.",
            ),
          ),
        ),
      );
      out.append(await takPluginsPanel(act));
      return out;
    }
    for (const p of list) {
      const logs = h("pre", { class: "log logbox" }, "");
      const showLogs = async () => {
        try {
          logs.textContent =
            (await api("GET", "/api/server-plugins/" + encodeURIComponent(p.name) + "/logs")).join("\n") ||
            "No output yet.";
          logs.scrollTop = logs.scrollHeight;
        } catch (ex) {
          logs.textContent = ex.message;
        }
      };
      let state;
      if (p.state === "running") {
        state = h("span", { class: "status-ok" }, "Running");
      } else if (p.state === "disabled") {
        state = h("span", { class: "muted" }, "Off");
      } else {
        state = h("span", { class: "status-alert" }, p.state === "restarting" ? "Restarting" : p.state);
      }
      const restartText = String(p.restarts) + (p.lastExit ? ", last: " + p.lastExit : "");
      const inputs = {};
      const form = (p.schema || []).length
        ? h(
            "form",
            {
              class: "fields",
              onsubmit: (e) => {
                e.preventDefault();
                const body = {};
                for (const [k, el] of Object.entries(inputs))
                  body[k] = el.type === "checkbox" ? String(el.checked) : el.value;
                act(
                  () => api("PUT", "/api/server-plugins/" + encodeURIComponent(p.name) + "/settings", body),
                  "Settings saved. The plugin restarts with them.",
                );
              },
            },
            (p.schema || []).flatMap((s) => {
              const v = (p.settings || {})[s.key] || "";
              let el;
              if (s.type === "select")
                el = h(
                  "select",
                  null,
                  (s.options || []).map((o) => h("option", { value: o, selected: o === v }, o)),
                );
              else if (s.type === "bool") el = h("input", { type: "checkbox", checked: v === "true" });
              else
                el = h("input", {
                  type: { secret: "password", number: "number" }[s.type] || "text",
                  value: v,
                  step: "any",
                  autocomplete: "off",
                });
              inputs[s.key] = el;
              return field(s.label || s.key, el, s.help || s.description || "");
            }),
            h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save settings")),
          )
        : null;
      out.append(
        panel(
          p.name + (p.version ? " " + p.version : ""),
          h(
            "div",
            { class: "body" },
            p.description ? h("p", null, p.description) : null,
            h(
              "dl",
              { class: "facts" },
              h("dt", null, "State"),
              h("dd", null, state, p.pid ? h("span", { class: "muted" }, " process " + p.pid) : null),
              h("dt", null, "Command"),
              h("dd", { class: "mono" }, [p.command].concat(p.args || []).join(" ")),
              h("dt", null, "Folder"),
              h("dd", { class: "mono" }, p.dir),
              h("dt", null, "Account"),
              h(
                "dd",
                null,
                "plugin-" +
                  p.name.toLowerCase() +
                  (p.admin ? " (administrator)" : "") +
                  ((p.groups || []).length ? ", groups " + p.groups.join(", ") : ""),
              ),
              p.restarts ? h("dt", null, "Restarts") : null,
              p.restarts ? h("dd", null, restartText) : null,
            ),
            h(
              "div",
              { class: "actions" },
              p.enabled
                ? btn("off", "Turn off", {
                    onclick: () =>
                      act(
                        () => api("POST", "/api/server-plugins/" + encodeURIComponent(p.name) + "/disable"),
                        p.name + " turned off.",
                      ),
                  })
                : h(
                    "button",
                    {
                      type: "button",
                      class: "primary",
                      onclick: () =>
                        act(
                          () => api("POST", "/api/server-plugins/" + encodeURIComponent(p.name) + "/enable"),
                          p.name + " turned on.",
                        ),
                    },
                    "Turn on",
                  ),
              " ",
              p.enabled
                ? btn("restart", "Restart", {
                    onclick: () =>
                      act(
                        () => api("POST", "/api/server-plugins/" + encodeURIComponent(p.name) + "/restart"),
                        p.name + " restarted.",
                      ),
                  })
                : null,
              " ",
              btn("logs", "Show output", { onclick: showLogs }),
              " ",
              p.url && p.enabled ? h("a", { class: "button", href: "#/plugin-" + p.name }, "Open page") : null,
            ),
            form ? h("h3", null, "Settings") : null,
            form,
            logs,
          ),
        ),
      );
    }
    out.append(await takPluginsPanel(act));
    out.append(
      h(
        "p",
        { class: "hint" },
        "Add or remove plugins on the server computer with jtak plugin add and jtak plugin del.",
      ),
    );
    return out;
  }

  async function takPluginsPanel(act) {
    const all = ((await api("GET", "/Marti/api/plugins/info/all").catch(() => ({ data: [] }))).data || []).filter(
      (p) => "interceptor" in p,
    );
    const kind = (p) => {
      const kinds = [];
      if (p.interceptor) kinds.push("Interceptor");
      else if (p.sender) kinds.push("Sender");
      if (p.receiver) kinds.push("Receiver");
      return kinds.join(", ");
    };
    const toggle = (p, on) =>
      act(
        () => api("POST", "/Marti/api/plugins/info/enabled?" + new URLSearchParams({ name: p.className, status: on })),
        p.name + (on ? " started." : " stopped."),
      );
    return panel(
      all.length + " TAK Server plugin(s)",
      h(
        "div",
        { class: "body" },
        table(
          [
            ["Plugin", (p) => p.name],
            ["Class", (p) => p.className, "mono"],
            ["Version", (p) => p.version || ""],
            ["Kind", kind],
            [
              "State",
              (p) => {
                if (p.started) return "Running";
                return p.exceptionMessage ? "Failed: " + p.exceptionMessage : "Stopped";
              },
            ],
            [
              "",
              (p) =>
                p.started
                  ? btn("off", "Stop", { onclick: () => toggle(p, false) })
                  : h("button", { type: "button", class: "primary", onclick: () => toggle(p, true) }, "Start"),
            ],
          ],
          all,
          "No TAK Server plugins are loaded.",
        ),
        h(
          "p",
          { class: "hint" },
          "Plugins built for the official TAK Server run in the JTAK plugin host. Unzip jtak-plugin-host into the plugins folder of the data folder, put plugin jars in plugins/tak-plugins/lib and their settings in plugins/tak-plugins/conf/plugins, then run this on the server computer:",
        ),
        h("pre", { class: "mono" }, "jtak plugin add tak-plugins --admin -- java -jar jtak-plugin-host.jar"),
      ),
    );
  }

  async function pageAtakPlugins() {
    const list = await api("GET", "/api/plugins");
    const note = h("div");
    const act = async (fn, ok) => {
      try {
        await fn();
        if (ok) flash(note, "ok", ok);
        route();
      } catch (ex) {
        flash(note, "error", ex.message);
      }
    };
    const pick = h("input", { type: "file", accept: ".apk,application/vnd.android.package-archive", required: true });
    const atak = h("input", { type: "text", maxlength: 64, placeholder: "Any version" });
    const desc = h("input", { type: "text", maxlength: 300 });
    const onEnroll = h("input", { type: "checkbox" });
    const onConnect = h("input", { type: "checkbox" });
    const repo = location.origin + "/api/packages";
    return h(
      "div",
      null,
      note,
      panel(
        list.length + " plugin(s)",
        h(
          "div",
          { class: "body flush" },
          table(
            [
              ["Name", (r) => h("a", { href: "/api/packages/" + encodeURIComponent(r.file) }, r.name)],
              ["Package", (r) => r.package, "mono"],
              ["Version", (r) => r.version + (r.revision ? " (" + r.revision + ")" : "")],
              ["ATAK", (r) => r.atakVersion || "Any"],
              ["Size", (r) => fmtSize(r.size), "num"],
              [
                "Sent with",
                (r) =>
                  [r.enrollment ? "enrollment" : "", r.connection ? "connection" : ""].filter(Boolean).join(", ") ||
                  "Nothing",
              ],
              [
                "",
                (r) =>
                  btn("remove", "Remove", {
                    class: "danger",
                    onclick: () =>
                      confirm("Remove " + r.name + " from the repository?") &&
                      act(() => api("DELETE", "/api/plugins/" + encodeURIComponent(r.id)), "Removed."),
                  }),
              ],
            ],
            list,
            "No ATAK plugins yet.",
          ),
        ),
      ),
      panel(
        "Add a plugin",
        h(
          "div",
          { class: "body" },
          h(
            "form",
            {
              class: "fields",
              onsubmit: (e) => {
                e.preventDefault();
                const f = pick.files[0];
                if (!f) return;
                const qs = new URLSearchParams({
                  file: f.name,
                  atakVersion: atak.value.trim(),
                  description: desc.value.trim(),
                  enrollment: onEnroll.checked,
                  connection: onConnect.checked,
                });
                act(async () => {
                  const r = await fetch("/api/plugins?" + qs, {
                    method: "POST",
                    credentials: "same-origin",
                    headers: { "Content-Type": "application/vnd.android.package-archive" },
                    body: f,
                  });
                  if (!r.ok) throw new Error((await r.text()) || "upload failed (" + r.status + ")");
                }, "Plugin added.");
              },
            },
            field("APK file", pick, "The package name, version and minimum Android version are read from the APK."),
            field("ATAK version", atak, "Leave empty to offer it to every ATAK version."),
            field("Description", desc),
            field("Send on enrollment", onEnroll),
            field("Send on connect", onConnect),
            h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Upload")),
          ),
        ),
      ),
      panel(
        "Point ATAK at this repository",
        h(
          "div",
          { class: "body" },
          h(
            "p",
            null,
            "In ATAK open Settings, Tool Preferences, Package Management, Edit, and set the update server to:",
          ),
          h("pre", { class: "mono" }, repo),
          h(
            "p",
            { class: "hint" },
            "ATAK reads product.infz from that address and lists the plugins above as available or updatable.",
          ),
        ),
      ),
    );
  }

  const INPUT_PROTOCOLS = [
    ["tcp", "TCP"],
    ["tls", "TLS (certificate required)"],
    ["udp", "UDP"],
    ["mcast", "Multicast UDP"],
  ];

  async function pageFeeds() {
    const inputs = (await api("GET", "/Marti/api/inputs")).data || [];
    const feeds = (await api("GET", "/Marti/api/datafeeds")).data || [];
    const msg = await api("GET", "/Marti/api/inputs/config");
    const storeForward = (await api("GET", "/Marti/api/inputs/storeForwardChat/enabled")).data;
    const groups = await api("GET", "/api/groups").catch(() => []);
    const note = h("div");
    const act = async (fn, ok) => {
      try {
        await fn();
        if (ok) flash(note, "ok", ok);
        route();
      } catch (ex) {
        flash(note, "error", ex.message);
      }
    };
    const form = (kind) => {
      const name = h("input", { type: "text", maxlength: 100, required: true });
      const proto = h(
        "select",
        null,
        INPUT_PROTOCOLS.map(([v, t]) => h("option", { value: v }, t)),
      );
      const port = h("input", { type: "number", min: 1, max: 65535, required: true });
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
            if (kind === "feed")
              body.tags = tags.value
                .split(",")
                .map((s) => s.trim())
                .filter(Boolean);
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
    const latest = h("input", { type: "checkbox", checked: msg.latestSA });
    const archive = h("input", { type: "checkbox", checked: msg.archive });
    const store = h("input", { type: "checkbox", checked: storeForward });
    return h(
      "div",
      null,
      note,
      panel(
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
              [
                "",
                (r) =>
                  r.input.builtIn || r.dataFeedUuid
                    ? r.input.builtIn
                      ? "Built in"
                      : "Data feed"
                    : btn("remove", "Delete", {
                        class: "danger",
                        onclick: () =>
                          confirm("Delete the input " + r.input.name + "? Devices connected to it are dropped.") &&
                          act(() => api("DELETE", "/Marti/api/inputs/" + encodeURIComponent(r.input.name))),
                      }),
              ],
            ],
            inputs,
            "No inputs.",
          ),
        ),
      ),
      panel(
        "Add an input",
        h(
          "div",
          { class: "body" },
          h("p", { class: "hint" }, "An input is another port where ATAK, iTAK and WinTAK devices can connect."),
          form("input"),
        ),
      ),
      panel(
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
                  btn("remove", "Delete", {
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
      ),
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
      panel(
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
                act(async () => {
                  await api("PUT", "/Marti/api/inputs/config", { latestSA: latest.checked, archive: archive.checked });
                  await api("PUT", "/Marti/api/inputs/storeForwardChat/" + (store.checked ? "enable" : "disable"));
                }, "Messaging settings saved.");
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
      ),
    );
  }

  function chart(series, key, label, unit) {
    const c = h("canvas", { class: "chart" });
    const vals = series.map((s) => Number(s[key]) || 0);
    const draw = () => {
      if (!document.body.contains(c)) return;
      const dpr = window.devicePixelRatio || 1;
      const w = c.clientWidth,
        ht = c.clientHeight;
      c.width = Math.round(w * dpr);
      c.height = Math.round(ht * dpr);
      const ctx = c.getContext("2d");
      ctx.scale(dpr, dpr);
      const max = Math.max(1, ...vals) * CHART_HEADROOM;
      const dark = document.documentElement.dataset.theme === "dark";
      ctx.fillStyle = dark ? "#0d0d0d" : "#ffffff";
      ctx.fillRect(0, 0, w, ht);
      ctx.strokeStyle = dark ? "#333333" : "#d6d2c4";
      ctx.lineWidth = 1;
      for (let i = 1; i < 4; i++) {
        const y = Math.round((i * ht) / 4) + HALF_PIXEL_PX;
        ctx.beginPath();
        ctx.moveTo(0, y);
        ctx.lineTo(w, y);
        ctx.stroke();
      }
      if (vals.length > 1) {
        ctx.beginPath();
        vals.forEach((v, i) => {
          const x = (i / (vals.length - 1)) * (w - 2) + 1,
            y = ht - 2 - (v / max) * (ht - 8);
          if (i) ctx.lineTo(x, y);
          else ctx.moveTo(x, y);
        });
        ctx.strokeStyle = dark ? "#ffffff" : "#000000";
        ctx.lineWidth = 1.5;
        ctx.stroke();
        ctx.lineTo(w - 1, ht - 1);
        ctx.lineTo(1, ht - 1);
        ctx.closePath();
        ctx.fillStyle = dark ? "rgba(205,200,176,0.18)" : "rgba(110,102,80,0.15)";
        ctx.fill();
      }
      ctx.fillStyle = dark ? "#dad4bc" : "#4f4935";
      ctx.font = "11px 'Helvetica Neue', Helvetica, Arial, sans-serif";
      ctx.fillText(
        "Peak " + Math.round((max / CHART_HEADROOM) * 10) / 10 + (unit ? " " + unit : ""),
        CHART_LABEL_PX.x,
        CHART_LABEL_PX.y,
      );
    };
    setTimeout(draw, 0);
    const redraw = () => {
      if (document.body.contains(c)) draw();
      else window.removeEventListener("jtak-theme", redraw);
    };
    window.addEventListener("jtak-theme", redraw);
    const now = vals.length ? vals[vals.length - 1] : 0;
    return panel(
      label,
      h(
        "div",
        { class: "body" },
        c,
        h(
          "div",
          { class: "hint" },
          "Now: " + now + (unit ? " " + unit : "") + ". Last hour, one point every 10 seconds.",
        ),
      ),
    );
  }

  async function pagePerformance() {
    const [m, jobs] = await Promise.all([api("GET", "/api/metrics"), api("GET", "/api/jobs")]);
    const n = m.now;
    const note = h("div");
    const jobAction = async (id, action) => {
      try {
        await api("POST", "/api/jobs/" + encodeURIComponent(id) + "/" + action);
        if (action === "run") flash(note, "ok", "Started. Refresh to see the result.");
        else route();
      } catch (ex) {
        flash(note, "error", ex.message);
      }
    };
    return h(
      "div",
      null,
      panel(
        "System",
        kv([
          ["Operating system", n.os],
          ["Java", n.java],
          ["Processors", n.processors],
          ["Load average", n.load >= 0 ? n.load.toFixed(2) : "Not available"],
          ["Memory (heap)", n.heapUsedMB + " MB used of " + n.heapMaxMB + " MB"],
          [
            "Disk (data folder)",
            Math.round(n.diskFreeMB / 1024) + " GB free of " + Math.round(n.diskTotalMB / 1024) + " GB",
          ],
        ]),
      ),
      h(
        "div",
        { class: "grid" },
        chart(m.series, "clients", "Connected clients", ""),
        chart(m.series, "messagesPerSecond", "Messages routed", "per second"),
        chart(m.series, "heapMB", "Memory in use", "MB"),
        chart(m.series, "load", "System load", ""),
      ),
      panel(
        "Background jobs",
        h(
          "div",
          { class: "body flush" },
          note,
          table(
            [
              ["Job", (r) => r.name],
              ["Runs", (r) => r.every],
              ["Last run", (r) => (r.lastRun ? fmtTime(r.lastRun) : "Not yet")],
              ["Took", (r) => (r.runs ? r.durationMs + " ms" : ""), "num"],
              [
                "Result",
                (r) =>
                  r.running
                    ? "Running"
                    : r.error
                      ? h("span", { class: "status-alert" }, r.error)
                      : r.runs
                        ? h("span", { class: "status-on" }, "OK")
                        : "",
              ],
              [
                "",
                (r) => [
                  h("button", { onclick: () => jobAction(r.id, "run") }, "Run now"),
                  " ",
                  h(
                    "button",
                    { onclick: () => jobAction(r.id, r.paused ? "resume" : "pause") },
                    r.paused ? "Resume" : "Pause",
                  ),
                ],
              ],
            ],
            jobs,
            "No background jobs.",
          ),
        ),
      ),
      h("p", null, btn("refresh", "Refresh", { onclick: route })),
    );
  }

  async function start() {
    if (publicScreen()) return;
    try {
      me = await api("GET", "/api/me");
    } catch (ex) {
      if (ex.message !== "signed out") renderLogin();
      return;
    }
    try {
      status = await api("GET", "/api/status");
    } catch (ex) {
      status = null;
    }
    try {
      pluginPages = await api("GET", "/api/plugin-pages");
    } catch (ex) {
      pluginPages = [];
    }
    renderShell();
    route();
    connectCalls();
    const started = status ? status.started : null;
    clearInterval(timer);
    timer = setInterval(async () => {
      try {
        status = await api("GET", "/api/status");
        if (started && status.started !== started) {
          location.reload();
          return;
        }
        updateToolbar();
      } catch (ex) {
        // The next refresh tries again when the server is briefly unreachable.
      }
    }, PAGE_REFRESH_MS);
  }

  window.addEventListener("hashchange", () => {
    if (!me) {
      if (!publicScreen()) renderLogin();
      return;
    }
    route();
  });
  start();
})();
