"use strict";

(() => {
  const NS = "http://www.w3.org/2000/svg";

  function el(tag, attrs) {
    const e = document.createElementNS(NS, tag);
    for (const [k, v] of Object.entries(attrs)) e.setAttribute(k, v);
    return e;
  }

  // Draws an outline path in the current text color.
  function s(svg, d) {
    svg.append(el("path", { d: d, fill: "none", stroke: "currentColor", "stroke-width": "1.9", "stroke-linecap": "round", "stroke-linejoin": "round" }));
  }

  function ring(svg, cx, cy, r) {
    svg.append(el("circle", { cx: cx, cy: cy, r: r, fill: "none", stroke: "currentColor", "stroke-width": "1.9" }));
  }

  function dot(svg, cx, cy, r) {
    svg.append(el("circle", { cx: cx, cy: cy, r: r, fill: "currentColor" }));
  }

  function box(svg, x, y, w, h, r, filled) {
    svg.append(el("rect", filled ? { x: x, y: y, width: w, height: h, rx: r, fill: "currentColor" }
      : { x: x, y: y, width: w, height: h, rx: r, fill: "none", stroke: "currentColor", "stroke-width": "1.9" }));
  }

  const DRAW = {
    viewgrid(v) {
      for (const x of [4, 13]) for (const y of [4, 13]) box(v, x, y, 7, 7, 0.8, true);
    },
    viewlist(v) {
      for (const y of [6, 12, 18]) dot(v, 5, y, 1.4);
      s(v, "M9.5 6h11M9.5 12h11M9.5 18h11");
    },
    close(v) {
      s(v, "M5 5l14 14M19 5L5 19");
    },
    record(v) {
      ring(v, 12, 12, 8.5);
      dot(v, 12, 12, 4);
    },
    phone(v) {
      s(v, "M6.6 3.5h3l1.5 4.2-2.2 1.5a11 11 0 0 0 5.9 5.9l1.5-2.2 4.2 1.5v3c0 1.1-.9 2-2 2C10.6 19.4 4.6 13.4 4.6 5.5c0-1.1.9-2 2-2z");
    },
    headset(v) {
      s(v, "M4 15v-3a8 8 0 0 1 16 0v3M4 15h3v5H5.5A1.5 1.5 0 0 1 4 18.5zM20 15h-3v5h1.5a1.5 1.5 0 0 0 1.5-1.5z");
    },
    video(v) {
      box(v, 2.5, 6.5, 13, 11, 1.8);
      s(v, "M15.5 10.5l6-3.5v10l-6-3.5z");
    },
    map(v) {
      s(v, "M3 6l6-2.5 6 2.5 6-2.5v14l-6 2.5-6-2.5-6 2.5zM9 3.5v14M15 6v14.5");
    },
    status(v) {
      box(v, 3, 4, 18, 7, 1.5);
      box(v, 3, 13, 18, 7, 1.5);
      dot(v, 7, 7.5, 1.1);
      dot(v, 7, 16.5, 1.1);
      s(v, "M12 7.5h5M12 16.5h5");
    },
    clients(v) {
      ring(v, 12, 5, 2.5);
      ring(v, 5, 18.5, 2.5);
      ring(v, 19, 18.5, 2.5);
      s(v, "M10.8 7.2L6.2 16.3M13.2 7.2l4.6 9.1M7.5 18.5h9");
    },
    devices(v) {
      box(v, 7, 2.5, 10, 19, 2);
      s(v, "M10.5 18.5h3");
    },
    chat(v) {
      s(v, "M12 4c-5 0-9 3.2-9 7.2 0 2.3 1.3 4.3 3.3 5.6L5.5 20.5l4.4-2.4c.7.1 1.4.2 2.1.2 5 0 9-3.2 9-7.2S17 4 12 4z");
      for (const x of [8.2, 12, 15.8]) dot(v, x, 11.2, 1.3);
    },
    emergency(v) {
      s(v, "M6.5 18v-5.5a5.5 5.5 0 0 1 11 0V18M4 18h16v3H4zM12 2.5v2M4.6 5.6l1.4 1.4M19.4 5.6L18 7M12 10v4");
    },
    connect(v) {
      box(v, 3.5, 3.5, 6.5, 6.5, 1);
      box(v, 14, 3.5, 6.5, 6.5, 1);
      box(v, 3.5, 14, 6.5, 6.5, 1);
      s(v, "M14 14h2.5v2.5M20.5 14v0M14 20.5h2.5M20.5 18v2.5h-1");
    },
    packages(v) {
      s(v, "M3 7.5L12 3l9 4.5v9L12 21l-9-4.5zM3 7.5l9 4.5 9-4.5M12 12v9M7.5 5.2l9 4.5");
    },
    search(v) {
      ring(v, 10.5, 10.5, 6.5);
      s(v, "M15.3 15.3L21 21");
    },
    users(v) {
      ring(v, 12, 8, 4);
      s(v, "M4 21c0-4.4 3.6-7 8-7s8 2.6 8 7");
    },
    groups(v) {
      ring(v, 12, 8.5, 3);
      ring(v, 5.5, 10, 2.3);
      ring(v, 18.5, 10, 2.3);
      s(v, "M6.5 20c0-3.3 2.4-5.5 5.5-5.5s5.5 2.2 5.5 5.5M1.8 18.5c0-2.4 1.6-4 3.7-4M22.2 18.5c0-2.4-1.6-4-3.7-4");
    },
    certificates(v) {
      ring(v, 12, 9, 5.5);
      s(v, "M8.6 13.4L7 21l5-2.5 5 2.5-1.6-7.6");
    },
    security(v) {
      box(v, 5, 10.5, 14, 10.5, 2);
      s(v, "M8 10.5V7a4 4 0 0 1 8 0v3.5M12 14.5v3");
    },
    configuration(v) {
      s(v, "M4 6h3M11 6h9M4 12h9M17 12h3M4 18h1M9 18h11");
      ring(v, 9, 6, 2);
      ring(v, 15, 12, 2);
      ring(v, 7, 18, 2);
    },
    retention(v) {
      s(v, "M6 3h12M6 21h12M7.5 3c0 5 4.5 6 4.5 9s-4.5 4-4.5 9M16.5 3c0 5-4.5 6-4.5 9s4.5 4 4.5 9");
    },
    backup(v) {
      box(v, 3, 4, 18, 4.5, 1);
      s(v, "M5 8.5V20h14V8.5M10 12.5h4");
    },
    performance(v) {
      s(v, "M3.5 17a8.5 8.5 0 1 1 17 0M12 17l4-5M6.2 11.2l1.2 1M17.8 11.2l-1.2 1M12 8.5v1.5");
      dot(v, 12, 17, 1.4);
    },
    logs(v) {
      s(v, "M6 2.5h8.5L19 7v14.5H6zM14.5 2.5V7H19M9 12h7M9 15.5h7M9 19h4");
    },
    profile(v) {
      ring(v, 12, 12, 9.5);
      ring(v, 12, 10, 3);
      s(v, "M6.3 18.6c1.3-2.3 3.3-3.6 5.7-3.6s4.4 1.3 5.7 3.6");
    },
    plugins(v) {
      s(v, "M9 3v4M15 3v4M6 7h12v5a6 6 0 0 1-12 0zM12 18v3");
    },
    apps(v) {
      box(v, 6, 2.5, 12, 19, 2);
      s(v, "M10 18.5h4M12 7v6M9.5 10.5L12 13l2.5-2.5");
    },
    tokens(v) {
      ring(v, 7.5, 16.5, 4);
      s(v, "M10.4 13.6L20 4M16 8l3 3M13.5 10.5l2 2");
    },
    missions(v) {
      s(v, "M5 21V3.5M5 4h13l-3 4 3 4H5");
    },
    feeds(v) {
      dot(v, 12, 12, 1.6);
      s(v, "M8.5 8.5a5 5 0 0 0 0 7M15.5 8.5a5 5 0 0 1 0 7M5.5 5.5a9.2 9.2 0 0 0 0 13M18.5 5.5a9.2 9.2 0 0 1 0 13");
    },
    checklists(v) {
      s(v, "M4 6l1.8 1.8L9 4.5M4 12.5l1.8 1.8L9 11M4 19l1.8 1.8L9 17.5M12.5 6.5h7.5M12.5 13h7.5M12.5 19.5h7.5");
    },
    reports(v) {
      box(v, 5, 4, 14, 17.5, 1.5);
      s(v, "M9 4V2.5h6V4M12 9v5");
      dot(v, 12, 17, 1.1);
    },
    profiles(v) {
      box(v, 6.5, 2.5, 11, 19, 2);
      s(v, "M9.5 8h5M9.5 11.5h5M9.5 15h3");
    },
    federation(v) {
      box(v, 2.5, 3, 8, 7, 1.2);
      box(v, 13.5, 14, 8, 7, 1.2);
      s(v, "M5 6.5h3M16 17.5h3M6.5 10v4.5h7M17.5 14V9.5h-7");
    },
    remote(v) {
      box(v, 3, 4, 18, 13, 1.5);
      s(v, "M8 21h8M12 17v4M7.5 8.5l2.5 2-2.5 2M12 12.5h4");
    },
    database(v) {
      s(v, "M4 6c0-1.7 3.6-3 8-3s8 1.3 8 3-3.6 3-8 3-8-1.3-8-3zM4 6v12c0 1.7 3.6 3 8 3s8-1.3 8-3V6M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3");
    },
    inject(v) {
      s(v, "M17 3l4 4M19 5l-9.5 9.5M14 6l4 4M7.5 12.5l4 4M9 15l-5.5 5.5");
    },
    banner(v) {
      box(v, 2.5, 3.5, 19, 4, 1);
      box(v, 2.5, 16.5, 19, 4, 1);
      s(v, "M7 11.5h10");
    },
    layers(v) {
      s(v, "M12 3l9 5-9 5-9-5zM3 12.5l9 5 9-5M3 16.5l9 5 9-5");
    },
    annotate(v) {
      box(v, 3, 4, 18, 16, 1.5);
      s(v, "M7 16l3.5-4 2.5 3 2-2 2 3M14 8.5h.01");
    },
    help(v) {
      ring(v, 12, 12, 9);
      s(v, "M9.5 9.5a2.5 2.5 0 1 1 3.5 2.3c-.7.3-1 .9-1 1.7M12 17h.01");
    },
    signout(v) {
      s(v, "M14 4H5v16h9M10 12h11M17.5 8.5L21 12l-3.5 3.5");
    },
  };

  window.Icon = function (name, size) {
    const draw = DRAW[name];
    const px = String(size || 16);
    const svg = el("svg", { viewBox: "0 0 24 24", width: px, height: px, class: "icon", "aria-hidden": "true", focusable: "false" });
    if (draw) draw(svg);
    return svg;
  };
})();
