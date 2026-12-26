import { flash, h, message } from "./dom.js";
import { api, session, signInEvents } from "./session.js";
import { app, applyTheme, theme, themeToggle } from "./theme.js";

function loginFrame(...content) {
  clearInterval(session.statusTimer);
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

export function renderLogin(note) {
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
          await signInEvents.signedIn();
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
            await signInEvents.signedIn();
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

/** Whether the address is a link from an email, which opens the same way for someone who is signed in. */
export function isMailedLink() {
  return /^#\/(reset|verify)\/./.test(location.hash);
}

/** Shows a screen that works without signing in, returning true when the address asked for one. */
export function publicScreen() {
  const [id, arg] = location.hash.replace(/^#\//, "").split("/");
  if (id === "reset" && arg) {
    renderReset(arg);
    return true;
  }
  if (id === "verify" && arg) {
    renderVerify(arg);
    return true;
  }
  if (session.me) return false;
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
