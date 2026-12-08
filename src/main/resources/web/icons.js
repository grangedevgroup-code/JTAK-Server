"use strict";

(() => {
  const NS = "http://www.w3.org/2000/svg";
  const TILES = {
    dark: ["#4a525b", "#22272c", "#111416"],
    red: ["#e0534a", "#a3231b", "#5e100b"],
    green: ["#5fae4a", "#2f6e22", "#163a0f"],
    blue: ["#4f86c0", "#1f4d80", "#0f2a48"],
  };
  const INK = "#ffffff";
  const CYAN = "#5fd3e8";
  const GREEN = "#8fe06a";
  const YELLOW = "#ffd84a";
  let seq = 0;

  function el(tag, attrs) {
    const e = document.createElementNS(NS, tag);
    for (const [k, v] of Object.entries(attrs)) e.setAttribute(k, v);
    return e;
  }

  function tile(svg, kind) {
    const [top, bottom, edge] = TILES[kind || "dark"];
    const id = "jt" + ++seq;
    const defs = el("defs", {});
    const g = el("linearGradient", { id: id, x1: "0", y1: "0", x2: "0", y2: "1" });
    g.append(el("stop", { offset: "0", "stop-color": top }), el("stop", { offset: "1", "stop-color": bottom }));
    defs.append(g);
    svg.append(defs, el("rect", { x: "0.5", y: "0.5", width: "15", height: "15", rx: "3", fill: "url(#" + id + ")", stroke: edge }));
  }

  // Draws a glyph stroke in white or an accent color.
  function s(svg, d, color, width) {
    svg.append(el("path", { d: d, fill: "none", stroke: color || INK, "stroke-width": String(width || 1.3), "stroke-linecap": "round", "stroke-linejoin": "round" }));
  }

  function f(svg, d, color) {
    svg.append(el("path", { d: d, fill: color || INK }));
  }

  function dot(svg, cx, cy, r, color) {
    svg.append(el("circle", { cx: cx, cy: cy, r: r, fill: color || INK }));
  }

  function person(svg, x, y, scale, color) {
    const k = scale || 1;
    dot(svg, x, y - 2.6 * k, 1.9 * k, color);
    f(svg, `M${x - 3.6 * k} ${y + 4.4 * k}c0-2.6 1.6-4 3.6-4s3.6 1.4 3.6 4z`, color);
  }

  const DRAW = {
    operations(v) {
      tile(v);
      s(v, "M8 2.8v2.4M8 10.8v2.4M2.8 8h2.4M10.8 8h2.4");
      v.append(el("circle", { cx: "8", cy: "8", r: "3.6", fill: "none", stroke: INK, "stroke-width": "1.3" }));
      dot(v, 8, 8, 1, CYAN);
    },
    data(v) {
      tile(v);
      s(v, "M3.5 4.5v7c0 1 2 1.8 4.5 1.8s4.5-.8 4.5-1.8v-7M3.5 4.5c0 1 2 1.8 4.5 1.8s4.5-.8 4.5-1.8-2-1.8-4.5-1.8-4.5.8-4.5 1.8M3.5 8c0 1 2 1.8 4.5 1.8s4.5-.8 4.5-1.8");
    },
    administration(v) {
      tile(v);
      s(v, "M8 2.5l4.5 1.6v3.6c0 2.8-1.9 4.8-4.5 5.8-2.6-1-4.5-3-4.5-5.8V4.1z");
      s(v, "M6 8l1.5 1.5L10.3 6.6", GREEN, 1.4);
    },
    account(v) {
      tile(v);
      v.append(el("circle", { cx: "8", cy: "8", r: "5.4", fill: "none", stroke: CYAN, "stroke-width": "1.1" }));
      person(v, 8, 8.4, 0.85);
    },
    map(v) {
      tile(v);
      s(v, "M2.8 4.2l3.4-1.4 3.6 1.4 3.4-1.4v9l-3.4 1.4-3.6-1.4-3.4 1.4zM6.2 2.8v9M9.8 4.2v9");
    },
    status(v) {
      tile(v);
      s(v, "M3.2 3.5h9.6v3.4H3.2zM3.2 9.1h9.6v3.4H3.2z");
      dot(v, 5, 5.2, 0.8, GREEN);
      dot(v, 5, 10.8, 0.8, GREEN);
      s(v, "M7.2 5.2h3.8M7.2 10.8h3.8", INK, 1);
    },
    clients(v) {
      tile(v);
      dot(v, 8, 4, 1.5, CYAN);
      dot(v, 4, 11.5, 1.5);
      dot(v, 12, 11.5, 1.5);
      s(v, "M8 5.5L4.6 10.2M8 5.5l3.4 4.7M5.5 11.5h5", INK, 1.1);
    },
    devices(v) {
      tile(v);
      s(v, "M5 2.5h6v11H5z");
      s(v, "M6.8 11.6h2.4", INK, 1.1);
      f(v, "M6.2 4h3.6v6H6.2z", CYAN);
    },
    chat(v) {
      tile(v);
      s(v, "M2.8 3.5h10.4v6.8H7.6L4.8 12.8v-2.5h-2z");
      s(v, "M5 6h6M5 8.2h4", CYAN, 1.1);
    },
    emergency(v) {
      tile(v, "red");
      s(v, "M8 2.6l5.6 10H2.4z");
      s(v, "M8 6.2v3", INK, 1.6);
      dot(v, 8, 11, 0.85);
    },
    connect(v) {
      tile(v);
      s(v, "M3 3h3.6v3.6H3zM9.4 3H13v3.6H9.4zM3 9.4h3.6V13H3z", INK, 1.1);
      f(v, "M4.2 4.2h1.2v1.2H4.2zM10.6 4.2h1.2v1.2h-1.2zM4.2 10.6h1.2v1.2H4.2z");
      f(v, "M9.4 9.4h1.4v1.4H9.4zM11.6 11.6H13V13h-1.4zM11.6 9.4H13v1.4h-1.4zM9.4 11.6h1.4V13H9.4z", CYAN);
    },
    packages(v) {
      tile(v);
      s(v, "M2.8 5.2L8 2.8l5.2 2.4v5.6L8 13.2l-5.2-2.4zM2.8 5.2L8 7.6l5.2-2.4M8 7.6v5.6");
      s(v, "M5.4 4l5.2 2.4", YELLOW, 1.1);
    },
    search(v) {
      tile(v);
      v.append(el("circle", { cx: "7", cy: "7", r: "3.6", fill: "none", stroke: INK, "stroke-width": "1.4" }));
      s(v, "M9.7 9.7l3.3 3.3", INK, 1.8);
    },
    users(v) {
      tile(v);
      person(v, 8, 8.2, 1.15, INK);
    },
    groups(v) {
      tile(v);
      person(v, 10.4, 8.4, 0.9, CYAN);
      person(v, 6, 8.6, 1, INK);
    },
    certificates(v) {
      tile(v);
      v.append(el("circle", { cx: "8", cy: "6.4", r: "3.4", fill: "none", stroke: INK, "stroke-width": "1.3" }));
      s(v, "M6 9.2l-1.2 4.2 1.9-.9 1.3 1.4M10 9.2l1.2 4.2-1.9-.9-1.3 1.4");
      dot(v, 8, 6.4, 1.3, YELLOW);
    },
    security(v) {
      tile(v);
      s(v, "M5.4 7V5.4a2.6 2.6 0 0 1 5.2 0V7");
      f(v, "M3.8 7h8.4v6.2H3.8z");
      f(v, "M7.3 9h1.4v2.5H7.3z", "#22272c");
    },
    configuration(v) {
      tile(v);
      let d = "";
      for (let i = 0; i < 16; i++) {
        const a = (i * Math.PI) / 8 - Math.PI / 2 - Math.PI / 16;
        const r = i % 2 === 0 ? 5.6 : 4.1;
        d += (i ? "L" : "M") + (8 + r * Math.cos(a)).toFixed(2) + " " + (8 + r * Math.sin(a)).toFixed(2);
        const b = a + Math.PI / 8;
        d += "L" + (8 + r * Math.cos(b)).toFixed(2) + " " + (8 + r * Math.sin(b)).toFixed(2);
      }
      f(v, d + "z");
      dot(v, 8, 8, 1.9, "#22272c");
    },
    retention(v) {
      tile(v);
      v.append(el("circle", { cx: "8", cy: "8", r: "5", fill: "none", stroke: INK, "stroke-width": "1.3" }));
      s(v, "M8 5v3.2l2.2 1.4", CYAN, 1.4);
    },
    backup(v) {
      tile(v);
      s(v, "M8 2.8v6.4M5.4 6.8L8 9.4l2.6-2.6", GREEN, 1.5);
      s(v, "M3 9.6v3.2h10V9.6");
    },
    performance(v) {
      tile(v);
      s(v, "M2.8 12.8h10.4", INK, 1.1);
      s(v, "M3.2 10.4l2.8-3 2.4 2 4.2-5.2", GREEN, 1.5);
    },
    logs(v) {
      tile(v);
      s(v, "M4 2.8h5.4L12 5.4v7.8H4z");
      s(v, "M5.8 7h4.4M5.8 9h4.4M5.8 11h3", CYAN, 1);
    },
    profile(v) {
      tile(v);
      s(v, "M2.6 4h10.8v8H2.6z");
      person(v, 5.8, 8.4, 0.75);
      s(v, "M9 6.8h2.8M9 8.8h2.8", CYAN, 1);
    },
    tokens(v) {
      tile(v);
      v.append(el("circle", { cx: "5.6", cy: "6.4", r: "2.6", fill: "none", stroke: YELLOW, "stroke-width": "1.4" }));
      s(v, "M7.6 8.2l5 4.6M10.6 11l1.4-1.4M11.8 12.1l1.2-1.2", YELLOW, 1.4);
    },
    missions(v) {
      tile(v);
      s(v, "M4 13.4V2.8");
      f(v, "M4.6 3h7.6l-1.8 2.6 1.8 2.6H4.6z", CYAN);
      dot(v, 4, 13.4, 1.1);
    },
    feeds(v) {
      tile(v);
      dot(v, 4.2, 11.8, 1.3, GREEN);
      s(v, "M3.6 7.6a4.8 4.8 0 0 1 4.8 4.8M3.6 4.2a8.2 8.2 0 0 1 8.2 8.2");
    },
    checklists(v) {
      tile(v);
      s(v, "M3.4 4.6l1 1 1.8-2M3.4 9.6l1 1 1.8-2M7.6 4.6h5M7.6 9.6h5M7.6 13h5");
    },
    reports(v) {
      tile(v);
      f(v, "M8 2.6l5.6 10H2.4z", YELLOW);
      s(v, "M8 6.4v3.2M8 11.2v.4");
    },
    profiles(v) {
      tile(v);
      f(v, "M5 2.4h6v11.2H5z", CYAN);
      s(v, "M6.6 5h2.8M6.6 7.4h2.8M6.6 9.8h1.6");
    },
    remote(v) {
      tile(v);
      dot(v, 4, 4, 1.4, CYAN);
      dot(v, 12, 4, 1.4, CYAN);
      dot(v, 8, 12, 1.4, GREEN);
      s(v, "M4 4l4 8 4-8M4 4h8");
    },
    refresh(v) {
      tile(v, "blue");
      s(v, "M12 8a4 4 0 1 1-1.2-2.9", INK, 1.5);
      f(v, "M10 2.8l3.2.4-.4 3.2z");
    },
    add(v) {
      tile(v, "green");
      s(v, "M8 4.5v7M4.5 8h7", INK, 1.8);
    },
    remove(v) {
      tile(v, "red");
      s(v, "M5.2 5.2l5.6 5.6M10.8 5.2l-5.6 5.6", INK, 1.8);
    },
    download(v) {
      tile(v, "blue");
      s(v, "M8 3v6.4M5.4 7L8 9.6 10.6 7", INK, 1.5);
      s(v, "M3.4 10v2.8h9.2V10");
    },
    send(v) {
      tile(v, "blue");
      f(v, "M2.8 8l10.4-4.8-3.4 10-2.2-3.2z");
    },
  };

  window.Icon = function (name, size) {
    const draw = DRAW[name];
    const px = String(size || 16);
    const svg = el("svg", { viewBox: "0 0 16 16", width: px, height: px, class: "icon", "aria-hidden": "true", focusable: "false" });
    if (draw) draw(svg);
    return svg;
  };
})();
