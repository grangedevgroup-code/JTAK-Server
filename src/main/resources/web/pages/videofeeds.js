import { btn, field, flash, h, panel, table } from "../dom.js";
import { route } from "../router.js";
import { api } from "../session.js";

export async function pageVideoFeeds() {
  const list = await api("GET", "/api/video");
  const note = h("div");
  const url = h("input", { type: "text", required: true, placeholder: "rtsp://camera.local:554/stream" });
  const alias = h("input", { type: "text", maxlength: 200 });
  const lat = h("input", { type: "text", inputmode: "decimal" });
  const lon = h("input", { type: "text", inputmode: "decimal" });
  return h(
    "div",
    null,
    note,
    panel(
      list.length + " video feed(s)",
      h(
        "div",
        { class: "body flush" },
        table(
          [
            ["Name", (r) => r.feed.alias],
            ["Address", (r) => r.url, "mono"],
            ["Owner", (r) => r.feed.owner || ""],
            ["Groups", (r) => (r.feed.groups || []).join(", ") || "Everyone"],
            [
              "",
              (r) =>
                h(
                  "span",
                  null,
                  btn("Send to devices", {
                    onclick: async () => {
                      try {
                        await api("POST", "/api/video/" + encodeURIComponent(r.feed.uuid) + "/share");
                        flash(note, "ok", r.feed.alias + " was sent to every device in its groups.");
                      } catch (ex) {
                        flash(note, "error", ex.message);
                      }
                    },
                  }),
                  " ",
                  btn("Delete", {
                    class: "danger",
                    onclick: async () => {
                      if (!confirm("Delete the video feed " + r.feed.alias + "?")) return;
                      try {
                        await api("DELETE", "/api/video/" + encodeURIComponent(r.feed.uuid));
                        route();
                      } catch (ex) {
                        flash(note, "error", ex.message);
                      }
                    },
                  }),
                ),
            ],
          ],
          list,
          "No video feeds. Feeds added here appear in the video list of ATAK, iTAK and WinTAK.",
        ),
      ),
    ),
    panel(
      "Add a video feed",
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
                await api("POST", "/api/video", {
                  url: url.value.trim(),
                  alias: alias.value.trim(),
                  latitude: lat.value.trim(),
                  longitude: lon.value.trim(),
                });
                route();
              } catch (ex) {
                flash(note, "error", ex.message);
              }
            },
          },
          field("Address", url, "rtsp, rtsps, rtmp, srt, udp, rtp, http or https."),
          field("Name", alias, "Optional. The address is used when empty."),
          field("Latitude", lat, "Optional camera position."),
          field("Longitude", lon),
          h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Add")),
        ),
      ),
    ),
  );
}
