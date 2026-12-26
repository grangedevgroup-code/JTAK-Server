import { field, flash, h, kv, panel } from "../dom.js";
import { route } from "../router.js";
import { api } from "../session.js";

export async function pageAccount() {
  const info = await api("GET", "/api/me");
  // Someone whose name comes from a directory or an identity provider has no account here.
  const acct = await api("GET", "/api/account").catch(() => null);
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

function turnOffTwoStepPanel(acct, note, body) {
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

function twoStepPanel(acct) {
  const note = h("div");
  const body = h("div", { class: "body" }, note);
  if (acct.twoFactor) {
    return turnOffTwoStepPanel(acct, note, body);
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
