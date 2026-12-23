import { btn, field, flash, h, panel, table } from "../dom.js";
import { fmtTime } from "../format.js";
import { route } from "../router.js";
import { api, session } from "../session.js";

function xmlText(node, name) {
  const c = node.getElementsByTagName(name)[0];
  return c ? c.textContent.trim() : "";
}

export async function pageChecklists() {
  const parse = (s) => new DOMParser().parseFromString(s, "application/xml");
  const active = Array.from(
    parse(await api("GET", "/Marti/api/excheck/checklist/active")).getElementsByTagName("checklistDetails"),
  );
  const template = (await api("GET", "/Marti/api/missions/exchecktemplates")).data[0];
  const note = h("div");
  const act = async (fn, ok) => {
    try {
      await fn();
      if (ok) flash(note, "ok", ok);
      route();
    } catch (ex) {
      flash(note, "error", ex.message);
    }
  };
  const name = h("input", { type: "text", maxlength: 200, required: true });
  const csv = h("input", { type: "file", accept: ".csv,.xml,text/csv,application/xml", required: true });
  return h(
    "div",
    null,
    note,
    panel(
      active.length + " running checklist(s)",
      h(
        "div",
        { class: "body flush" },
        table(
          [
            [
              "Name",
              (d) =>
                h(
                  "a",
                  {
                    href: "/Marti/api/excheck/checklist/" + encodeURIComponent(xmlText(d, "uid")) + "/status",
                    target: "_blank",
                    rel: "noopener",
                  },
                  xmlText(d, "name"),
                ),
            ],
            ["Description", (d) => xmlText(d, "description")],
            ["Started by", (d) => xmlText(d, "creatorCallsign") || xmlText(d, "creatorUid")],
            ["Started", (d) => fmtTime(xmlText(d, "startTime"))],
            [
              "",
              (d) =>
                btn("Stop", {
                  class: "danger",
                  onclick: () =>
                    confirm("Stop the checklist " + xmlText(d, "name") + "? Its tasks are deleted.") &&
                    act(
                      () => api("POST", "/Marti/api/excheck/" + encodeURIComponent(xmlText(d, "uid")) + "/stop"),
                      "Checklist stopped.",
                    ),
                }),
            ],
          ],
          active,
          "No checklists are running. ATAK users start them from a template in the ExCheck tool.",
        ),
      ),
    ),
    panel(
      (template.contents || []).length + " template(s)",
      h(
        "div",
        { class: "body flush" },
        table(
          [
            [
              "Name",
              (r) =>
                h(
                  "a",
                  {
                    href: "/Marti/api/excheck/template/" + encodeURIComponent(r.data.uid),
                    target: "_blank",
                    rel: "noopener",
                  },
                  (r.data.keywords || [])[0] || r.data.uid,
                ),
            ],
            ["Description", (r) => (r.data.keywords || [])[1] || ""],
            ["Author", (r) => r.data.submitter],
            ["Saved", (r) => fmtTime(r.timestamp)],
            [
              "",
              (r) =>
                btn("Delete", {
                  class: "danger",
                  onclick: () =>
                    confirm("Delete this template?") &&
                    act(
                      () => api("DELETE", "/Marti/api/excheck/template/" + encodeURIComponent(r.data.uid)),
                      "Template deleted.",
                    ),
                }),
            ],
          ],
          template.contents || [],
          "No templates.",
        ),
      ),
    ),
    panel(
      "Upload a template",
      h(
        "div",
        { class: "body" },
        h(
          "p",
          { class: "hint" },
          "A CSV template has a header row of column names, a row of column formats, then one row per task. An ExCheck XML checklist also works.",
        ),
        h(
          "form",
          {
            class: "fields",
            onsubmit: (e) => {
              e.preventDefault();
              const f = csv.files[0];
              if (!f) return;
              act(async () => {
                const r = await fetch(
                  "/Marti/api/excheck/template?clientUid=JTAK-WEB-" +
                    encodeURIComponent(session.me.name) +
                    "&name=" +
                    encodeURIComponent(name.value.trim()),
                  {
                    method: "POST",
                    credentials: "same-origin",
                    headers: {
                      "Content-Type": f.name.toLowerCase().endsWith(".xml") ? "application/xml" : "text/csv",
                    },
                    body: f,
                  },
                );
                if (!r.ok) throw new Error((await r.text()) || "upload failed (" + r.status + ")");
              }, "Template saved.");
            },
          },
          field("Name", name),
          field("File", csv),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Upload template")),
        ),
      ),
    ),
  );
}
