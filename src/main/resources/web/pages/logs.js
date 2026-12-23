import { btn, flash, h, panel, table } from "../dom.js";
import { fmtSize, fmtTime } from "../format.js";
import { route } from "../router.js";
import { LIVE_REFRESH_MS, api } from "../session.js";

// Widths of the level and source columns in a copied log, in characters.
const LOG_COLUMN_CHARS = { level: 7, source: 14 };

export async function pageLogs() {
  const pre = h("pre", { class: "log" });
  let last = 0;
  const load = async () => {
    const lines = await api("GET", "/api/logs?after=" + last);
    const atEnd = pre.scrollTop + pre.clientHeight >= pre.scrollHeight - 4;
    for (const l of lines) {
      last = l.seq;
      pre.append(
        h(
          "span",
          { class: l.level },
          fmtTime(l.time) +
            "  " +
            l.level.padEnd(LOG_COLUMN_CHARS.level) +
            " " +
            l.source.padEnd(LOG_COLUMN_CHARS.source) +
            " " +
            l.message +
            "\n",
        ),
      );
    }
    if (atEnd) pre.scrollTop = pre.scrollHeight;
  };
  await load();
  const poll = setInterval(() => {
    if (!document.body.contains(pre)) {
      clearInterval(poll);
      return;
    }
    load().catch(() => clearInterval(poll));
  }, LIVE_REFRESH_MS);
  return h("div", null, panel("Recent server events", h("div", { class: "body flush" }, pre)), await clientLogsPanel());
}

async function clientLogsPanel() {
  const list = await api("GET", "/Marti/ErrorLog");
  const note = h("div");
  list.sort((a, b) => String(b.time).localeCompare(String(a.time)));
  return panel(
    list.length + " device log(s)",
    h(
      "div",
      { class: "body flush" },
      note,
      table(
        [
          ["Device", (r) => r.callsign || r.uid],
          ["Client", (r) => [r.platform, r.majorVersion, r.minorVersion].filter(Boolean).join(" ")],
          ["File", (r) => h("a", { href: "/Marti/ErrorLog?id=" + encodeURIComponent(r.id) }, r.filename)],
          ["Size", (r) => fmtSize(r.size), "num"],
          ["Received", (r) => fmtTime(r.time)],
          [
            "",
            (r) =>
              btn("Delete", {
                class: "danger",
                onclick: async () => {
                  if (!confirm("Delete this log from " + (r.callsign || r.uid) + "?")) return;
                  try {
                    await api("DELETE", "/Marti/ErrorLog?id=" + encodeURIComponent(r.id));
                    route();
                  } catch (ex) {
                    flash(note, "error", ex.message);
                  }
                },
              }),
          ],
        ],
        list,
        "No device has sent a log. ATAK sends its logs from Settings, Support, Upload logs.",
      ),
    ),
    list.length
      ? h(
          "p",
          { class: "actions" },
          btn("Download all", {
            onclick: () => {
              location.href = "/Marti/ErrorLog?id=ALL";
            },
          }),
        )
      : null,
  );
}
