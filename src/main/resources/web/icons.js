"use strict";

(() => {
  const NS = "http://www.w3.org/2000/svg";

  // Icons as SVG markup on a 24 by 24 grid, drawn as outlines in the text color unless a shape sets its own fill.
  const ICONS = {
    viewgrid:
      '<rect x="4" y="4" width="7" height="7" rx="0.8" fill="currentColor" stroke="none"/><rect x="4" y="13" width="7" height="7" rx="0.8" fill="currentColor" stroke="none"/><rect x="13" y="4" width="7" height="7" rx="0.8" fill="currentColor" stroke="none"/><rect x="13" y="13" width="7" height="7" rx="0.8" fill="currentColor" stroke="none"/>',
    viewlist:
      '<circle cx="5" cy="6" r="1.4" fill="currentColor" stroke="none"/><circle cx="5" cy="12" r="1.4" fill="currentColor" stroke="none"/><circle cx="5" cy="18" r="1.4" fill="currentColor" stroke="none"/><path d="M9.5 6h11M9.5 12h11M9.5 18h11"/>',
    close: '<path d="M5 5l14 14M19 5L5 19"/>',
    record: '<circle cx="12" cy="12" r="8.5"/><circle cx="12" cy="12" r="4" fill="currentColor" stroke="none"/>',
    phone:
      '<path d="M6.6 3.5h3l1.5 4.2-2.2 1.5a11 11 0 0 0 5.9 5.9l1.5-2.2 4.2 1.5v3c0 1.1-.9 2-2 2C10.6 19.4 4.6 13.4 4.6 5.5c0-1.1.9-2 2-2z"/>',
    headset:
      '<path d="M4 15v-3a8 8 0 0 1 16 0v3M4 15h3v5H5.5A1.5 1.5 0 0 1 4 18.5zM20 15h-3v5h1.5a1.5 1.5 0 0 0 1.5-1.5z"/>',
    video: '<rect x="2.5" y="6.5" width="13" height="11" rx="1.8"/><path d="M15.5 10.5l6-3.5v10l-6-3.5z"/>',
    map: '<path d="M3 6l6-2.5 6 2.5 6-2.5v14l-6 2.5-6-2.5-6 2.5zM9 3.5v14M15 6v14.5"/>',
    status:
      '<rect x="3" y="4" width="18" height="7" rx="1.5"/><rect x="3" y="13" width="18" height="7" rx="1.5"/><circle cx="7" cy="7.5" r="1.1" fill="currentColor" stroke="none"/><circle cx="7" cy="16.5" r="1.1" fill="currentColor" stroke="none"/><path d="M12 7.5h5M12 16.5h5"/>',
    clients:
      '<circle cx="12" cy="5" r="2.5"/><circle cx="5" cy="18.5" r="2.5"/><circle cx="19" cy="18.5" r="2.5"/><path d="M10.8 7.2L6.2 16.3M13.2 7.2l4.6 9.1M7.5 18.5h9"/>',
    devices: '<rect x="7" y="2.5" width="10" height="19" rx="2"/><path d="M10.5 18.5h3"/>',
    chat: '<path d="M12 4c-5 0-9 3.2-9 7.2 0 2.3 1.3 4.3 3.3 5.6L5.5 20.5l4.4-2.4c.7.1 1.4.2 2.1.2 5 0 9-3.2 9-7.2S17 4 12 4z"/><circle cx="8.2" cy="11.2" r="1.3" fill="currentColor" stroke="none"/><circle cx="12" cy="11.2" r="1.3" fill="currentColor" stroke="none"/><circle cx="15.8" cy="11.2" r="1.3" fill="currentColor" stroke="none"/>',
    emergency:
      '<path d="M6.5 18v-5.5a5.5 5.5 0 0 1 11 0V18M4 18h16v3H4zM12 2.5v2M4.6 5.6l1.4 1.4M19.4 5.6L18 7M12 10v4"/>',
    connect:
      '<rect x="3.5" y="3.5" width="6.5" height="6.5" rx="1"/><rect x="14" y="3.5" width="6.5" height="6.5" rx="1"/><rect x="3.5" y="14" width="6.5" height="6.5" rx="1"/><path d="M14 14h2.5v2.5M20.5 14v0M14 20.5h2.5M20.5 18v2.5h-1"/>',
    packages: '<path d="M3 7.5L12 3l9 4.5v9L12 21l-9-4.5zM3 7.5l9 4.5 9-4.5M12 12v9M7.5 5.2l9 4.5"/>',
    search: '<circle cx="10.5" cy="10.5" r="6.5"/><path d="M15.3 15.3L21 21"/>',
    users: '<circle cx="12" cy="8" r="4"/><path d="M4 21c0-4.4 3.6-7 8-7s8 2.6 8 7"/>',
    groups:
      '<circle cx="12" cy="8.5" r="3"/><circle cx="5.5" cy="10" r="2.3"/><circle cx="18.5" cy="10" r="2.3"/><path d="M6.5 20c0-3.3 2.4-5.5 5.5-5.5s5.5 2.2 5.5 5.5M1.8 18.5c0-2.4 1.6-4 3.7-4M22.2 18.5c0-2.4-1.6-4-3.7-4"/>',
    certificates: '<circle cx="12" cy="9" r="5.5"/><path d="M8.6 13.4L7 21l5-2.5 5 2.5-1.6-7.6"/>',
    security: '<rect x="5" y="10.5" width="14" height="10.5" rx="2"/><path d="M8 10.5V7a4 4 0 0 1 8 0v3.5M12 14.5v3"/>',
    configuration:
      '<path d="M4 6h3M11 6h9M4 12h9M17 12h3M4 18h1M9 18h11"/><circle cx="9" cy="6" r="2"/><circle cx="15" cy="12" r="2"/><circle cx="7" cy="18" r="2"/>',
    retention: '<path d="M6 3h12M6 21h12M7.5 3c0 5 4.5 6 4.5 9s-4.5 4-4.5 9M16.5 3c0 5-4.5 6-4.5 9s4.5 4 4.5 9"/>',
    backup: '<rect x="3" y="4" width="18" height="4.5" rx="1"/><path d="M5 8.5V20h14V8.5M10 12.5h4"/>',
    performance:
      '<path d="M3.5 17a8.5 8.5 0 1 1 17 0M12 17l4-5M6.2 11.2l1.2 1M17.8 11.2l-1.2 1M12 8.5v1.5"/><circle cx="12" cy="17" r="1.4" fill="currentColor" stroke="none"/>',
    logs: '<path d="M6 2.5h8.5L19 7v14.5H6zM14.5 2.5V7H19M9 12h7M9 15.5h7M9 19h4"/>',
    profile:
      '<circle cx="12" cy="12" r="9.5"/><circle cx="12" cy="10" r="3"/><path d="M6.3 18.6c1.3-2.3 3.3-3.6 5.7-3.6s4.4 1.3 5.7 3.6"/>',
    plugins: '<path d="M9 3v4M15 3v4M6 7h12v5a6 6 0 0 1-12 0zM12 18v3"/>',
    apps: '<rect x="6" y="2.5" width="12" height="19" rx="2"/><path d="M10 18.5h4M12 7v6M9.5 10.5L12 13l2.5-2.5"/>',
    tokens: '<circle cx="7.5" cy="16.5" r="4"/><path d="M10.4 13.6L20 4M16 8l3 3M13.5 10.5l2 2"/>',
    missions: '<path d="M5 21V3.5M5 4h13l-3 4 3 4H5"/>',
    feeds:
      '<circle cx="12" cy="12" r="1.6" fill="currentColor" stroke="none"/><path d="M8.5 8.5a5 5 0 0 0 0 7M15.5 8.5a5 5 0 0 1 0 7M5.5 5.5a9.2 9.2 0 0 0 0 13M18.5 5.5a9.2 9.2 0 0 1 0 13"/>',
    checklists:
      '<path d="M4 6l1.8 1.8L9 4.5M4 12.5l1.8 1.8L9 11M4 19l1.8 1.8L9 17.5M12.5 6.5h7.5M12.5 13h7.5M12.5 19.5h7.5"/>',
    reports:
      '<rect x="5" y="4" width="14" height="17.5" rx="1.5"/><path d="M9 4V2.5h6V4M12 9v5"/><circle cx="12" cy="17" r="1.1" fill="currentColor" stroke="none"/>',
    profiles: '<rect x="6.5" y="2.5" width="11" height="19" rx="2"/><path d="M9.5 8h5M9.5 11.5h5M9.5 15h3"/>',
    federation:
      '<rect x="2.5" y="3" width="8" height="7" rx="1.2"/><rect x="13.5" y="14" width="8" height="7" rx="1.2"/><path d="M5 6.5h3M16 17.5h3M6.5 10v4.5h7M17.5 14V9.5h-7"/>',
    remote:
      '<rect x="3" y="4" width="18" height="13" rx="1.5"/><path d="M8 21h8M12 17v4M7.5 8.5l2.5 2-2.5 2M12 12.5h4"/>',
    database:
      '<path d="M4 6c0-1.7 3.6-3 8-3s8 1.3 8 3-3.6 3-8 3-8-1.3-8-3zM4 6v12c0 1.7 3.6 3 8 3s8-1.3 8-3V6M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3"/>',
    inject: '<path d="M17 3l4 4M19 5l-9.5 9.5M14 6l4 4M7.5 12.5l4 4M9 15l-5.5 5.5"/>',
    banner:
      '<rect x="2.5" y="3.5" width="19" height="4" rx="1"/><rect x="2.5" y="16.5" width="19" height="4" rx="1"/><path d="M7 11.5h10"/>',
    layers: '<path d="M12 3l9 5-9 5-9-5zM3 12.5l9 5 9-5M3 16.5l9 5 9-5"/>',
    annotate: '<rect x="3" y="4" width="18" height="16" rx="1.5"/><path d="M7 16l3.5-4 2.5 3 2-2 2 3M14 8.5h.01"/>',
    help: '<circle cx="12" cy="12" r="9"/><path d="M9.5 9.5a2.5 2.5 0 1 1 3.5 2.3c-.7.3-1 .9-1 1.7M12 17h.01"/>',
    signout: '<path d="M14 4H5v16h9M10 12h11M17.5 8.5L21 12l-3.5 3.5"/>',
    plus: '<path d="M12 5v14M5 12h14"/>',
    minus: '<path d="M5 12h14"/>',
    fit: '<path d="M4 9V4h5M15 4h5v5M20 15v5h-5M9 20H4v-5"/><circle cx="12" cy="12" r="2.5"/>',
    crosshair: '<circle cx="12" cy="12" r="5"/><path d="M12 2v7M12 15v7M2 12h7M15 12h7"/>',
    pin: '<path d="M12 21.5c-4-4.5-6.5-8-6.5-11.5a6.5 6.5 0 0 1 13 0c0 3.5-2.5 7-6.5 11.5z"/><circle cx="12" cy="10" r="2.3"/>',
    shapes: '<rect x="3" y="3" width="11" height="11"/><circle cx="15.5" cy="15.5" r="5.5"/>',
    ruler: '<path d="M3 16.5L16.5 3 21 7.5 7.5 21zM7 12.5l2 2M10 9.5l2 2M13 6.5l2 2"/>',
    route:
      '<circle cx="5" cy="19" r="2.2"/><circle cx="19" cy="5" r="2.2"/><path d="M7.2 19H16a3.5 3.5 0 0 0 0-7H8a3.5 3.5 0 0 1 0-7h8.8"/>',
    trail:
      '<circle cx="4" cy="20" r="1.3"/><circle cx="9" cy="17" r="1.3"/><circle cx="12" cy="12" r="1.3"/><path d="M15 9l5-5M20 9V4h-5"/>',
    fullscreen: '<path d="M4 9V4h5M15 4h5v5M20 15v5h-5M9 20H4v-5"/>',
    windowed: '<path d="M9 4v5H4M20 9h-5V4M15 20v-5h5M4 15h5v5"/>',
    rectangle: '<rect x="3" y="6" width="18" height="12"/>',
    polygon: '<path d="M12 3l9 7-3.5 10h-11L3 10z"/>',
    line: '<path d="M3 18l6-9 5 5 7-9"/>',
    freehand: '<path d="M3 16c3-9 6-11 7-7s-2 9 1 9 4-8 6-8 1 5 4 4"/>',
    circle: '<circle cx="12" cy="12" r="9"/><circle cx="12" cy="12" r="1.3" fill="currentColor" stroke="none"/>',
    ellipse: '<ellipse cx="12" cy="12" rx="10" ry="5.5"/>',
    rangering: '<circle cx="12" cy="12" r="9"/><path d="M12 12l6.5-6.5"/><circle cx="12" cy="12" r="1"/>',
    rangebearing: '<path d="M4 20L20 4M12 4h8v8"/>',
    edit: '<path d="M4 20h4L19 9l-4-4L4 16zM13 7l4 4"/>',
    trash: '<path d="M4 7h16M9 7V4h6v3M6 7l1 14h10l1-14"/>',
  };

  // Outline style shared by every icon, which a shape can override with its own attributes.
  const OUTLINE = {
    fill: "none",
    stroke: "currentColor",
    "stroke-width": "1.9",
    "stroke-linecap": "round",
    "stroke-linejoin": "round",
  };

  const DEFAULT_SIZE = 16;

  window.Icon = function (name, size) {
    const px = String(size || DEFAULT_SIZE);
    const svg = document.createElementNS(NS, "svg");
    const attrs = {
      viewBox: "0 0 24 24",
      width: px,
      height: px,
      class: "icon",
      "aria-hidden": "true",
      focusable: "false",
    };
    for (const [k, v] of Object.entries({ ...attrs, ...OUTLINE })) svg.setAttribute(k, v);
    svg.innerHTML = ICONS[name] || "";
    return svg;
  };
})();
