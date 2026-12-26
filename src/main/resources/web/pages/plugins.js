import { btn, field, h, panel } from "../dom.js";
import { actionRunner } from "../router.js";
import { api } from "../session.js";
import { takPluginsPanel } from "./atakplugins.js";

export async function pagePlugins() {
  const list = await api("GET", "/api/server-plugins");
  const note = h("div");
  const act = actionRunner(note);
  const out = h("div", null, note);
  if (!list.length) {
    out.append(noPluginsPanel(), await takPluginsPanel(act));
    return out;
  }
  for (const p of list) out.append(pluginPanel(p, act));
  out.append(await takPluginsPanel(act));
  out.append(
    h("p", { class: "hint" }, "Add or remove plugins on the server computer with jtak plugin add and jtak plugin del."),
  );
  return out;
}

function noPluginsPanel() {
  return panel(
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
  );
}

function pluginPanel(p, act) {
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
  const restartText = String(p.restarts) + (p.lastExit ? ", last: " + p.lastExit : "");
  const form = (p.schema || []).length ? settingsForm(p, act) : null;
  return panel(
    p.name + (p.version ? " " + p.version : ""),
    h(
      "div",
      { class: "body" },
      p.description ? h("p", null, p.description) : null,
      h(
        "dl",
        { class: "facts" },
        h("dt", null, "State"),
        h("dd", null, pluginState(p.state), p.pid ? h("span", { class: "muted" }, " process " + p.pid) : null),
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
      pluginButtons(p, act, showLogs),
      form ? h("h3", null, "Settings") : null,
      form,
      logs,
    ),
  );
}

function pluginState(state) {
  if (state === "running") return h("span", { class: "status-ok" }, "Running");
  if (state === "disabled") return h("span", { class: "muted" }, "Off");
  return h("span", { class: "status-alert" }, state === "restarting" ? "Restarting" : state);
}

function pluginButtons(p, act, showLogs) {
  const base = "/api/server-plugins/" + encodeURIComponent(p.name);
  return h(
    "div",
    { class: "actions" },
    p.enabled
      ? btn("Turn off", {
          onclick: () => act(() => api("POST", base + "/disable"), p.name + " turned off."),
        })
      : btn("Turn on", {
          class: "primary",
          onclick: () => act(() => api("POST", base + "/enable"), p.name + " turned on."),
        }),
    " ",
    p.enabled
      ? btn("Restart", {
          onclick: () => act(() => api("POST", base + "/restart"), p.name + " restarted."),
        })
      : null,
    " ",
    btn("Show output", { onclick: showLogs }),
    " ",
    p.url && p.enabled ? h("a", { class: "button", href: "#/plugin-" + p.name }, "Open page") : null,
  );
}

function settingsForm(p, act) {
  const inputs = {};
  return h(
    "form",
    {
      class: "fields",
      onsubmit: (e) => {
        e.preventDefault();
        const body = {};
        for (const [k, el] of Object.entries(inputs)) {
          const value = el.type === "checkbox" ? String(el.checked) : el.value;
          // A value that is saved already may have been changed by someone else meanwhile, so it is not sent again.
          if (value !== (p.settings || {})[k]) body[k] = value;
        }
        act(
          () => api("PUT", "/api/server-plugins/" + encodeURIComponent(p.name) + "/settings", body),
          "Settings saved. The plugin restarts with them.",
        );
      },
    },
    p.schema.map((setting) => {
      const input = settingInput(setting, (p.settings || {})[setting.key] || "");
      inputs[setting.key] = input;
      return field(setting.label || setting.key, input, setting.help || setting.description || "");
    }),
    h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save settings")),
  );
}

function settingInput(setting, value) {
  if (setting.type === "select") {
    const choices = (setting.options || []).map((option) =>
      h("option", { value: option, selected: option === value }, option),
    );
    return h("select", null, choices);
  }
  if (setting.type === "bool") return h("input", { type: "checkbox", checked: value === "true" });
  const type = { secret: "password", number: "number" }[setting.type] || "text";
  return h("input", { type: type, value: value, step: "any", autocomplete: "off" });
}
