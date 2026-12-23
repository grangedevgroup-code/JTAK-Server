import { field, flash, h, panel } from "../dom.js";
import { api } from "../session.js";

export async function pageSettings() {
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
