import { field, flash, h, panel, table } from "../dom.js";
import { route } from "../router.js";
import { api } from "../session.js";

export async function pageGroups() {
  const list = await api("GET", "/api/groups");
  const note = h("div");
  const name = h("input", { type: "text" });
  const desc = h("input", { type: "text" });
  return h(
    "div",
    null,
    panel(
      list.length + " group(s)",
      h(
        "div",
        { class: "body flush" },
        table(
          [
            ["Group", (r) => r.name],
            ["Description", (r) => r.description],
            ["Members", (r) => r.members, "num"],
            [
              "",
              (r) =>
                h(
                  "button",
                  {
                    class: "danger",
                    onclick: async () => {
                      if (!confirm("Delete the group " + r.name + "?")) return;
                      try {
                        await api("DELETE", "/api/groups/" + encodeURIComponent(r.name));
                        route();
                      } catch (ex) {
                        flash(note, "error", ex.message);
                      }
                    },
                  },
                  "Delete",
                ),
            ],
          ],
          list,
        ),
      ),
    ),
    panel(
      "Add a group",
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
                await api("POST", "/api/groups", { name: name.value.trim(), description: desc.value });
                route();
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field("Name", name),
          field("Description", desc),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Add group")),
        ),
      ),
    ),
  );
}
