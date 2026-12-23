import { btn, field, flash, h, panel, table } from "../dom.js";
import { fmtSize } from "../format.js";
import { route } from "../router.js";
import { api } from "../session.js";

export async function takPluginsPanel(act) {
  const all = ((await api("GET", "/Marti/api/plugins/info/all").catch(() => ({ data: [] }))).data || []).filter(
    (p) => "interceptor" in p,
  );
  const kind = (p) => {
    const kinds = [];
    if (p.interceptor) kinds.push("Interceptor");
    else if (p.sender) kinds.push("Sender");
    if (p.receiver) kinds.push("Receiver");
    return kinds.join(", ");
  };
  const toggle = (p, on) =>
    act(
      () => api("POST", "/Marti/api/plugins/info/enabled?" + new URLSearchParams({ name: p.className, status: on })),
      p.name + (on ? " started." : " stopped."),
    );
  return panel(
    all.length + " TAK Server plugin(s)",
    h(
      "div",
      { class: "body" },
      table(
        [
          ["Plugin", (p) => p.name],
          ["Class", (p) => p.className, "mono"],
          ["Version", (p) => p.version || ""],
          ["Kind", kind],
          [
            "State",
            (p) => {
              if (p.started) return "Running";
              return p.exceptionMessage ? "Failed: " + p.exceptionMessage : "Stopped";
            },
          ],
          [
            "",
            (p) =>
              p.started
                ? btn("Stop", { onclick: () => toggle(p, false) })
                : h("button", { type: "button", class: "primary", onclick: () => toggle(p, true) }, "Start"),
          ],
        ],
        all,
        "No TAK Server plugins are loaded.",
      ),
      h(
        "p",
        { class: "hint" },
        "Plugins built for the official TAK Server run in the JTAK plugin host. Unzip jtak-plugin-host into the plugins folder of the data folder, put plugin jars in plugins/tak-plugins/lib and their settings in plugins/tak-plugins/conf/plugins, then run this on the server computer:",
      ),
      h("pre", { class: "mono" }, "jtak plugin add tak-plugins --admin -- java -jar jtak-plugin-host.jar"),
    ),
  );
}

export async function pageAtakPlugins() {
  const list = await api("GET", "/api/plugins");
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
  const pick = h("input", { type: "file", accept: ".apk,application/vnd.android.package-archive", required: true });
  const atak = h("input", { type: "text", maxlength: 64, placeholder: "Any version" });
  const desc = h("input", { type: "text", maxlength: 300 });
  const onEnroll = h("input", { type: "checkbox" });
  const onConnect = h("input", { type: "checkbox" });
  const repo = location.origin + "/api/packages";
  return h(
    "div",
    null,
    note,
    panel(
      list.length + " plugin(s)",
      h(
        "div",
        { class: "body flush" },
        table(
          [
            ["Name", (r) => h("a", { href: "/api/packages/" + encodeURIComponent(r.file) }, r.name)],
            ["Package", (r) => r.package, "mono"],
            ["Version", (r) => r.version + (r.revision ? " (" + r.revision + ")" : "")],
            ["ATAK", (r) => r.atakVersion || "Any"],
            ["Size", (r) => fmtSize(r.size), "num"],
            [
              "Sent with",
              (r) =>
                [r.enrollment ? "enrollment" : "", r.connection ? "connection" : ""].filter(Boolean).join(", ") ||
                "Nothing",
            ],
            [
              "",
              (r) =>
                btn("Remove", {
                  class: "danger",
                  onclick: () =>
                    confirm("Remove " + r.name + " from the repository?") &&
                    act(() => api("DELETE", "/api/plugins/" + encodeURIComponent(r.id)), "Removed."),
                }),
            ],
          ],
          list,
          "No ATAK plugins yet.",
        ),
      ),
    ),
    panel(
      "Add a plugin",
      h(
        "div",
        { class: "body" },
        h(
          "form",
          {
            class: "fields",
            onsubmit: (e) => {
              e.preventDefault();
              const f = pick.files[0];
              if (!f) return;
              const qs = new URLSearchParams({
                file: f.name,
                atakVersion: atak.value.trim(),
                description: desc.value.trim(),
                enrollment: onEnroll.checked,
                connection: onConnect.checked,
              });
              act(async () => {
                const r = await fetch("/api/plugins?" + qs, {
                  method: "POST",
                  credentials: "same-origin",
                  headers: { "Content-Type": "application/vnd.android.package-archive" },
                  body: f,
                });
                if (!r.ok) throw new Error((await r.text()) || "upload failed (" + r.status + ")");
              }, "Plugin added.");
            },
          },
          field("APK file", pick, "The package name, version and minimum Android version are read from the APK."),
          field("ATAK version", atak, "Leave empty to offer it to every ATAK version."),
          field("Description", desc),
          field("Send on enrollment", onEnroll),
          field("Send on connect", onConnect),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Upload")),
        ),
      ),
    ),
    panel(
      "Point ATAK at this repository",
      h(
        "div",
        { class: "body" },
        h(
          "p",
          null,
          "In ATAK open Settings, Tool Preferences, Package Management, Edit, and set the update server to:",
        ),
        h("pre", { class: "mono" }, repo),
        h(
          "p",
          { class: "hint" },
          "ATAK reads product.infz from that address and lists the plugins above as available or updatable.",
        ),
      ),
    ),
  );
}
