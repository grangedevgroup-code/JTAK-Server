import { h, panel, table } from "../dom.js";
import { fmtPos, fmtTime } from "../format.js";
import { api } from "../session.js";

export async function pageDevices() {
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
