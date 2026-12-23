import { btn, field, flash, h, panel, table } from "../dom.js";
import { fmtSize, fmtTime } from "../format.js";
import { route } from "../router.js";
import { api } from "../session.js";

const PROFILE_TYPES = [
  ["CONNECTION", "Sent when a device connects"],
  ["ENROLLMENT", "Sent when a device enrolls"],
  ["TOOL", "Fetched by one ATAK tool"],
];

export async function pageProfiles() {
  const parts = location.hash.replace(/^#\//, "").split("/");
  if (parts[1]) return pageProfile(decodeURIComponent(parts.slice(1).join("/")));
  const list = (await api("GET", "/Marti/api/device/profile")).data || [];
  const groups = await api("GET", "/api/groups").catch(() => []);
  const note = h("div");
  const name = h("input", { type: "text", maxlength: 128, required: true });
  const type = h(
    "select",
    null,
    PROFILE_TYPES.map(([v, t]) => h("option", { value: v }, t)),
  );
  const tool = h("input", { type: "text", maxlength: 80, placeholder: "for example gps" });
  const gsel = h(
    "select",
    { multiple: true, size: Math.min(5, Math.max(2, groups.length)) },
    groups.map((g) => h("option", { value: g.name }, g.name)),
  );
  return h(
    "div",
    null,
    note,
    panel(
      list.length + " profile(s)",
      h(
        "div",
        { class: "body flush" },
        table(
          [
            ["Name", (r) => h("a", { href: "#/profiles/" + encodeURIComponent(r.name) }, r.name)],
            [
              "When",
              (r) => {
                if (r.type === "TOOL") return "Tool " + r.tool;
                const when = [];
                if (r.applyOnConnect) when.push("On connect");
                if (r.applyOnEnrollment) when.push("On enrollment");
                return when.join(", ") || "Never";
              },
            ],
            ["Groups", (r) => (r.groupNames || []).join(", ") || "Everyone"],
            ["Status", (r) => (r.active ? "Active" : "Off")],
            ["Changed", (r) => fmtTime(r.updated)],
          ],
          list,
          "No device profiles. A profile sends files such as preferences, maps or certificates to devices.",
        ),
      ),
    ),
    panel(
      "Create a profile",
      h(
        "div",
        { class: "body" },
        h(
          "form",
          {
            class: "fields",
            onsubmit: async (e) => {
              e.preventDefault();
              const qs = new URLSearchParams({ type: type.value });
              if (type.value === "TOOL") qs.set("tool", tool.value.trim());
              for (const o of gsel.selectedOptions) qs.append("group", o.value);
              try {
                await api("POST", "/Marti/api/device/profile/" + encodeURIComponent(name.value.trim()) + "?" + qs);
                location.hash = "#/profiles/" + encodeURIComponent(name.value.trim());
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field("Name", name),
          field("Type", type),
          field("Tool", tool, "Only for tool profiles."),
          field("Groups", gsel, "Devices in these groups get the profile. Leave empty for everyone."),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Create profile")),
        ),
      ),
    ),
  );
}

async function pageProfile(name) {
  const base = "/Marti/api/device/profile/" + encodeURIComponent(name);
  const p = (await api("GET", base)).data;
  const files = (await api("GET", base + "/files")).data || [];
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
  const pick = h("input", { type: "file", required: true });
  const active = h("input", { type: "checkbox", checked: p.active });
  const onConnect = h("input", { type: "checkbox", checked: p.applyOnConnect });
  const onEnroll = h("input", { type: "checkbox", checked: p.applyOnEnrollment });
  const profileType = { TOOL: "Tool " + p.tool, ENROLLMENT: "Enrollment" }[p.type] || "Connection";
  return h(
    "div",
    null,
    h("p", { class: "back" }, h("a", { href: "#/profiles" }, "All profiles")),
    note,
    panel(
      p.name,
      h(
        "div",
        { class: "body" },
        h(
          "form",
          {
            class: "fields",
            onsubmit: (e) => {
              e.preventDefault();
              act(
                () =>
                  api("PUT", base, {
                    active: active.checked,
                    applyOnConnect: onConnect.checked,
                    applyOnEnrollment: onEnroll.checked,
                  }),
                "Profile saved.",
              );
            },
          },
          field("Type", profileType),
          field("Groups", (p.groupNames || []).join(", ") || "Everyone"),
          field("Active", active),
          p.type === "TOOL" ? null : field("Send on connect", onConnect),
          p.type === "TOOL" ? null : field("Send on enrollment", onEnroll),
          h(
            "div",
            { class: "actions" },
            h("button", { class: "primary", type: "submit" }, "Save"),
            " ",
            files.length
              ? btn("Download as data package", {
                  onclick: () => {
                    location.href = base + "/missionpackage";
                  },
                })
              : null,
            " ",
            btn("Delete profile", {
              class: "danger",
              onclick: () =>
                confirm("Delete the profile " + p.name + " and its files?") &&
                act(async () => {
                  await api("DELETE", base);
                  location.hash = "#/profiles";
                }),
            }),
          ),
        ),
      ),
    ),
    panel(
      files.length + " file(s)",
      h(
        "div",
        { class: "body flush" },
        table(
          [
            ["Name", (f) => h("a", { href: base + "/file/" + f.id }, f.name)],
            ["Size", (f) => fmtSize(f.size), "num"],
            [
              "",
              (f) =>
                btn("Remove", {
                  class: "danger",
                  onclick: () => act(() => api("DELETE", base + "/file/" + f.id), "File removed."),
                }),
            ],
          ],
          files,
          "No files yet. Add ATAK preference files (.pref), maps, or anything a device should receive.",
        ),
        h(
          "div",
          { class: "body" },
          h(
            "form",
            {
              class: "inline",
              onsubmit: (e) => {
                e.preventDefault();
                const f = pick.files[0];
                if (!f) return;
                act(async () => {
                  const r = await fetch(base + "/file?filename=" + encodeURIComponent(f.name), {
                    method: "PUT",
                    credentials: "same-origin",
                    body: f,
                  });
                  if (!r.ok) throw new Error((await r.text()) || "upload failed (" + r.status + ")");
                }, "File added.");
              },
            },
            pick,
            " ",
            h("button", { type: "submit" }, "Add file"),
          ),
        ),
      ),
    ),
  );
}
