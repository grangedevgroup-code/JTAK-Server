import { btn, flash, h, kv, panel, table } from "../dom.js";
import { fmtTime } from "../format.js";
import { route } from "../router.js";
import { api } from "../session.js";

// Charts leave room above the peak, draw grid lines on half pixels to keep them sharp, and label the peak here.
const CHART_HEADROOM = 1.15;

const HALF_PIXEL_PX = 0.5;

const CHART_LABEL_PX = { x: 6, y: 13 };

function chart(series, key, label, unit) {
  const c = h("canvas", { class: "chart" });
  const vals = series.map((s) => Number(s[key]) || 0);
  const draw = () => {
    if (!document.body.contains(c)) return;
    const dpr = window.devicePixelRatio || 1;
    const w = c.clientWidth,
      ht = c.clientHeight;
    c.width = Math.round(w * dpr);
    c.height = Math.round(ht * dpr);
    const ctx = c.getContext("2d");
    ctx.scale(dpr, dpr);
    const max = Math.max(1, ...vals) * CHART_HEADROOM;
    const dark = document.documentElement.dataset.theme === "dark";
    ctx.fillStyle = dark ? "#0d0d0d" : "#ffffff";
    ctx.fillRect(0, 0, w, ht);
    ctx.strokeStyle = dark ? "#333333" : "#d6d2c4";
    ctx.lineWidth = 1;
    for (let i = 1; i < 4; i++) {
      const y = Math.round((i * ht) / 4) + HALF_PIXEL_PX;
      ctx.beginPath();
      ctx.moveTo(0, y);
      ctx.lineTo(w, y);
      ctx.stroke();
    }
    if (vals.length > 1) {
      ctx.beginPath();
      vals.forEach((v, i) => {
        const x = (i / (vals.length - 1)) * (w - 2) + 1,
          y = ht - 2 - (v / max) * (ht - 8);
        if (i) ctx.lineTo(x, y);
        else ctx.moveTo(x, y);
      });
      ctx.strokeStyle = dark ? "#ffffff" : "#000000";
      ctx.lineWidth = 1.5;
      ctx.stroke();
      ctx.lineTo(w - 1, ht - 1);
      ctx.lineTo(1, ht - 1);
      ctx.closePath();
      ctx.fillStyle = dark ? "rgba(205,200,176,0.18)" : "rgba(110,102,80,0.15)";
      ctx.fill();
    }
    ctx.fillStyle = dark ? "#dad4bc" : "#4f4935";
    ctx.font = "11px 'Helvetica Neue', Helvetica, Arial, sans-serif";
    ctx.fillText(
      "Peak " + Math.round((max / CHART_HEADROOM) * 10) / 10 + (unit ? " " + unit : ""),
      CHART_LABEL_PX.x,
      CHART_LABEL_PX.y,
    );
  };
  setTimeout(draw, 0);
  const redraw = () => {
    if (document.body.contains(c)) draw();
    else window.removeEventListener("jtak-theme", redraw);
  };
  window.addEventListener("jtak-theme", redraw);
  const now = vals.length ? vals[vals.length - 1] : 0;
  return panel(
    label,
    h(
      "div",
      { class: "body" },
      c,
      h(
        "div",
        { class: "hint" },
        "Now: " + now + (unit ? " " + unit : "") + ". Last hour, one point every 10 seconds.",
      ),
    ),
  );
}

export async function pagePerformance() {
  const [m, jobs] = await Promise.all([api("GET", "/api/metrics"), api("GET", "/api/jobs")]);
  const n = m.now;
  const note = h("div");
  const jobAction = async (id, action) => {
    try {
      await api("POST", "/api/jobs/" + encodeURIComponent(id) + "/" + action);
      if (action === "run") flash(note, "ok", "Started. Refresh to see the result.");
      else route();
    } catch (ex) {
      flash(note, "error", ex.message);
    }
  };
  return h(
    "div",
    null,
    panel(
      "System",
      kv([
        ["Operating system", n.os],
        ["Java", n.java],
        ["Processors", n.processors],
        ["Load average", n.load >= 0 ? n.load.toFixed(2) : "Not available"],
        ["Memory (heap)", n.heapUsedMB + " MB used of " + n.heapMaxMB + " MB"],
        [
          "Disk (data folder)",
          Math.round(n.diskFreeMB / 1024) + " GB free of " + Math.round(n.diskTotalMB / 1024) + " GB",
        ],
      ]),
    ),
    h(
      "div",
      { class: "grid" },
      chart(m.series, "clients", "Connected clients", ""),
      chart(m.series, "messagesPerSecond", "Messages routed", "per second"),
      chart(m.series, "heapMB", "Memory in use", "MB"),
      chart(m.series, "load", "System load", ""),
    ),
    panel(
      "Background jobs",
      h(
        "div",
        { class: "body flush" },
        note,
        table(
          [
            ["Job", (r) => r.name],
            ["Runs", (r) => r.every],
            ["Last run", (r) => (r.lastRun ? fmtTime(r.lastRun) : "Not yet")],
            ["Took", (r) => (r.runs ? r.durationMs + " ms" : ""), "num"],
            [
              "Result",
              (r) =>
                r.running
                  ? "Running"
                  : r.error
                    ? h("span", { class: "status-alert" }, r.error)
                    : r.runs
                      ? h("span", { class: "status-on" }, "OK")
                      : "",
            ],
            [
              "",
              (r) => [
                h("button", { onclick: () => jobAction(r.id, "run") }, "Run now"),
                " ",
                h(
                  "button",
                  { onclick: () => jobAction(r.id, r.paused ? "resume" : "pause") },
                  r.paused ? "Resume" : "Pause",
                ),
              ],
            ],
          ],
          jobs,
          "No background jobs.",
        ),
      ),
    ),
    h("p", null, btn("Refresh", { onclick: route })),
  );
}
