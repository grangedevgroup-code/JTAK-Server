import { btn, field, h, panel, table } from "../dom.js";
import { saveFile } from "../download.js";
import { fmtPos, fmtTime } from "../format.js";
import { api } from "../session.js";
import { MS_PER_DAY } from "../units.js";

export async function pageSearch() {
  const pad = (n) => String(n).padStart(2, "0");
  const local = (d) =>
    d.getFullYear() +
    "-" +
    pad(d.getMonth() + 1) +
    "-" +
    pad(d.getDate()) +
    "T" +
    pad(d.getHours()) +
    ":" +
    pad(d.getMinutes());
  const from = h("input", { type: "datetime-local", value: local(new Date(Date.now() - MS_PER_DAY)) });
  const to = h("input", { type: "datetime-local" });
  const type = h("input", { type: "text", placeholder: "a-f, b-t-f, ..." });
  const callsign = h("input", { type: "text" });
  const uid = h("input", { type: "text" });
  const results = h("div", null, h("div", { class: "empty" }, "Run a search to see results."));
  const qs = () => {
    const p = new URLSearchParams({ limit: "1000" });
    // The server shortens a longer search to the days it allows, so this asks for all of them.
    p.set("from", new Date(from.value || 0).toISOString());
    if (to.value) p.set("to", new Date(to.value).toISOString());
    if (type.value.trim()) p.set("type", type.value.trim());
    if (callsign.value.trim()) p.set("callsign", callsign.value.trim());
    if (uid.value.trim()) p.set("uid", uid.value.trim());
    return p;
  };
  const exp = (fmt) => () => {
    const p = qs();
    p.set("format", fmt);
    p.set("limit", "20000");
    return saveFile("/api/cot/export?" + p);
  };
  return h(
    "div",
    null,
    panel(
      "Search",
      h(
        "div",
        { class: "body" },
        h(
          "form",
          {
            class: "fields",
            onsubmit: async (e) => {
              e.preventDefault();
              const rows = await api("GET", "/api/cot/search?" + qs());
              results.replaceChildren(
                table(
                  [
                    ["Time", (r) => fmtTime(r.time)],
                    ["Callsign", (r) => r.callsign],
                    ["Type", (r) => r.type, "mono"],
                    ["Position", (r) => fmtPos(r.lat, r.lon), "mono"],
                    ["UID", (r) => r.uid, "mono"],
                  ],
                  rows,
                  "No messages match.",
                ),
              );
            },
          },
          field("From", from, "One search covers up to 31 days. Empty searches all 31."),
          field("To", to, "Empty searches up to the newest one."),
          field("Type starts with", type, "CoT type prefix. a-f is friendly units, b-t-f is chat."),
          field("Callsign contains", callsign),
          field("UID", uid),
          h(
            "div",
            { class: "actions" },
            h("button", { class: "primary", type: "submit" }, "Search"),
            " ",
            btn("KML tracks", { onclick: exp("kml") }),
            " ",
            btn("CoT XML", { onclick: exp("xml") }),
            " ",
            btn("CSV", { onclick: exp("csv") }),
          ),
        ),
      ),
    ),
    panel("Results", h("div", { class: "body flush" }, results)),
  );
}
