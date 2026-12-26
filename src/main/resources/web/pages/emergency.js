import { btn, field, flash, h, panel, table } from "../dom.js";
import { fmtPos, fmtTime } from "../format.js";
import { route } from "../router.js";
import { api, requireAccepted, session } from "../session.js";

export async function pageEmergency() {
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
                session.me.admin
                  ? btn("Stop repeating", {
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
    session.me.admin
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
                  try {
                    const r = await fetch("/Marti/api/repeater/period", {
                      method: "POST",
                      credentials: "same-origin",
                      body: secs.value,
                    });
                    await requireAccepted(r);
                    flash(note, "ok", "Alerts now repeat every " + secs.value + " seconds.");
                  } catch (ex) {
                    flash(note, "error", ex.message);
                  }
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
