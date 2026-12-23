import { flash, h, panel } from "../dom.js";
import { fmtTime } from "../format.js";
import { api, session } from "../session.js";
import { telegramPanel } from "./telegram.js";

const LOG_REFRESH_MS = 4000;

const SCROLL_SLACK_PX = 20;

export async function pageChat() {
  const log = h("div", { class: "chat-log" });
  const seen = new Set();
  const add = (m) => {
    if (seen.has(m.uid)) return;
    seen.add(m.uid);
    const none = log.querySelector(".empty");
    if (none) none.remove();
    const atEnd = log.scrollTop + log.clientHeight >= log.scrollHeight - SCROLL_SLACK_PX;
    log.append(
      h(
        "div",
        { class: "chat-msg" },
        h("div", { class: "chat-meta" }, h("b", null, m.from || "Unknown"), " to ", m.to, ", ", fmtTime(m.time)),
        h("div", null, m.text),
      ),
    );
    if (atEnd) log.scrollTop = log.scrollHeight;
  };
  log.append(h("div", { class: "empty" }, "No messages in the last 24 hours."));
  const load = async () => (await api("GET", "/api/chat?hours=24")).forEach(add);
  await load();
  const contacts = await api("GET", "/api/chat/contacts");
  const to = h(
    "select",
    null,
    h("option", { value: "" }, "All Chat Rooms"),
    contacts.map((c) => h("option", { value: c.uid }, c.callsign)),
  );
  const text = h("input", { type: "text", maxlength: 4000, autocomplete: "off", class: "chat-input" });
  const note = h("div");
  const wanted = decodeURIComponent(location.hash.split("/")[2] || "");
  if (contacts.some((c) => c.uid === wanted)) to.value = wanted;
  else if (wanted) flash(note, "notice", "That device is not connected, so this message would go to all chat rooms.");
  const poll = setInterval(() => {
    if (!document.body.contains(log)) {
      clearInterval(poll);
      return;
    }
    load().catch(() => clearInterval(poll));
  }, LOG_REFRESH_MS);
  setTimeout(() => {
    log.scrollTop = log.scrollHeight;
  }, 0);
  return h(
    "div",
    null,
    panel("Messages", h("div", { class: "body flush" }, log)),
    panel(
      "Send a message",
      h(
        "div",
        { class: "body" },
        note,
        h(
          "form",
          {
            class: "chat-form",
            onsubmit: async (e) => {
              e.preventDefault();
              if (!text.value.trim()) return;
              try {
                add(await api("POST", "/api/chat", { toUid: to.value, text: text.value }));
                text.value = "";
                note.replaceChildren();
                log.scrollTop = log.scrollHeight;
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          h("label", null, "To "),
          to,
          " ",
          text,
          " ",
          h("button", { class: "primary", type: "submit" }, "Send"),
        ),
        h("p", { class: "hint" }, "Messages go to TAK devices as GeoChat from " + session.me.name + "."),
      ),
    ),
    session.me.admin ? await telegramPanel() : null,
  );
}
