import { btn, field, flash, h, panel, table } from "../dom.js";
import { fmtTime } from "../format.js";
import { route } from "../router.js";
import { api } from "../session.js";

export async function pageMapLayers() {
  const list = (await api("GET", "/Marti/api/maplayers/all")).data || [];
  const note = h("div");
  const name = h("input", { type: "text", required: true, maxlength: 200 });
  const url = h("input", { type: "url", required: true, placeholder: "https://tile.example.com/{z}/{x}/{y}.png" });
  const type = h(
    "select",
    null,
    ["XYZ", "WMS", "WMTS", "KML"].map((t) => h("option", { value: t }, t)),
  );
  const desc = h("input", { type: "text", maxlength: 500 });
  const minZ = h("input", { type: "number", min: 0, max: 24, value: 0 });
  const maxZ = h("input", { type: "number", min: 0, max: 24, value: 19 });
  const def = h("input", { type: "checkbox" });
  const save = async (layer, change) => {
    try {
      await api("PUT", "/Marti/api/maplayers", Object.assign({}, layer, change));
      route();
    } catch (ex) {
      flash(note, "error", ex.message);
    }
  };
  return h(
    "div",
    null,
    note,
    panel(
      list.length + " map layer(s)",
      h(
        "div",
        { class: "body flush" },
        table(
          [
            ["Name", (r) => r.name],
            ["Type", (r) => r.type || ""],
            ["Address", (r) => r.url, "mono"],
            ["Zoom", (r) => (r.minZoom ?? "") + " to " + (r.maxZoom ?? ""), "num"],
            [
              "Default",
              (r) =>
                h(
                  "label",
                  { class: "check tap" },
                  h("input", {
                    type: "radio",
                    name: "deflayer",
                    checked: !!r.defaultLayer,
                    "aria-label": "Default layer",
                    onchange: () => save(r, { defaultLayer: true }),
                  }),
                ),
            ],
            [
              "Enabled",
              (r) =>
                h(
                  "label",
                  { class: "check tap" },
                  h("input", {
                    type: "checkbox",
                    checked: r.enabled !== false,
                    "aria-label": "Enabled",
                    onchange: (e) => save(r, { enabled: e.target.checked }),
                  }),
                ),
            ],
            ["Modified", (r) => fmtTime(r.modifiedTime)],
            [
              "",
              (r) =>
                btn("Delete", {
                  class: "danger",
                  onclick: async () => {
                    if (!confirm("Delete the map layer " + r.name + "?")) return;
                    try {
                      await api("DELETE", "/Marti/api/maplayers/" + encodeURIComponent(r.uid));
                      route();
                    } catch (ex) {
                      flash(note, "error", ex.message);
                    }
                  },
                }),
            ],
          ],
          list,
          "No map layers. Map layers here are offered to clients and shown on the situation map.",
        ),
      ),
    ),
    panel(
      "Add a map layer",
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
                await api("POST", "/Marti/api/maplayers", {
                  name: name.value.trim(),
                  url: url.value.trim(),
                  type: type.value,
                  description: desc.value.trim(),
                  minZoom: Number(minZ.value),
                  maxZoom: Number(maxZ.value),
                  defaultLayer: def.checked,
                  enabled: true,
                });
                route();
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field("Name", name),
          field("Address", url, "For XYZ use {z}, {x} and {y}."),
          field("Type", type),
          field("Description", desc),
          field("Lowest zoom", minZ),
          field("Highest zoom", maxZ),
          field("Default", h("label", { class: "check" }, def, " Make this the default layer")),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Add")),
        ),
      ),
    ),
  );
}
