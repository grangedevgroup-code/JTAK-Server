import { field, flash, h, panel, table } from "../dom.js";
import { fmtSize, fmtTime } from "../format.js";
import { route } from "../router.js";
import { api } from "../session.js";

export async function pageDataPackages() {
  const list = await api("GET", "/api/files");
  list.sort((a, b) => String(b.submissionTime).localeCompare(String(a.submissionTime)));
  return h("div", null, filesPanel(list), await uploadPanel());
}

async function uploadPanel() {
  const cfg = await api("GET", "/files/api/config");
  const note = h("div");
  const file = h("input", { type: "file", required: true });
  const limit = h("input", { type: "number", min: 1, max: 100000, value: cfg.uploadSizeLimit });
  return panel(
    "Upload",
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
            const f = file.files[0];
            if (!f) return;
            try {
              const r = await fetch("/api/files?" + new URLSearchParams({ name: f.name }), {
                method: "POST",
                credentials: "same-origin",
                headers: { "Content-Type": f.type || "application/octet-stream" },
                body: f,
              });
              if (!r.ok) throw new Error((await r.text()) || "upload failed");
              route();
            } catch (ex) {
              flash(note, "error", ex.message);
            }
          },
        },
        field(
          "File",
          file,
          "A data package (.zip) or any other file. Uploads are limited to " + cfg.uploadSizeLimit + " MB.",
        ),
        h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Upload")),
      ),
      h(
        "form",
        {
          class: "fields",
          onsubmit: async (e) => {
            e.preventDefault();
            try {
              const r = await fetch("/files/api/config", {
                method: "POST",
                credentials: "same-origin",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify({ uploadSizeLimit: Number(limit.value) }),
              });
              if (!r.ok) throw new Error((await r.text()) || "save failed");
              route();
            } catch (ex) {
              flash(note, "error", ex.message);
            }
          },
        },
        field("Upload limit (MB)", limit, "The largest file a device or this page can upload."),
        h("div", { class: "actions" }, h("button", { type: "submit" }, "Save limit")),
      ),
    ),
  );
}

function filesPanel(list) {
  return panel(
    list.length + " file(s)",
    h(
      "div",
      { class: "body flush" },
      table(
        [
          ["Name", (r) => h("a", { href: "/Marti/sync/content?hash=" + encodeURIComponent(r.hash) }, r.name || r.uid)],
          ["Size", (r) => fmtSize(r.size), "num"],
          ["Type", (r) => r.mimeType],
          ["Tool", (r) => r.tool],
          ["Submitted by", (r) => r.submitter],
          ["Submitted", (r) => fmtTime(r.submissionTime)],
          ["Groups", (r) => (r.groups || []).join(", ")],
          [
            "",
            (r) =>
              h(
                "button",
                {
                  class: "danger",
                  onclick: async () => {
                    if (!confirm("Delete " + (r.name || r.uid) + "?")) return;
                    await api("DELETE", "/api/files/" + encodeURIComponent(r.uid));
                    route();
                  },
                },
                "Delete",
              ),
          ],
        ],
        list,
        "No data packages have been uploaded.",
      ),
    ),
  );
}
