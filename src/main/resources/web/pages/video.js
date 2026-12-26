import { btn, flash, h, kv, panel, table } from "../dom.js";
import { fmtBytes, fmtTime } from "../format.js";
import { route } from "../router.js";
import { api, requireAccepted, session } from "../session.js";

// Live video keeps this many seconds buffered, and jumps ahead when it falls too far behind.
const VIDEO_BUFFER_SECONDS = 30;

const VIDEO_BUFFER_KEEP_SECONDS = 10;

const VIDEO_MAX_LAG_SECONDS = 3;

const VIDEO_CATCH_UP_SECONDS = 0.5;

// Plays a stream's endless fragmented MP4 through Media Source Extensions, staying near the live edge.
function livePlayer(path, codec, note) {
  const video = h("video", { class: "live-video", controls: true, muted: true, autoplay: true, playsinline: true });
  const ctl = new AbortController();
  const mime = 'video/mp4; codecs="' + codec + '"';
  if (!window.MediaSource || !MediaSource.isTypeSupported(mime)) {
    flash(note, "error", "This browser cannot play " + codec + " video. Open the RTSP link in VLC instead.");
    return { el: video, stop: () => {} };
  }
  const ms = new MediaSource();
  video.src = URL.createObjectURL(ms);
  ms.addEventListener("sourceopen", async () => {
    URL.revokeObjectURL(video.src);
    const sb = ms.addSourceBuffer(mime);
    const queue = [];
    const pump = () => {
      if (sb.updating || !queue.length || ms.readyState !== "open") return;
      try {
        if (sb.buffered.length && sb.buffered.end(0) - sb.buffered.start(0) > VIDEO_BUFFER_SECONDS) {
          sb.remove(sb.buffered.start(0), sb.buffered.end(0) - VIDEO_BUFFER_KEEP_SECONDS);
          return;
        }
        sb.appendBuffer(queue.shift());
      } catch (ex) {
        queue.length = 0;
      }
    };
    sb.addEventListener("updateend", () => {
      // The last update may be reported after the video was stopped, when its buffer is gone.
      if (ms.readyState !== "open") return;
      if (sb.buffered.length) {
        const end = sb.buffered.end(sb.buffered.length - 1);
        if (end - video.currentTime > VIDEO_MAX_LAG_SECONDS) video.currentTime = end - VIDEO_CATCH_UP_SECONDS;
      }
      pump();
    });
    try {
      const r = await fetch("/api/video/live/" + path + "/live.mp4", {
        credentials: "same-origin",
        signal: ctl.signal,
      });
      await requireAccepted(r);
      const reader = r.body.getReader();
      for (;;) {
        const { done, value } = await reader.read();
        if (done) break;
        if (!video.isConnected) {
          // A video that is no longer on the page must not hold one of the browser's few connections.
          ctl.abort();
          break;
        }
        queue.push(value);
        pump();
      }
    } catch (ex) {
      if (ex.name !== "AbortError") flash(note, "error", ex.message);
    }
  });
  return {
    el: video,
    stop: () => {
      ctl.abort();
      video.removeAttribute("src");
      video.load();
    },
  };
}

