import { callNote, callSettingsPanel, connectCalls, renderCallList, startCall } from "../calls.js";
import { h, kv, message, panel } from "../dom.js";
import { api, session } from "../session.js";

export async function pageCalls() {
  const info = await api("GET", "/api/calls");
  const out = h("div");
  out.append(
    h(
      "p",
      null,
      "Encrypted voice and video calls with anyone in your groups who has this dashboard open, on computers and phones. Calls go directly between devices, or through this server's relay when networks block that.",
    ),
  );
  if (!info.enabled)
    out.append(message("notice", "Calls are turned off." + (session.me.admin ? " Turn them on below." : "")));
  else if (!window.isSecureContext)
    out.append(
      message(
        "notice",
        "Open the dashboard over HTTPS to make calls. Browsers only allow the camera and microphone on secure pages.",
      ),
    );
  if (info.enabled) {
    const list = h("div", { id: "call_list", class: "call-list" });
    renderCallList(list);
    out.append(
      panel(
        "Online now",
        list,
        h(
          "button",
          {
            type: "button",
            class: "primary",
            onclick: () => {
              const to = [...document.querySelectorAll("#call_list input:checked")].map((x) => x.value);
              if (!to.length) {
                callNote("Tick the people to call first.");
                return;
              }
              startCall(to, true);
            },
          },
          "Group call",
        ),
      ),
    );
    connectCalls();
  }
  if (session.me.admin) {
    out.append(
      panel(
        "Relay",
        kv([
          [
            "Status",
            info.relay
              ? h("span", { class: "status-on" }, "UDP port " + info.turnPort)
              : h("span", { class: "status-off" }, "Off"),
          ],
          [
            "Relay addresses",
            (info.ice || []).length
              ? h("span", { class: "mono" }, info.ice[1].urls.join(", "))
              : "None for this address. Open the dashboard by its network address or set the relay address.",
          ],
        ]),
      ),
      await callSettingsPanel(),
    );
  }
  return out;
}
