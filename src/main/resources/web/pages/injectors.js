import { btn, field, flash, h, panel, table } from "../dom.js";
import { route } from "../router.js";
import { api } from "../session.js";

export async function pageInjectors() {
  const list = (await api("GET", "/Marti/api/injectors/cot/uid")).data || [];
  const note = h("div");
  const uid = h("input", { type: "text", required: true, maxlength: 200 });
  const xml = h("textarea", {
    rows: 5,
    required: true,
    maxlength: 8192,
    class: "mono",
    placeholder: '<__video url="rtsp://camera/stream"/>',
  });
  return h(
    "div",
    null,
    note,
    panel(
      list.length + " injector(s)",
      h(
        "div",
        { class: "body flush" },
        table(
          [
            ["Device UID", (r) => r.uid, "mono"],
            ["Added to every message", (r) => h("code", null, r.toInject)],
            [
              "",
              (r) =>
                btn("Delete", {
                  class: "danger",
                  onclick: async () => {
                    if (!confirm("Stop adding this element to messages from " + r.uid + "?")) return;
                    try {
                      await api(
                        "DELETE",
                        "/Marti/api/injectors/cot/uid?" + new URLSearchParams({ uid: r.uid, toInject: r.toInject }),
                      );
                      route();
                    } catch (ex) {
                      flash(note, "error", ex.message);
                    }
                  },
                }),
            ],
          ],
          list,
          "No injectors. An injector adds an XML element to every message one device sends.",
        ),
      ),
    ),
    panel(
      "Add an injector",
      h(
        "div",
        { class: "body" },
        h(
          "form",
          {
            class: "fields",
            onsubmit: async (e) => {
              e.preventDefault();
              try {
                await api("POST", "/Marti/api/injectors/cot/uid", {
                  uid: uid.value.trim(),
                  toInject: xml.value.trim(),
                });
                route();
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field("Device UID", uid, "The UID of the device whose messages get the element."),
          field("XML element", xml, "One element, added to the detail of each message from that device."),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Add")),
        ),
      ),
    ),
  );
}