export async function pageVideo() {
  const [v, recs] = await Promise.all([
    api("GET", "/api/video/streams"),
    api("GET", "/api/video/recordings").catch(() => []),
  ]);
  const note = h("div");
  const stage = h("div", { class: "live-stage" });
  let player = null;
  const watch = async (st) => {
    if (player) player.stop();
    note.replaceChildren();
    stage.replaceChildren(h("p", { class: "hint" }, "Waiting for a key frame from " + st.path + "..."));
    const r = await fetch("/api/video/live/" + st.path + "/live.mp4", {
      method: "HEAD",
      credentials: "same-origin",
    }).catch(() => null);
    const codec = r && r.headers.get("X-Codec");
    if (!r || !r.ok || !codec) {
      stage.replaceChildren();
      flash(note, "error", "No picture yet. The stream needs H.264 video and a key frame.");
      return;
    }
    player = livePlayer(st.path, codec, note);
    stage.replaceChildren(h("div", { class: "live-title" }, st.path), player.el);
  };

  if (!v.enabled) {
    return panel(
      "Live video",
      h(
        "div",
        { class: "body" },
        h("p", null, "The video server is off. Turn it on under Settings with an RTSP port, then restart."),
      ),
    );
  }

  const list = liveStreamsPanel(v, note, watch);
  const how = sendVideoPanel(v);
  const recUrl = (m) => "/api/video/recordings/" + m.path + "/" + m.file;
  const recordings = panel(
    "Recordings",
    h(
      "div",
      { class: "body" },
      table(
        [
          ["Stream", (m) => m.path],
          ["Started", (m) => fmtTime(m.start)],
          ["Length", (m) => Math.round(m.duration) + " s"],
          ["Size", (m) => fmtBytes(m.size)],
          ["Picture", (m) => m.width + " x " + m.height],
          [
            "",
            (m) =>
              h(
                "span",
                null,
                btn("Play", {
                  onclick: () => {
                    if (player) player.stop();
                    player = null;
                    stage.replaceChildren(
                      h("div", { class: "live-title" }, m.path + " " + fmtTime(m.start)),
                      h("video", { class: "live-video", controls: true, autoplay: true, src: recUrl(m) }),
                    );
                  },
                }),
                " ",
                h("a", { class: "button", href: recUrl(m) + "?download=1" }, "Download"),
                " ",
                session.me.admin
                  ? btn("Delete", {
                      class: "danger",
                      onclick: async () => {
                        if (!confirm("Delete this recording?")) return;
                        try {
                          await api("DELETE", recUrl(m));
                          route();
                        } catch (ex) {
                          flash(note, "error", ex.message);
                        }
                      },
                    })
                  : null,
              ),
          ],
        ],
        recs,
        "No recordings. Press Record on a live stream, or turn on recording for some paths under Settings.",
      ),
    ),
  );
  return h("div", null, stage, list, recordings, how);
}

function liveStreamsPanel(v, note, watch) {
  const copy = async (text) => {
    try {
      await navigator.clipboard.writeText(text);
      flash(note, "ok", "Copied " + text);
    } catch (ex) {
      flash(note, "notice", text);
    }
  };
  const recordButton = (st) =>
    btn(st.recording ? "Stop recording" : "Record", {
      onclick: async () => {
        try {
          await api(st.recording ? "DELETE" : "POST", "/api/video-record/" + st.path);
          route();
        } catch (ex) {
          flash(note, "error", ex.message);
        }
      },
    });
  return panel(
    "Live streams",
    h(
      "div",
      { class: "body" },
      note,
      table(
        [
          ["Path", (st) => st.path],
          ["From", (st) => st.publisher || "anonymous"],
          ["Video", (st) => (st.codecs || []).join(", ")],
          ["Watching", (st) => st.readers],
          ["Since", (st) => fmtTime(st.started)],
          [
            "",
            (st) =>
              h(
                "span",
                null,
                st.browser ? btn("Watch", { class: "primary", onclick: () => watch(st) }) : null,
                " ",
                btn("Copy RTSP link", { onclick: () => copy(st.rtsp) }),
                " ",
                session.me.admin ? recordButton(st) : null,
                " ",
                session.me.admin
                  ? btn("Stop", {
                      class: "danger",
                      onclick: async () => {
                        if (!confirm("Stop " + st.path + " and disconnect its camera?")) return;
                        try {
                          await api("DELETE", "/api/video/streams/" + st.path);
                          route();
                        } catch (ex) {
                          flash(note, "error", ex.message);
                        }
                      },
                    })
                  : null,
              ),
          ],
        ],
        v.streams || [],
        "No stream is live. Send one from a camera, drone or ffmpeg to the address below.",
      ),
    ),
  );
}

function sendVideoPanel(v) {
  return panel(
    "Send video",
    h(
      "div",
      { class: "body" },
      h(
        "p",
        null,
        "Cameras, drones and encoders publish over RTSP or RTMP with a JTAK user name and password. Readers in the publisher's groups can watch here, in ATAK's video player, or in VLC.",
      ),
      kv([
        ["RTSP", h("span", { class: "mono" }, v.publishURL)],
        v.rtmpURL
          ? ["RTMP (OBS, DJI)", h("span", { class: "mono" }, v.rtmpURL + "/NAME?user=USER&pass=PASSWORD")]
          : null,
        ["RTSP port", v.rtspPort],
        ["RTP port (UDP)", v.rtpPort || "Off"],
        ["RTMP port", v.rtmpPort || "Off"],
      ]),
      h(
        "pre",
        { class: "codes wrap" },
        "ffmpeg -re -i input.mp4 -c copy -f rtsp -rtsp_transport tcp rtsp://USER:PASSWORD@" +
          v.publishURL.replace(/^rtsp:\/\//, ""),
      ),
    ),
  );
}
