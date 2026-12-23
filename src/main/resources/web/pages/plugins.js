import { btn, field, flash, h, panel } from "../dom.js";
import { route } from "../router.js";
import { api } from "../session.js";
import { takPluginsPanel } from "./atakplugins.js";

export async function pagePlugins() {
  const list = await api("GET", "/api/server-plugins");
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
  const out = h("div", null, note);
  if (!list.length) {
    out.append(
      panel(
        "No server plugins",
        h(
          "div",
          { class: "body" },
          h(
            "p",
            null,
            "A server plugin is a program the server starts, keeps running and gives its own API token. For safety, only someone signed in to the server computer can add one:",
          ),
          h("pre", { class: "mono" }, "jtak plugin add NAME -- COMMAND [ARGS...]"),
          h(
            "p",
            { class: "hint" },
            "Put the plugin's files in the plugins/NAME folder of the data folder. It appears here within a few seconds.",
          ),
        ),
      ),
    );
    out.append(await takPluginsPanel(act));
    return out;
  }
  for (const p of list) {
    const logs = h("pre", { class: "log logbox" }, "");
    const showLogs = async () => {
      try {
        logs.textContent =
          (await api("GET", "/api/server-plugins/" + encodeURIComponent(p.name) + "/logs")).join("\n") ||
          "No output yet.";
        logs.scrollTop = logs.scrollHeight;
      } catch (ex) {
        logs.textContent = ex.message;
      }
    };
    let state;
    if (p.state === "running") {
      state = h("span", { class: "status-ok" }, "Running");
    } else if (p.state === "disabled") {
      state = h("span", { class: "muted" }, "Off");
    } else {
      state = h("span", { class: "status-alert" }, p.state === "restarting" ? "Restarting" : p.state);
    }
    const restartText = String(p.restarts) + (p.lastExit ? ", last: " + p.lastExit : "");
    const inputs = {};
    const form = (p.schema || []).length
      ? h(
          "form",
          {
            class: "fields",
            onsubmit: (e) => {
              e.preventDefault();
              const body = {};
              for (const [k, el] of Object.entries(inputs))
                body[k] = el.type === "checkbox" ? String(el.checked) : el.value;
              act(
                () => api("PUT", "/api/server-plugins/" + encodeURIComponent(p.name) + "/settings", body),
                "Settings saved. The plugin restarts with them.",
              );
            },
          },
          (p.schema || []).flatMap((s) => {
            const v = (p.settings || {})[s.key] || "";
            let el;
            if (s.type === "select")
              el = h(
                "select",
                null,
                (s.options || []).map((o) => h("option", { value: o, selected: o === v }, o)),
              );
            else if (s.type === "bool") el = h("input", { type: "checkbox", checked: v === "true" });
            else
              el = h("input", {
                type: { secret: "password", number: "number" }[s.type] || "text",
                value: v,
                step: "any",
                autocomplete: "off",
              });
            inputs[s.key] = el;
            return field(s.label || s.key, el, s.help || s.description || "");
          }),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save settings")),
        )
      : null;
    out.append(
      panel(
        p.name + (p.version ? " " + p.version : ""),
        h(
          "div",
          { class: "body" },
          p.description ? h("p", null, p.description) : null,
          h(
            "dl",
            { class: "facts" },
            h("dt", null, "State"),
            h("dd", null, state, p.pid ? h("span", { class: "muted" }, " process " + p.pid) : null),
            h("dt", null, "Command"),
            h("dd", { class: "mono" }, [p.command].concat(p.args || []).join(" ")),
            h("dt", null, "Folder"),
            h("dd", { class: "mono" }, p.dir),
            h("dt", null, "Account"),
            h(
              "dd",
              null,
              "plugin-" +
                p.name.toLowerCase() +
                (p.admin ? " (administrator)" : "") +
                ((p.groups || []).length ? ", groups " + p.groups.join(", ") : ""),
            ),
            p.restarts ? h("dt", null, "Restarts") : null,
            p.restarts ? h("dd", null, restartText) : null,
          ),
          h(
            "div",
            { class: "actions" },
            p.enabled
              ? btn("Turn off", {
                  onclick: () =>
                    act(
                      () => api("POST", "/api/server-plugins/" + encodeURIComponent(p.name) + "/disable"),
                      p.name + " turned off.",
                    ),
                })
              : h(
                  "button",
                  {
                    type: "button",
                    class: "primary",
                    onclick: () =>
                      act(
                        () => api("POST", "/api/server-plugins/" + encodeURIComponent(p.name) + "/enable"),
                        p.name + " turned on.",
                      ),
                  },
                  "Turn on",
                ),
            " ",
            p.enabled
              ? btn("Restart", {
                  onclick: () =>
                    act(
                      () => api("POST", "/api/server-plugins/" + encodeURIComponent(p.name) + "/restart"),
                      p.name + " restarted.",
                    ),
                })
              : null,
            " ",
            btn("Show output", { onclick: showLogs }),
            " ",
            p.url && p.enabled ? h("a", { class: "button", href: "#/plugin-" + p.name }, "Open page") : null,
          ),
          form ? h("h3", null, "Settings") : null,
          form,
          logs,
        ),
      ),
    );
  }
  out.append(await takPluginsPanel(act));
  out.append(
    h("p", { class: "hint" }, "Add or remove plugins on the server computer with jtak plugin add and jtak plugin del."),
  );
  return out;
}
