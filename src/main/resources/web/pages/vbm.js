import { field, flash, h, panel } from "../dom.js";
import { api, changesSaver } from "../session.js";

export async function pageVbm() {
  const cfg = await api("GET", "/vbm/api/config");
  const note = h("div");
  const on = h("input", { type: "checkbox", checked: cfg.vbmEnabled });
  const sipr = h("input", { type: "checkbox", checked: cfg.sipShVbmEnabled });
  const cls = h("textarea", { rows: 4, value: (cfg.classifications || []).join("\n") });
  const save = changesSaver(
    () => [
      { vbmEnabled: on.checked },
      { sipShVbmEnabled: sipr.checked },
      {
        classifications: cls.value
          .split("\n")
          .map((s) => s.trim())
          .filter(Boolean),
      },
    ],
    (changes) => api("POST", "/vbm/api/config", changes),
  );
  return panel(
    "VBM settings",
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
              await save();
              flash(note, "ok", "Saved.");
            } catch (ex) {
              flash(note, "error", ex.message);
            }
          },
        },
        field(
          "VBM",
          h("label", { class: "check" }, on, " Turn on VBM mode"),
          "Clients that support VBM show the classification banners below.",
        ),
        field("SIPR to SHIPR", h("label", { class: "check" }, sipr, " Allow SIPR to SHIPR traffic"), null),
        field("Classifications", cls, "One per line, from lowest to highest."),
        h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save")),
      ),
    ),
  );
}
