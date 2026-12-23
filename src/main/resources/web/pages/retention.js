import { btn, field, flash, h, panel } from "../dom.js";
import { api } from "../session.js";

export async function pageRetention() {
  const cfg = await api("GET", "/api/config");
  const note = h("div");
  const hd = h("input", { type: "number", min: 0, value: cfg.retention.historyDays });
  const fd = h("input", { type: "number", min: 0, value: cfg.retention.fileDays });
  return h(
    "div",
    null,
    note,
    panel(
      "Retention policy",
      h(
        "div",
        { class: "body" },
        h(
          "form",
          {
            class: "fields",
            onsubmit: async (e) => {
              e.preventDefault();
              const c = JSON.parse(JSON.stringify(cfg));
              c.retention.historyDays = Number(hd.value);
              c.retention.fileDays = Number(fd.value);
              try {
                await api("PUT", "/api/config", c);
                flash(note, "ok", "Retention policy saved. It runs every hour.");
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field("Keep message history (days)", hd, "0 turns history off."),
          field("Keep data packages (days)", fd, "0 keeps files until they expire or are deleted."),
          h(
            "div",
            { class: "actions" },
            h("button", { class: "primary", type: "submit" }, "Save"),
            " ",
            btn("Run now", {
              onclick: async () => {
                const r = await api("POST", "/api/retention/run");
                flash(note, "ok", "Retention ran. " + r.filesRemoved + " file(s) removed.");
              },
            }),
          ),
        ),
      ),
    ),
  );
}
