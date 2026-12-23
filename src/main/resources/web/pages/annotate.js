import { btn, flash, h, panel } from "../dom.js";
import { api } from "../session.js";

const PEN_COLORS = [
  ["#e0e0e0", "White"],
  ["#111111", "Black"],
  ["#d23c3c", "Red"],
  ["#e8c23c", "Yellow"],
  ["#cdc8b0", "Tan"],
];

export async function pageAnnotate() {
  const files = (await api("GET", "/api/files")).filter((f) =>
    /^image\/(png|jpeg|gif|webp|bmp)$/.test(f.mimeType || ""),
  );
  const note = h("div");
  const pick = h(
    "select",
    null,
    h("option", { value: "" }, "Choose an image"),
    files.map((f) => h("option", { value: f.hash }, f.name || f.hash)),
  );
  const color = penColorSelect();
  const width = h("input", { type: "range", min: 1, max: 24, value: 4, "aria-label": "Line width" });
  const canvas = h("canvas", { class: "annotate", width: 800, height: 500, hidden: true });
  const ctx = canvas.getContext("2d");
  let img = null,
    name = "",
    strokes = [],
    cur = null;
  const redraw = () => {
    ctx.clearRect(0, 0, canvas.width, canvas.height);
    if (img) ctx.drawImage(img, 0, 0);
    for (const stroke of strokes) drawStroke(ctx, stroke);
  };
  const at = (e) => {
    const r = canvas.getBoundingClientRect();
    return [((e.clientX - r.left) * canvas.width) / r.width, ((e.clientY - r.top) * canvas.height) / r.height];
  };
  canvas.addEventListener("pointerdown", (e) => {
    if (!img) return;
    canvas.setPointerCapture(e.pointerId);
    cur = { color: color.value, width: Number(width.value) * Math.max(1, canvas.width / 1000), points: [at(e)] };
    strokes.push(cur);
  });
  canvas.addEventListener("pointermove", (e) => {
    if (cur) {
      cur.points.push(at(e));
      redraw();
    }
  });
  canvas.addEventListener("pointerup", () => {
    cur = null;
  });
  pick.addEventListener("change", () => {
    if (!pick.value) return;
    const i = new Image();
    i.onload = () => {
      img = i;
      canvas.hidden = false;
      canvas.width = i.naturalWidth;
      canvas.height = i.naturalHeight;
      strokes = [];
      redraw();
    };
    i.onerror = () => flash(note, "error", "The image could not be loaded.");
    i.src = "/Marti/sync/content?hash=" + encodeURIComponent(pick.value);
    name = pick.selectedOptions[0].textContent.replace(/\.[^.]+$/, "");
  });
  const save = () => {
    if (img) saveCopy(canvas, name + "-annotated.png", note);
    else flash(note, "error", "Choose an image first.");
  };
  return panel(
    "Image annotation",
    h(
      "div",
      { class: "body" },
      note,
      h(
        "div",
        { class: "toolbar" },
        pick,
        " ",
        h("label", null, "Color ", color),
        " ",
        h("label", null, "Width ", width),
        " ",
        btn("Undo", {
          onclick: () => {
            strokes.pop();
            redraw();
          },
        }),
        " ",
        btn("Clear", {
          onclick: () => {
            strokes = [];
            redraw();
          },
        }),
        " ",
        h("button", { class: "primary", type: "button", onclick: save }, "Save a copy"),
      ),
      files.length ? null : h("div", { class: "empty" }, "Upload an image on the data packages page to annotate it."),
      h("div", { class: "annotate-wrap" }, canvas),
    ),
  );
}

function drawStroke(ctx, stroke) {
  ctx.strokeStyle = stroke.color;
  ctx.lineWidth = stroke.width;
  ctx.lineCap = "round";
  ctx.lineJoin = "round";
  ctx.beginPath();
  for (const [x, y] of stroke.points) ctx.lineTo(x, y);
  ctx.stroke();
}

function saveCopy(canvas, fileName, note) {
  canvas.toBlob(async (blob) => {
    try {
      const r = await fetch("/api/files?" + new URLSearchParams({ name: fileName }), {
        method: "POST",
        credentials: "same-origin",
        headers: { "Content-Type": "image/png" },
        body: blob,
      });
      if (!r.ok) throw new Error((await r.text()) || "upload failed");
      flash(note, "ok", "Saved as " + fileName + " in data packages.");
    } catch (ex) {
      flash(note, "error", ex.message);
    }
  }, "image/png");
}

function penColorSelect() {
  return h(
    "select",
    null,
    PEN_COLORS.map(([value, title]) => h("option", { value: value }, title)),
  );
}
