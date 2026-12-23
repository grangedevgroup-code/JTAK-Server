import { btn, field, flash, h, kv, panel } from "../dom.js";
import { route } from "../router.js";
import { api } from "../session.js";

export async function telegramPanel() {
  const [st, cfg] = await Promise.all([api("GET", "/api/telegram"), api("GET", "/api/config")]);
  const telegram = cfg.telegram || {};
  const note = h("div");
  const chk = (v, d) => h("input", { type: "checkbox", checked: v === undefined ? d : !!v });
  const on = chk(telegram.enabled, false),
    chat = chk(telegram.chat, true),
    alerts = chk(telegram.alerts, true),
    locs = chk(telegram.locations, true);
  const token = h("input", {
    type: "password",
    autocomplete: "new-password",
    placeholder: st.running || telegram.enabled ? "unchanged" : "123456:ABC-DEF",
  });
  const chatId = h("input", { type: "text", value: telegram.chatId || "", placeholder: "-1001234567890" });
  const group = h("input", { type: "text", value: telegram.group || "", placeholder: "Every group" });
  let state = "Off";
  if (st.running) {
    state = h("span", { class: "status-on" }, "Running" + (st.bot ? " as @" + st.bot : ""));
  } else if (telegram.enabled) {
    state = "Not running, check the token and chat id";
  }
  return panel(
    "Telegram",
    h(
      "div",
      { class: "body" },
      note,
      h(
        "p",
        null,
        "Connects one Telegram group to TAK through a bot. Chat to All Chat Rooms and alerts go to Telegram, and Telegram messages and shared locations come back as GeoChat and map markers. Create the bot with @BotFather, add it to the group, and turn off its privacy mode so it can read messages.",
      ),
      kv([
        ["Status", state],
        ["Messages in", st.received],
        ["Messages out", st.sent],
        st.error ? ["Last error", st.error] : null,
      ]),
      h(
        "form",
        {
          class: "fields",
          onsubmit: async (e) => {
            e.preventDefault();
            const c = JSON.parse(JSON.stringify(cfg));
            c.telegram = Object.assign({}, telegram, {
              enabled: on.checked,
              chatId: chatId.value.trim(),
              group: group.value.trim(),
              chat: chat.checked,
              alerts: alerts.checked,
              locations: locs.checked,
            });
            if (token.value.trim()) c.telegram.token = token.value.trim();
            try {
              await api("PUT", "/api/config", c);
              route();
            } catch (ex) {
              flash(note, "error", ex.message);
            }
          },
        },
        field("Bridge", h("label", { class: "check" }, on, " Turned on")),
        field("Bot token", token, "From @BotFather."),
        field("Chat id", chatId, "The group's id. Group ids start with -100."),
        field(
          "TAK group",
          group,
          "Only this group's traffic goes to Telegram, and Telegram traffic goes only to it. Empty means everyone.",
        ),
        field(
          "Send",
          h(
            "span",
            null,
            h("label", { class: "check" }, chat, " Chat"),
            " ",
            h("label", { class: "check" }, alerts, " Alerts"),
            " ",
            h("label", { class: "check" }, locs, " Accept shared locations"),
          ),
        ),
        h(
          "div",
          { class: "actions" },
          h("button", { class: "primary", type: "submit" }, "Save"),
          " ",
          btn("Send a test message", {
            onclick: async () => {
              try {
                await api("POST", "/api/telegram");
                flash(note, "ok", "Test message sent.");
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          }),
        ),
      ),
    ),
  );
}
