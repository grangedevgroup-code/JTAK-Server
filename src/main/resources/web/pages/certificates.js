import { h, panel, table } from "../dom.js";
import { fmtTime } from "../format.js";
import { route } from "../router.js";
import { api } from "../session.js";

export async function pageCertificates() {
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
              r.revoked ? h("span", { class: "status-alert" }, "Revoked") : h("span", { class: "status-on" }, "Valid"),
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
