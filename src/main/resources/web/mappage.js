"use strict";

(function () {
  // The situation map page, with its toolbar, readouts, item lists and the details of the selected item.

  const REFRESH_MS = 5000;
  const OPENING_VIEW = { lat: 39, lon: -98, zoom: 4 };
  const MAX_FIT_ZOOM = 15;
  const MAX_SHAPE_ZOOM = 18;
  const ITEM_ZOOM = 13;
  // ATAK's scale bar keeps one length and shows the distance it spans.
  const SCALE_BAR_PX = 136;
  const TOOLBAR_ICON_PX = 24;
  const POSITION_DECIMALS = 5;
  const KMH_PER_METER_PER_SECOND = 3.6;
  const UNIT_TRACK_HOURS = 6;
  const ALL_TRACKS_MINUTES = 60;
  // The list sits beside the map from this width and below it on narrower screens.
  const SIDE_BY_SIDE = "(min-width: 761px)";

  // Base maps drawn on a light background, where tracks need the darker colors.
  const LIGHT_BASE_MAPS = [
    "osm",
    "google-roads",
    "google-roads-light",
    "google-terrain",
    "google-terrain-plain",
    "google-labels",
  ];
  const LEGEND = [
    ["friend", "Friendly"],
    ["hostile", "Hostile"],
    ["neutral", "Neutral"],
    ["unknown", "Unknown"],
    ["emergency", "Emergency"],
  ];

  function itemOf(v) {
    return {
      uid: v.uid,
      lat: v.lat,
      lon: v.lon,
      label: v.callsign || "",
      kind: v.shape ? "shape" : SlippyMap.affiliation(v.type),
      shape: v.shape,
      type: v.type,
      course: v.course,
      speed: v.speed,
      v: v,
    };
  }

  function nameOf(v) {
    return v.callsign || v.uid;
  }

  // Units report their own position, while people place everything else.
  function isUnit(v) {
    const isTracked = v.type.startsWith("a-") && (v.how || "").startsWith("m-");
    return Boolean(v.chat) || isTracked;
  }

  function isAlert(v) {
    return v.type.startsWith("b-a-");
  }

  // The scale bar and the position under the pointer, or at the center when the pointer is elsewhere.
  function createReadouts({ h }, map, canvas) {
    const scaleText = h("span");
    const scale = h("div", { class: "map-scale" }, scaleText);
    scale.style.width = SCALE_BAR_PX + "px";
    const grid = h("b");
    const latLon = h("span");
    const count = h("span", { class: "map-count" });
    const readout = h("div", { class: "map-readout mono" }, grid, latLon, count);
    const update = () => {
      scaleText.textContent = MapGeo.distanceText(SCALE_BAR_PX / map.metersToPx(map.lat, 1));
      const [lat, lon] = map.pointerPx ? map.toLatLon(...map.pointerPx) : [map.lat, map.lon];
      grid.textContent = MapGeo.toMgrs(lat, lon);
      latLon.textContent = lat.toFixed(POSITION_DECIMALS) + ", " + lon.toFixed(POSITION_DECIMALS);
    };
    map.onview = update;
    map.onmove = update;
    canvas.addEventListener("pointerleave", update);
    return {
      elements: [scale, readout],
      setCount: (total) => {
        count.textContent = total + " on the map";
      },
    };
  }

  // The units and the markers and drawings on the map, one list at a time.
  function createLists({ h, stored, store, fmtAgo }, onpick) {
    const TABS = [
      ["units", "Units", "No unit has reported a position in the last 24 hours."],
      ["items", "Markers", "No markers or drawings on the map."],
    ];
    const filter = h("input", { type: "text", placeholder: "Filter", "aria-label": "Filter the list" });
    const list = h("div", { class: "map-list" });
    const tabButtons = TABS.map(([id]) => h("button", { type: "button", role: "tab", onclick: () => pickTab(id) }));
    let tab = stored("jtak-map-list", "units");
    let items = [];
    let selected = "";

    filter.addEventListener("input", render);

    function pickTab(id) {
      tab = id;
      store("jtak-map-list", id);
      render();
    }

    function belongsTo(id, v) {
      return isUnit(v) === (id === "units");
    }

    function matchesFilter(v) {
      const words = filter.value.trim().toLowerCase();
      return [v.callsign, v.uid, v.team, v.role, v.type, v.remarks].join(" ").toLowerCase().includes(words);
    }

    function summaryOf(v) {
      if (v.shape) return MapDetails.shapeSummary(v);
      const seen = isUnit(v) ? fmtAgo(v.time) : v.remarks || fmtAgo(v.time);
      return [v.team, seen].filter(Boolean).join(", ");
    }

    function swatchColor(v) {
      if (v.team) return TakPoints.teamColor(v.team);
      if (v.shape) return v.shape.stroke;
      return SlippyMap.AFFILIATION_COLORS[SlippyMap.affiliation(v.type)] || v.color || "";
    }

    function row({ v }) {
      const color = swatchColor(v);
      const swatch = h("i", { class: color ? "map-swatch" : null });
      swatch.style.background = color;
      const classes = ["map-row", v.stale && "stale", isAlert(v) && "alert"].filter(Boolean).join(" ");
      return h(
        "button",
        {
          type: "button",
          class: classes,
          "data-uid": v.uid,
          "aria-pressed": String(v.uid === selected),
          onclick: () => onpick(v.uid),
        },
        swatch,
        h("b", null, nameOf(v)),
        h("small", null, summaryOf(v)),
      );
    }

    function byAlertThenName(a, b) {
      const alertsFirst = Number(isAlert(b.v)) - Number(isAlert(a.v));
      return alertsFirst || nameOf(a.v).localeCompare(nameOf(b.v), undefined, { numeric: true });
    }

    // Redraws the list without losing the scroll position or the focused row.
    function render() {
      const focused = list.contains(document.activeElement) ? document.activeElement.dataset.uid : "";
      const scrollTop = list.scrollTop;
      TABS.forEach(([id, title], i) => {
        const total = items.filter((item) => belongsTo(id, item.v)).length;
        tabButtons[i].textContent = title + " (" + total + ")";
        tabButtons[i].setAttribute("aria-selected", String(id === tab));
      });
      const shown = items.filter((item) => belongsTo(tab, item.v) && matchesFilter(item.v)).sort(byAlertThenName);
      const emptyText = filter.value ? "Nothing matches the filter." : TABS.find(([id]) => id === tab)[2];
      list.replaceChildren(...(shown.length ? shown.map(row) : [h("div", { class: "empty" }, emptyText)]));
      list.scrollTop = scrollTop;
      const again = focused && [...list.children].find((button) => button.dataset.uid === focused);
      if (again) again.focus();
    }

    return {
      element: h(
        "div",
        { class: "panel map-lists" },
        h("div", { class: "map-tabs", role: "tablist" }, tabButtons),
        h("div", { class: "map-filter" }, filter),
        list,
      ),
      update: (nextItems, nextSelected) => {
        items = nextItems;
        selected = nextSelected;
        render();
      },
    };
  }

  function detailRows({ h, fmtTime, fmtPos }, v) {
    const mono = (text) => h("span", { class: "mono" }, text);
    const kmh = (v.speed * KMH_PER_METER_PER_SECOND).toFixed(1);
    return [
      ["Name", nameOf(v)],
      ["MGRS", mono(MapGeo.toMgrs(v.lat, v.lon))],
      ["Position", mono(fmtPos(v.lat, v.lon))],
      v.hae !== undefined ? ["Altitude", Math.round(v.hae) + " m HAE"] : null,
      v.speed !== undefined ? ["Speed / Course", kmh + " km/h, " + Math.round(v.course || 0) + "°"] : null,
      v.team ? ["Team / Role", [v.team, v.role].filter(Boolean).join(" / ")] : null,
      ...MapDetails.shapeRows(v),
      ...MapDetails.medevacRows(v),
      v.remarks ? ["Remarks", v.remarks] : null,
      ["Last report", fmtTime(v.time) + (v.stale ? " (stale)" : "")],
      ["Type", mono(v.type)],
    ];
  }

  // The selected item's details and what can be done with it.
  function createDetails(ui, actions) {
    const { h, api, kv, flash } = ui;
    const element = h("div", { class: "map-details" });
    const note = h("div");
    const rows = h("div");
    const picture = h("div");
    const buttons = h("div", { class: "actions" });
    const repeated = new Set();
    let current = null;
    let shownData = "";
    element.append(note, rows, picture, buttons);

    if (ui.isAdmin) {
      api("GET", "/api/repeated")
        .then((list) => list.forEach((item) => repeated.add(item.uid)))
        .catch((ex) => console.warn("The list of repeated items did not load.", ex));
    }

    // Runs an action and shows why when it fails.
    const guarded = (run) => async () => {
      try {
        await run();
      } catch (ex) {
        flash(note, "error", ex.message);
      }
    };

    const button = (label, run, className) =>
      h("button", { type: "button", class: className, onclick: guarded(run) }, label);

    async function toggleRepeat() {
      const { uid } = current;
      const isRepeated = repeated.has(uid);
      await api(isRepeated ? "DELETE" : "POST", "/api/repeated/" + encodeURIComponent(uid));
      if (isRepeated) repeated.delete(uid);
      else repeated.add(uid);
      showButtons();
      const started = "Sent to every device that connects, and again every minute.";
      flash(note, "notice", isRepeated ? "No longer repeated." : started);
    }

    async function remove() {
      if (!confirm("Remove " + nameOf(current) + " from the map on every connected device?")) return;
      await api("DELETE", "/api/cot/" + encodeURIComponent(current.uid));
      await actions.removed(current.uid);
    }

    async function toggleTrack() {
      await actions.toggleTrack(current.uid);
      showButtons();
    }

    function showButtons() {
      const v = current;
      const shown = [];
      if (v.chat) shown.push(h("a", { class: "button", href: "#/chat/" + encodeURIComponent(v.uid) }, "Message"));
      if (!v.shape) {
        const label = actions.isTrackShown() ? "Hide track" : "Show track, last " + UNIT_TRACK_HOURS + " hours";
        shown.push(button(label, toggleTrack));
      }
      if (actions.canEdit(v)) shown.push(button("Edit", () => actions.edit(current)));
      const canRepeat = ui.isAdmin && !v.chat && !isAlert(v);
      if (canRepeat) shown.push(button(repeated.has(v.uid) ? "Stop repeating" : "Repeat", toggleRepeat));
      shown.push(button("Delete", remove, "danger"));
      buttons.replaceChildren(...shown);
    }

    function showPicture() {
      picture.replaceChildren();
      if (!current.image) return;
      const address = "/api/cot/" + encodeURIComponent(current.uid) + "/image";
      const image = h("img", { src: address, alt: "Image attached to " + nameOf(current), class: "map-image" });
      picture.append(h("a", { href: address, target: "_blank", rel: "noopener" }, image));
    }

    // Shows an item, rebuilding only what changed so a refresh does not take the focus away.
    function show(v) {
      const isSame = current && v && current.uid === v.uid;
      const data = JSON.stringify(v);
      if (isSame && data === shownData) return;
      current = v;
      shownData = data;
      if (!v) return;
      rows.replaceChildren(kv(detailRows(ui, v)));
      if (isSame) return;
      note.replaceChildren();
      showPicture();
      showButtons();
    }

    return { element: element, show: show };
  }

  // The base map and symbol choices, with what the colors mean.
  function createLayers({ h, stored, store }, map, basemaps) {
    const credit = h("div", { class: "map-credit" });
    const isKnown = (id) => basemaps.basemaps.some((layer) => layer.id === id);
    const saved = stored("jtak-basemap", "");
    let current = isKnown(saved) ? saved : basemaps.default;

    function choose(id) {
      current = id;
      map.setTileUrl("/api/tiles/" + id + "/{z}/{x}/{y}");
      map.setStyle("none", !LIGHT_BASE_MAPS.includes(id));
      credit.textContent = basemaps.basemaps.find((layer) => layer.id === id).attribution;
      credit.hidden = !credit.textContent;
    }

    function option(label, isOn, onchange) {
      const box = h("input", { type: "checkbox", checked: isOn, onchange: () => onchange(box.checked) });
      return h("label", { class: "check" }, box, label);
    }

    function setSymbols(isOn) {
      map.symbology = isOn ? "2525" : "simple";
      store("jtak-map-symbols", map.symbology);
      map.draw();
    }

    function setUsersAsSymbols(isOn) {
      map.usersAsSymbols = isOn;
      store("jtak-users-as-symbols", isOn ? "on" : "off");
      map.draw();
    }

    function layerChoice(layer) {
      const pick = h("input", { type: "radio", name: "base-map", checked: layer.id === current });
      pick.addEventListener("change", () => {
        store("jtak-basemap", layer.id);
        choose(layer.id);
      });
      return h("label", { class: "check" }, pick, layer.name);
    }

    function legendEntry([kind, title]) {
      const swatch = h("i", { class: "map-swatch" });
      swatch.style.background = SlippyMap.AFFILIATION_COLORS[kind];
      return h("span", null, swatch, title);
    }

    function content() {
      return h(
        "div",
        { class: "map-choices" },
        h("div", { class: "drop-label" }, "Base map"),
        basemaps.basemaps.map(layerChoice),
        h("div", { class: "drop-label" }, "Symbols"),
        option("MIL-STD-2525 symbols", map.symbology !== "simple", setSymbols),
        option("Show users as 2525 symbols", map.usersAsSymbols, setUsersAsSymbols),
        h("div", { class: "drop-label" }, "Colors"),
        h("div", { class: "map-legend" }, LEGEND.map(legendEntry)),
      );
    }

    map.symbology = stored("jtak-map-symbols", "2525");
    map.usersAsSymbols = stored("jtak-users-as-symbols", "on") === "on";
    choose(current);
    return { credit: credit, content: content };
  }

  // The button that fills the screen with the map, hidden where the browser does not allow it.
  function createFullScreenButton(tools, stage, onproblem, signal) {
    const toggle = () => {
      if (document.fullscreenElement) document.exitFullscreen();
      else stage.requestFullscreen().catch((ex) => onproblem("Full screen is not available. " + ex.message));
    };
    const button = tools.iconButton("Full screen", "fullscreen", toggle);
    button.hidden = !document.fullscreenEnabled;
    const update = () => {
      const isOn = document.fullscreenElement === stage;
      button.title = isOn ? "Exit full screen" : "Full screen";
      button.setAttribute("aria-label", button.title);
      button.replaceChildren(Icon(isOn ? "windowed" : "fullscreen", TOOLBAR_ICON_PX));
    };
    document.addEventListener("fullscreenchange", update, { signal: signal });
    return button;
  }

  // The tracks on the map, which are one unit's own or those of everyone in the last hour.
  function createTracks({ api }, map) {
    let everyone = [];
    let one = null;
    const draw = () => map.setTracks(one ? [one] : everyone);
    return {
      isOneShown: () => one !== null,
      clearOne: () => {
        one = null;
        draw();
      },
      showOne: async (uid) => {
        const track = await api("GET", "/api/tracks/" + encodeURIComponent(uid) + "?hours=" + UNIT_TRACK_HOURS);
        one = { points: track.points.map(([lat, lon]) => ({ lat: lat, lon: lon })) };
        draw();
      },
      showEveryone: async (isOn) => {
        const tracks = isOn ? await api("GET", "/api/tracks?minutes=" + ALL_TRACKS_MINUTES) : {};
        everyone = Object.values(tracks);
        draw();
      },
    };
  }

  // Moves the map to an item, showing all of a drawing.
  function focusOn(map, v) {
    if (!v.shape) {
      map.setView(v.lat, v.lon, Math.max(map.zoom, ITEM_ZOOM));
      return;
    }
    const { radius, lines, points } = v.shape;
    const corners = radius ? MapGeo.cornersAround([v.lat, v.lon], radius) : (lines || [points]).flat();
    const places = corners.map(([lat, lon]) => ({ lat: lat, lon: lon }));
    map.fit(places, MAX_SHAPE_ZOOM);
  }

  function createToolbar({ h, map, stage, lifetime, say, tools, drawings, layers, tracks, fitAll, toolUi }) {
    const palettes = PointPalettes.create(toolUi, tools, drawings);
    const tracksButton = tools.iconButton("Tracks, last hour", "trail", async () => {
      const isOn = tracksButton.getAttribute("aria-pressed") !== "true";
      try {
        await tracks.showEveryone(isOn);
        tracksButton.setAttribute("aria-pressed", String(isOn));
      } catch (ex) {
        say("The tracks did not load. " + ex.message);
      }
    });
    tracksButton.setAttribute("aria-pressed", "false");

    const group = (...buttons) => h("div", { class: "map-tools" }, buttons);
    return h(
      "div",
      { class: "map-toolbar", role: "toolbar", "aria-label": "Map tools", "aria-orientation": "vertical" },
      group(
        tools.iconButton("Zoom in", "plus", () => map.zoomAt(1)),
        tools.iconButton("Zoom out", "minus", () => map.zoomAt(-1)),
        tools.iconButton("Show all", "fit", fitAll),
      ),
      group(
        drawings.buttons.goTo,
        palettes.button,
        drawings.buttons.draw,
        drawings.buttons.range,
        drawings.buttons.route,
      ),
      group(
        tracksButton,
        tools.panelButton("Base map and symbols", "layers", () => tools.show("Base map and symbols", layers.content())),
        createFullScreenButton(tools, stage, say, lifetime.signal),
      ),
    );
  }

  async function render(ui) {
    const { h, api } = ui;
    const basemaps = await api("GET", "/api/basemaps");
    const canvas = h("canvas", { class: "map-canvas", role: "img", "aria-label": "Situation map" });
    const map = new SlippyMap(canvas, OPENING_VIEW);
    const notice = h("div", { class: "map-notice error", role: "status", hidden: true });
    const stage = h("div", { class: "map-stage" });
    const lifetime = new AbortController();
    const wideView = window.matchMedia(SIDE_BY_SIDE);
    let items = [];
    let hasFitted = false;
    // A point placed here is selected once the server's map feed has it.
    let justPlaced = "";

    function say(problem) {
      notice.textContent = problem;
      notice.hidden = !problem;
    }

    const toolUi = Object.assign({}, ui, {
      map: map,
      canvas: canvas,
      names: () => items.map((item) => item.label),
      onplaced: (uid) => {
        justPlaced = uid;
        return load();
      },
    });
    const tools = MapTools.create(toolUi);
    const drawings = MapDrawings.create(toolUi, tools);

    const layers = createLayers(ui, map, basemaps);
    const readouts = createReadouts(ui, map, canvas);
    const tracks = createTracks(ui, map);
    const lists = createLists(ui, pickFromList);
    const details = createDetails(ui, {
      canEdit: drawings.canEdit,
      edit: drawings.edit,
      isTrackShown: tracks.isOneShown,
      toggleTrack: async (uid) => (tracks.isOneShown() ? tracks.clearOne() : tracks.showOne(uid)),
      removed: async (uid) => {
        items = items.filter((item) => item.uid !== uid);
        select("");
        await load();
      },
    });
    const sideBody = h("div", { class: "body" });
    const sideDetails = h(
      "div",
      { class: "panel map-selected", hidden: true },
      h("div", { class: "head" }, "Selected"),
      sideBody,
    );

    const findSelected = () => items.find((item) => item.uid === map.selected);

    // Puts the details beside the map, or over it when the side is out of view.
    function placeDetails() {
      const hasSide = wideView.matches && !document.fullscreenElement;
      const selected = findSelected();
      sideDetails.hidden = !hasSide || !selected;
      if (tools.panel.contains(details.element)) tools.close();
      if (!selected) return;
      if (hasSide) {
        sideBody.replaceChildren(details.element);
        return;
      }
      tools.close();
      tools.show("Selected", details.element);
    }

    function select(uid) {
      map.selected = uid;
      tracks.clearOne();
      const selected = findSelected();
      details.show(selected ? selected.v : null);
      placeDetails();
      lists.update(items, uid);
      map.draw();
    }

    function pickFromList(uid) {
      select(uid);
      const selected = findSelected();
      if (selected) focusOn(map, selected.v);
      if (!wideView.matches) stage.scrollIntoView({ block: "start" });
    }

    function fitAll() {
      return map.fit(items, MAX_FIT_ZOOM);
    }

    function fitOnce() {
      const canFit = !hasFitted && items.length > 0 && document.body.contains(canvas);
      if (!canFit) return;
      map.resize();
      hasFitted = fitAll();
    }

    async function load() {
      items = (await api("GET", "/api/map")).map(itemOf);
      map.setMarkers(items);
      readouts.setCount(items.length);
      fitOnce();
      if (items.some((item) => item.uid === justPlaced)) {
        select(justPlaced);
        justPlaced = "";
        return;
      }
      const selected = findSelected();
      if (selected) details.show(selected.v);
      else if (map.selected) select("");
      lists.update(items, map.selected);
    }

    async function refresh() {
      try {
        await load();
        say("");
      } catch (ex) {
        say("The map is not updating. " + ex.message);
      }
    }

    const toolbar = createToolbar({ h, map, stage, lifetime, say, tools, drawings, layers, tracks, fitAll, toolUi });
    const open = h("div", { class: "map-open" }, notice, tools.hint, tools.panel);
    const controls = h("div", { class: "map-controls" }, toolbar, open);
    const footer = h("div", { class: "map-footer" }, readouts.elements);
    stage.append(canvas, h("div", { class: "map-overlay" }, controls, footer), layers.credit);

    map.onselect = (item) => select(item ? item.uid : "");
    wideView.addEventListener("change", placeDetails, { signal: lifetime.signal });
    document.addEventListener("fullscreenchange", placeDetails, { signal: lifetime.signal });

    await load();
    // The page is not on screen yet, and fitting the map needs its size.
    setTimeout(fitOnce, 0);
    const poll = setInterval(() => {
      if (document.body.contains(canvas)) {
        refresh();
        return;
      }
      clearInterval(poll);
      lifetime.abort();
      map.destroy();
    }, REFRESH_MS);

    return h("div", { class: "map-layout" }, stage, h("div", { class: "map-side" }, sideDetails, lists.element));
  }

  window.MapPage = { render: render };
})();
