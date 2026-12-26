import { btn, field, flash, h, panel } from "../dom.js";
import { api, changeConfig } from "../session.js";

export async function pageRetention() {
  const cfg = await api("GET", "/api/config");
  const note = h("div");
  const hd = h("input", { type: "number", min: 0, value: cfg.retention.historyDays });
  const save = h("input", { type: "checkbox", checked: cfg.retention.saveHistory });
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
              try {
                await changeConfig(cfg, (c) => {
                  c.retention.saveHistory = save.checked;
                  c.retention.historyDays = Number(hd.value);
                  c.retention.fileDays = Number(fd.value);
                });
                flash(note, "ok", "Retention policy saved. It runs every hour.");
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field("Save message history", save, "Turning this off keeps what is already saved."),
          field("Keep message history (days)", hd, "0 keeps history forever."),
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
