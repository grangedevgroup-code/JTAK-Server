import { btn, flash, h, panel, table } from "../dom.js";
import { fmtTime } from "../format.js";
import { route } from "../router.js";
import { api } from "../session.js";

export async function pageIssuedTokens() {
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
                  : btn("Revoke", {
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
