import { btn, field, flash, h, panel, table } from "../dom.js";
import { fmtAgo, fmtTime } from "../format.js";
import { route } from "../router.js";
import { api, session } from "../session.js";

export async function pageTokens() {
  const list = await api("GET", "/api/tokens" + (session.me.admin ? "?all=1" : ""));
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
            session.me.admin ? ["User", (r) => r.user] : null,
            ["Created", (r) => fmtTime(r.created)],
            ["Expires", (r) => (r.expires ? fmtTime(r.expires) : "Never")],
            ["Last used", (r) => (r.lastUsed ? fmtAgo(r.lastUsed) : "Never")],
            [
              "",
              (r) =>
                btn("Revoke", {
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
