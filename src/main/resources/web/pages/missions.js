import { field, flash, h, panel, table } from "../dom.js";
import { fmtTime } from "../format.js";
import { api } from "../session.js";
import { pageMission } from "./mission.js";
import { MISSION_ROLES, missionPath, roleName } from "./missionroles.js";

export async function pageMissions() {
  const parts = location.hash.replace(/^#\//, "").split("/");
  if (parts[1]) return pageMission(decodeURIComponent(parts.slice(1).join("/")));
  const res = await api("GET", "/Marti/api/missions?passwordProtected=true");
  const list = res.data || [];
  const groups = await api("GET", "/api/groups").catch(() => []);
  const note = h("div");
  const name = h("input", { type: "text", maxlength: 255, required: true });
  const desc = h("input", { type: "text", maxlength: 500 });
  const groupSel = h(
    "select",
    { multiple: true, size: Math.min(5, Math.max(2, groups.length)) },
    groups.map((g) => h("option", { value: g.name }, g.name)),
  );
  const role = h(
    "select",
    null,
    MISSION_ROLES.slice(0, 2).map(([v, t]) => h("option", { value: v }, t)),
  );
  const invite = h("input", { type: "checkbox" });
  const passwordInput = h("input", { type: "password", autocomplete: "new-password" });
  return h(
    "div",
    null,
    note,
    panel(
      list.length + " mission(s)",
      h(
        "div",
        { class: "body flush" },
        table(
          [
            ["Name", (r) => h("a", { href: "#/missions/" + encodeURIComponent(r.name) }, r.name)],
            ["Description", (r) => r.description],
            ["Items", (r) => String((r.uids || []).length), "num"],
            ["Files", (r) => String((r.contents || []).length), "num"],
            ["Groups", (r) => (r.groups || []).join(", ")],
            ["Default role", (r) => roleName(r.defaultRole)],
            [
              "Access",
              (r) =>
                [r.passwordProtected ? "Password" : null, r.inviteOnly ? "Invite only" : null]
                  .filter(Boolean)
                  .join(", ") || "Open",
            ],
            ["Created", (r) => fmtTime(r.createTime)],
          ],
          list,
          "No missions yet. ATAK users create them under Data Sync, or create one below.",
        ),
      ),
    ),
    panel(
      "Create a mission",
      h(
        "div",
        { class: "body" },
        h(
          "form",
          {
            class: "fields",
            onsubmit: async (e) => {
              e.preventDefault();
              const qs = new URLSearchParams({
                description: desc.value.trim(),
                defaultRole: role.value,
                inviteOnly: invite.checked,
              });
              for (const o of groupSel.selectedOptions) qs.append("groups", o.value);
              if (passwordInput.value) qs.set("password", passwordInput.value);
              try {
                await api("PUT", missionPath(name.value.trim()) + "?" + qs);
                location.hash = "#/missions/" + encodeURIComponent(name.value.trim());
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field("Name", name),
          field("Description", desc),
          field("Groups", groupSel, "Members of these groups can see the mission. Leave empty for your own groups."),
          field("Default role", role, "The role people get when they subscribe."),
          field("Invite only", invite, "Only invited people can subscribe."),
          field("Password", passwordInput, "Optional. Subscribers must enter it."),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Create mission")),
        ),
      ),
    ),
  );
}
