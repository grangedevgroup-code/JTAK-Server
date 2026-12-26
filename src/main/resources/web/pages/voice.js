import { btn, field, flash, h, kv, message, panel, table } from "../dom.js";
import { fmtTime } from "../format.js";
import { route } from "../router.js";
import { api, changeConfig, session } from "../session.js";
import { DEFAULT_PORT, MAX_PORT } from "../units.js";

const DEFAULT_VOICE_USERS = 200;

async function voiceSettingsPanel() {
  const cfg = await api("GET", "/api/config");
  const voice = cfg.voice || {};
  const note = h("div");
  const on = h("input", { type: "checkbox", checked: voice.enabled === undefined ? true : !!voice.enabled });
  const port = h("input", { type: "number", min: 1, max: MAX_PORT, value: voice.port || DEFAULT_PORT.voice });
  const guests = h("input", { type: "checkbox", checked: !!voice.anonymous });
  const max = h("input", { type: "number", min: 1, max: 5000, value: voice.maxUsers || DEFAULT_VOICE_USERS });
  const welcome = h("input", {
    type: "text",
    value: voice.welcome || "",
    placeholder: "Welcome to " + (cfg.name || "JTAK Server") + " voice.",
  });
  return panel(
    "Voice settings",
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
              await changeConfig(cfg, (next) => {
                next.voice = Object.assign({}, next.voice, {
                  enabled: on.checked,
                  port: Number(port.value) || DEFAULT_PORT.voice,
                  anonymous: guests.checked,
                  maxUsers: Number(max.value) || DEFAULT_VOICE_USERS,
                  welcome: welcome.value.trim(),
                });
              });
              route();
            } catch (ex) {
              flash(note, "error", ex.message);
            }
          },
        },
        field("Voice server", h("label", { class: "check" }, on, " Turned on")),
        field("Port", port, "TCP and UDP. Mumble's standard port is 64738."),
        field(
          "Guests",
          h("label", { class: "check" }, guests, " Let people without an account join with a name only"),
          "Guests get the anonymous group's channel.",
        ),
        field("Most users", max),
        field("Welcome message", welcome),
        h("div", { class: "actions" }, h("button", { class: "primary" }, "Save")),
      ),
    ),
  );
}

export async function pageVoice() {
  const v = await api("GET", "/api/voice");
  const out = h("div");
  out.append(
    h(
      "p",
      null,
      "Push-to-talk radio for TAK teams. Mumble on computers and Mumla on Android, including TAK voice plugins, sign in with the same user name and password as TAK. Each group has its own channel, and only its members can enter it.",
    ),
  );
  if (!v.enabled) {
    out.append(
      message(
        "notice",
        "The voice server is off." + (session.me.admin ? " Turn it on below." : " Ask an administrator to turn it on."),
      ),
    );
  } else {
    out.append(
      panel(
        "Connect",
        kv([
          ["Server", h("span", { class: "mono" }, v.address)],
          ["Port", String(v.port)],
          ["Sign in with", "Your TAK user name and password" + (v.anonymous ? ", or any name as a guest" : "")],
          ["Link", h("a", { href: v.url }, v.url)],
          ["Voice packets relayed", String(v.packets)],
        ]),
      ),
    );
    out.append(
      panel(
        "On voice now",
        table(
          [
            ["Name", (r) => h("b", null, r.name)],
            ["Channel", (r) => r.channel || "Root"],
            [
              "Muted",
              (r) => {
                if (r.deafened) return "Deafened";
                return r.muted ? "Muted" : "";
              },
            ],
            ["Since", (r) => fmtTime(r.since)],
            ["Address", (r) => r.remote, "mono"],
            [
              "",
              (r) =>
                session.me.admin
                  ? h(
                      "button",
                      {
                        class: "danger",
                        onclick: async () => {
                          if (!confirm("Disconnect " + r.name + " from voice?")) return;
                          await api("DELETE", "/api/voice/users/" + r.session);
                          route();
                        },
                      },
                      "Disconnect",
                    )
                  : "",
            ],
          ],
          v.users || [],
          "Nobody is on voice.",
        ),
        btn("Refresh", { onclick: route }),
      ),
    );
  }
  if (session.me.admin) out.append(await voiceSettingsPanel());
  return out;
}
