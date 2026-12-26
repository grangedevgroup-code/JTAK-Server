import { btn, flash, h, kv, panel, table } from "../dom.js";
import { fmtBytes } from "../format.js";
import { announce, route } from "../router.js";
import { api } from "../session.js";

export async function pageDatabase() {
  const s = await api("GET", "/api/storage");
  const note = h("div");
  const total = s.stores.reduce((a, r) => a + r.bytes, 0);
  return h(
    "div",
    null,
    note,
    panel(
      "Storage",
      h(
        "div",
        { class: "body" },
        kv([
          ["Data folder", h("span", { class: "mono" }, s.dataDir)],
          ["Latest events kept", String(s.cotEvents)],
          ["Record stores", fmtBytes(total)],
          ["Free disk space", fmtBytes(s.diskFree) + " of " + fmtBytes(s.diskTotal)],
        ]),
        h(
          "p",
          { class: "actions" },
          btn("Compact record stores", {
            onclick: async () => {
              try {
                const r = await api("POST", "/api/storage/compact");
                await route();
                announce("ok", r.compacted + " store(s) compacted.");
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          }),
        ),
        h(
          "div",
          { class: "hint" },
          "Compacting rewrites each store without deleted and replaced records. JTAK keeps its data in files, so there is no database server to set up.",
        ),
      ),
    ),
    panel(
      s.stores.length + " record store(s)",
      h(
        "div",
        { class: "body flush" },
        table(
          [
            ["Store", (r) => r.name, "mono"],
            ["Records", (r) => (r.records < 0 ? "not loaded" : String(r.records)), "num"],
            ["Size on disk", (r) => fmtBytes(r.bytes), "num"],
          ],
          s.stores,
          "No record stores.",
        ),
      ),
    ),
    panel(
      "Folders",
      h(
        "div",
        { class: "body flush" },
        table(
          [
            ["Folder", (r) => r.name, "mono"],
            ["Files", (r) => String(r.files), "num"],
            ["Size", (r) => fmtBytes(r.bytes), "num"],
          ],
          s.folders,
          "No folders.",
        ),
      ),
    ),
  );
}
