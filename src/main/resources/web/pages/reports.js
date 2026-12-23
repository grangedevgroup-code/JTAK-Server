import { btn, flash, h, panel, table } from "../dom.js";
import { fmtTime } from "../format.js";
import { route } from "../router.js";
import { api } from "../session.js";

export async function pageReports() {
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
                btn("Delete", {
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
