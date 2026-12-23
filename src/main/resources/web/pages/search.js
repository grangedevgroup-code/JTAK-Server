import { btn, field, h, panel, table } from "../dom.js";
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
  const now = new Date();
  const from = h("input", { type: "datetime-local", value: local(new Date(now - MS_PER_DAY)) });
  const to = h("input", { type: "datetime-local", value: local(now) });
  const type = h("input", { type: "text", placeholder: "a-f, b-t-f, ..." });
  const callsign = h("input", { type: "text" });
  const uid = h("input", { type: "text" });
  const results = h("div", null, h("div", { class: "empty" }, "Run a search to see results."));
  const qs = () => {
    const p = new URLSearchParams({
      from: new Date(from.value).toISOString(),
      to: new Date(to.value).toISOString(),
      limit: "1000",
    });
    if (type.value.trim()) p.set("type", type.value.trim());
    if (callsign.value.trim()) p.set("callsign", callsign.value.trim());
    if (uid.value.trim()) p.set("uid", uid.value.trim());
    return p;
  };
  const exp = (fmt) => () => {
    const p = qs();
    p.set("format", fmt);
    p.set("limit", "20000");
    location.href = "/api/cot/export?" + p;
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
          field("From", from),
          field("To", to),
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
