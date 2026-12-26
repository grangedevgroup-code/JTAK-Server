import { field, flash, h, panel, table } from "../dom.js";
import { commaList, fmtTime } from "../format.js";
import { route } from "../router.js";
import { api, changesSaver, session } from "../session.js";

export async function pageUsers() {
  const [list, groups] = await Promise.all([api("GET", "/api/users"), api("GET", "/api/groups")]);
  const note = h("div");
  const name = h("input", { type: "text", autocomplete: "off" });
  const passwordInput = h("input", { type: "password", autocomplete: "new-password" });
  const admin = h("input", { type: "checkbox" });
  const groupsInput = () =>
    h("input", {
      type: "text",
      placeholder: groups
        .map((g) => g.name)
        .slice(0, 3)
        .join(", "),
    });
  const groupsIn = groupsInput();
  const groupsOut = groupsInput();
  const form = { name, passwordInput, admin, groupsIn, groupsOut, edited: "", saveChanges: null };

  return h("div", null, accountsPanel(list, note, form), editAccountPanel(note, form), invitePanel());
}

function rightsIn({ admin, groupsIn, groupsOut }) {
  return [{ admin: admin.checked }, { inGroups: commaList(groupsIn.value) }, { outGroups: commaList(groupsOut.value) }];
}

function sendAccount({ name, passwordInput }, rights) {
  return api("POST", "/api/users", Object.assign({ name: name.value.trim(), password: passwordInput.value }, rights));
}

function accountsPanel(list, note, form) {
  const { name, passwordInput, admin, groupsIn, groupsOut } = form;
  const edit = (u) => {
    name.value = u.name;
    passwordInput.value = "";
    admin.checked = u.admin;
    groupsIn.value = u.inGroups.join(", ");
    groupsOut.value = u.outGroups.join(", ");
    form.edited = u.name;
    form.saveChanges = changesSaver(
      () => rightsIn(form),
      (changes) => sendAccount(form, changes),
    );
    flash(note, "notice", "Editing " + u.name + ". Leave the password empty to keep it.");
    name.focus();
  };
  return panel(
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
          ["State", accountState],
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
              r.name === session.me.name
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
  );
}

function editAccountPanel(note, form) {
  const { name, passwordInput, admin, groupsIn, groupsOut } = form;
  const save = async (e) => {
    e.preventDefault();
    try {
      if (form.edited === name.value.trim()) await form.saveChanges();
      else await sendAccount(form, Object.assign({}, ...rightsIn(form)));
      route();
    } catch (ex) {
      flash(note, "error", ex.message);
    }
  };
  return panel(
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
        field("Groups (in)", groupsIn, "Groups this account sends to, comma separated."),
        field(
          "Groups (out)",
          groupsOut,
          "Groups this account receives from. A new account with both empty gets the default groups.",
        ),
        field("Administrator", admin),
        h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save account")),
      ),
    ),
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
            for (const g of commaList(groups.value)) q.append("group", g);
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

function accountState(account) {
  const alert = (text) => h("span", { class: "status-alert" }, text);
  if (account.pending === "verify") return alert("Email not confirmed");
  if (account.pending === "approval") return alert("Waiting for approval");
  if (account.disabled) return alert("Disabled");
  return h("span", { class: "status-on" }, "Active");
}
