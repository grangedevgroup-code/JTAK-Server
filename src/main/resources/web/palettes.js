"use strict";

(function () {
  // The map's point dropper, with ATAK's marker palettes, the uploaded icon sets and the form that places a point.

  const SWATCH_PX = 26;
  const SWATCH_MARGIN_PX = 4;
  const VEHICLE_SWATCH_PX = 56;
  const ICON_PX = 24;

  const OPAQUE_ALPHA = 0xff;
  const ALPHA_SHIFT = 24;
  const OPAQUE_WHITE_ARGB = "-1";
  const COLORS = [
    ["White", "ffffff"],
    ["Yellow", "ffff00"],
    ["Orange", "ff7700"],
    ["Red", "ff0000"],
    ["Magenta", "ff00ff"],
    ["Purple", "800080"],
    ["Blue", "0000ff"],
    ["Cyan", "00ffff"],
    ["Green", "00ff00"],
    ["Brown", "a0714f"],
    ["Black", "000000"],
  ];

  // ATAK's marker subtypes, each the part of the CoT type after the affiliation letter.
  const MARKER_SUBTYPES = [
    ["G", "Ground"],
    ["G-U-C-D", "Air Defense"],
    ["G-E-W-A", "Anti-Aircraft Artillery"],
    ["A", "Aircraft"],
    ["G-U-C-F", "Artillery"],
    ["G-I", "Building"],
    ["G-E-X-M", "Mine"],
    ["S", "Ship"],
    ["G-U-C-I-d", "Sniper"],
    ["G-U-C-D-M", "Surface to Air Missile"],
    ["G-E-V-A-T", "Tank"],
    ["G-U-C-I", "Troops"],
    ["G-E-V", "Vehicles"],
  ];
  const DEFAULT_SUBTYPE = "G";
  // The affiliations in the order ATAK shows them, with the letter ATAK starts a dropped marker's name with.
  const AFFILIATIONS = [
    { code: "u", title: "Unknown", letter: "U" },
    { code: "n", title: "Neutral", letter: "N" },
    { code: "h", title: "Hostile", letter: "R" },
    { code: "f", title: "Friendly", letter: "F" },
  ];

  const BATTLE_POSITION = "bpha";
  const MISSION_POINTS = [
    ["b-m-p-c-cp", "Control point"],
    ["b-m-p-c-ip", "Initial point"],
    [BATTLE_POSITION, "BP/HA"],
    ["b-m-p-w-GOTO", "Waypoint"],
    ["b-m-p-s-p-loc", "Sensor"],
    ["b-m-p-s-p-op", "Observation post"],
  ];
  const SPOT_TYPE = "b-m-p-s-m";
  const VEHICLE_TYPE = "u-d-v-m";
  const DEFAULT_ICON_TYPE = "a-u-G";
  const DEFAULT_VEHICLE_GROUP = "Aircraft";
  const DEFAULT_VEHICLE_COLOR = "ffffff";
  const DEFAULT_REFERENCE_BACKGROUND = "0000ff";
  const DEFAULT_REFERENCE_TEXT = "ffffff";

  // The palettes ATAK's point dropper lists before its icon sets.
  const PALETTES = [
    ["markers", "Markers"],
    ["mission", "Mission"],
    ["spot", "Spot Map"],
    ["vehicles", "Vehicle Models"],
    ["reference", "Reference Point"],
  ];
  const DEFAULT_PALETTE = "markers";
  const ICONSET_PREFIX = "set:";
  const UPLOAD_PALETTE = "upload";
  // The server keeps icons that sit outside any folder in this group.
  const NO_GROUP = "_";

  const KEEP_CHOICES = [
    ["60", "1 hour"],
    ["1440", "1 day"],
    ["10080", "7 days"],
    ["43200", "30 days"],
  ];
  const DEFAULT_KEEP_MINUTES = "1440";
  const MAX_NAME_CHARS = 200;

  // Turns RGB hex into the signed, fully opaque ARGB number TAK clients write.
  function argbOf(hex) {
    return (OPAQUE_ALPHA << ALPHA_SHIFT) | parseInt(hex, 16);
  }

  // ATAK names a dropped point by a lead, the day and the time, such as R.21.175526.
  function timeStampedName(lead) {
    const now = new Date();
    const two = (n) => String(n).padStart(2, "0");
    const clock = two(now.getHours()) + two(now.getMinutes()) + two(now.getSeconds());
    return lead + "." + two(now.getDate()) + "." + clock;
  }

  // The next free number after a name ATAK counts up, such as R 3 after R 2, or 4 after 3 with no prefix.
  function nextNumberedName(prefix, names) {
    const lead = prefix ? prefix + " " : "";
    const numbers = names
      .filter((name) => name.startsWith(lead))
      .map((name) => name.slice(lead.length))
      .filter((rest) => /^\d+$/.test(rest))
      .map(Number);
    return lead + (Math.max(0, ...numbers) + 1);
  }

  /*
   * Builds the point dropper for a map.
   * The ui object carries the dashboard's helpers, the map and its canvas, and the names already on the map.
   */
  function create(ui) {
    const { h, api, stored, store, field, flash, map, canvas } = ui;
    const body = h("div", { class: "drop-scroll" });
    const panel = h("section", { class: "drop-panel", "aria-label": "Add marker", hidden: true });
    const hint = h("div", { class: "map-hint", role: "status", hidden: true });
    const button = h("button", { type: "button", "aria-expanded": "false", onclick: toggle }, "Add marker");
    let iconSets = null;
    let iconSetError = "";

    panel.append(
      h(
        "div",
        { class: "drop-title" },
        h("span", null, "Add marker"),
        h("button", { type: "button", onclick: close }, "Close"),
      ),
      body,
    );

    function toggle() {
      const wasOpen = !panel.hidden;
      close();
      if (!wasOpen) showDropper();
    }

    function show(...content) {
      body.replaceChildren(...content);
      body.scrollTop = 0;
      panel.hidden = false;
      button.setAttribute("aria-expanded", "true");
      document.addEventListener("keydown", onKey);
    }

    function close() {
      stopPlacing();
      panel.hidden = true;
      button.setAttribute("aria-expanded", "false");
      document.removeEventListener("keydown", onKey);
    }

    function onKey(ev) {
      if (!document.body.contains(panel)) document.removeEventListener("keydown", onKey);
      else if (ev.key === "Escape") close();
    }

    function stopPlacing() {
      map.tool = null;
      canvas.classList.remove("placing");
      hint.hidden = true;
      hint.replaceChildren();
    }

    // Waits for a tap on the map, then asks for the point's details.
    function startPlacing(choice) {
      panel.hidden = true;
      canvas.classList.add("placing");
      hint.replaceChildren(
        choice.picture(),
        h("span", null, "Select a spot on the map"),
        h("button", { type: "button", onclick: close }, "Cancel"),
      );
      hint.hidden = false;
      map.tool = {
        tap: (lat, lon) => {
          stopPlacing();
          showForm(choice, lat, lon);
        },
      };
    }

    function options(choices, selected) {
      return choices.map(([value, title]) => h("option", { value: value, selected: value === selected }, title));
    }

    function showForm(choice, lat, lon) {
      const note = h("div");
      const name = h("input", { type: "text", value: choice.name(), required: true, maxlength: MAX_NAME_CHARS });
      const heading = h("input", { type: "number", value: 0, min: 0, max: 360, step: 1, required: true });
      const remarks = h("input", { type: "text" });
      const keep = h("select", null, options(KEEP_CHOICES, DEFAULT_KEEP_MINUTES));
      const place = async (ev) => {
        ev.preventDefault();
        const point = { name: name.value, lat: lat, lon: lon, remarks: remarks.value, minutes: Number(keep.value) };
        if (choice.request.model) point.course = Number(heading.value);
        try {
          const placed = await api("POST", choice.path || "/api/markers", Object.assign(point, choice.request));
          if (choice.placed) choice.placed();
          close();
          ui.onplaced(placed.uid);
        } catch (ex) {
          flash(note, "error", ex.message);
        }
      };
      show(
        note,
        h(
          "form",
          { class: "fields", onsubmit: place },
          field("Name", name),
          field("Position", h("span", { class: "mono" }, ui.fmtPos(lat, lon))),
          choice.request.model ? field("Heading", heading, "Degrees from true north") : null,
          field("Remarks", remarks),
          field("Keep for", keep),
          h(
            "div",
            { class: "actions" },
            h("button", { type: "submit", class: "primary" }, "Place marker"),
            " ",
            h("button", { type: "button", onclick: showDropper }, "Back"),
          ),
        ),
      );
      name.focus();
    }

    function swatchCanvas(sizePx, className, paint) {
      const ratio = window.devicePixelRatio || 1;
      const size = Math.round(sizePx * ratio);
      const c = h("canvas", { width: size, height: size, class: className, "aria-hidden": "true" });
      const ctx = c.getContext("2d");
      ctx.scale(ratio, ratio);
      paint(ctx);
      return c;
    }

    // Draws a point the way the map draws it.
    function pointSwatch(v) {
      return swatchCanvas(SWATCH_PX, "point-swatch", (ctx) => {
        const middle = SWATCH_PX / 2;
        const style = TakPoints.styleOf(v, {});
        if (style) TakPoints.draw(ctx, style, { v: v, label: "" }, middle, middle, null);
        else MilSym.draw(ctx, v.type, middle, middle, MilSym.fitSize(v.type, SWATCH_PX - SWATCH_MARGIN_PX), "#000");
      });
    }

    function vehicleSwatch(name, sizePx, className) {
      return swatchCanvas(sizePx, className, (ctx) => Vehicles.swatch(ctx, name, sizePx));
    }

    function labelSwatch(text, backgroundHex, textHex) {
      const box = h("span", { class: "label-swatch", "aria-hidden": "true" }, text);
      if (backgroundHex) box.style.background = "#" + backgroundHex;
      if (textHex) box.style.color = "#" + textHex;
      return box;
    }

    function choiceButton(picture, title, onclick) {
      return h(
        "button",
        { type: "button", class: "point-choice", title: title, onclick: onclick },
        picture,
        h("span", null, title),
      );
    }

    function colorChoice(name, label, selectedHex) {
      const swatch = ([title, hex]) => {
        const face = h("i");
        face.style.background = "#" + hex;
        const pick = h("input", { type: "radio", name: name, value: hex, checked: hex === selectedHex });
        pick.setAttribute("aria-label", title);
        return h("label", { class: "color-swatch", title: title }, pick, face);
      };
      return h("div", { class: "color-choice", role: "radiogroup", "aria-label": label }, COLORS.map(swatch));
    }

    function checkedHex(group) {
      return group.querySelector("input:checked").value;
    }

    function markersPalette(place) {
      const subtype = h(
        "select",
        { "aria-label": "Subtype" },
        options(MARKER_SUBTYPES, stored("jtak-marker-subtype", DEFAULT_SUBTYPE)),
      );
      const grid = h("div", { class: "point-grid" });
      const markerButton = (affiliation) => {
        const type = "a-" + affiliation.code + "-" + subtype.value;
        const icon = "COT_MAPPING_2525C/a-" + affiliation.code + "/" + type;
        const picture = () => pointSwatch({ type: type });
        const choice = {
          request: { type: type, icon: icon, color: OPAQUE_WHITE_ARGB },
          name: () => timeStampedName(affiliation.letter),
          picture: picture,
        };
        return choiceButton(picture(), affiliation.title, () => place(choice));
      };
      const fill = () => grid.replaceChildren(...AFFILIATIONS.map(markerButton));
      subtype.addEventListener("change", () => {
        store("jtak-marker-subtype", subtype.value);
        fill();
      });
      fill();
      return h("div", { class: "drop-form" }, subtype, grid);
    }

    function missionPalette(place) {
      const missionButton = ([type, title]) => {
        const isBattlePosition = type === BATTLE_POSITION;
        const picture = () =>
          isBattlePosition ? h("span", { class: "bpha-swatch", "aria-hidden": "true" }) : pointSwatch({ type: type });
        const choice = isBattlePosition
          ? { path: "/api/battle-positions", request: {}, name: () => nextNumberedName("BP HA", ui.names()) }
          : { request: { type: type, color: OPAQUE_WHITE_ARGB }, name: () => timeStampedName(ui.userName) };
        choice.picture = picture;
        return choiceButton(picture(), title, () => place(choice));
      };
      return h("div", { class: "point-grid" }, MISSION_POINTS.map(missionButton));
    }

    function spotPalette(place) {
      const spotButton = ([title, hex]) => {
        const argb = String(argbOf(hex));
        const spot = { type: SPOT_TYPE, icon: "COT_MAPPING_SPOTMAP/" + SPOT_TYPE + "/" + argb, color: argb };
        const picture = () => pointSwatch(spot);
        const choice = { request: spot, name: () => nextNumberedName(title.charAt(0), ui.names()), picture: picture };
        return choiceButton(picture(), title, () => place(choice));
      };
      const labelPicture = () => labelSwatch("Aa");
      const label = {
        request: { type: SPOT_TYPE, icon: "COT_MAPPING_SPOTMAP/" + SPOT_TYPE + "/LABEL", color: OPAQUE_WHITE_ARGB },
        name: () => nextNumberedName("", ui.names()),
        picture: labelPicture,
      };
      return h(
        "div",
        { class: "point-grid" },
        COLORS.map(spotButton),
        choiceButton(labelPicture(), "Label", () => place(label)),
      );
    }

    // ATAK's vehicle models, one group at a time, in a color or as outlines.
    function vehiclePalette(place) {
      const groups = Vehicles.groups.map((g) => [g, g]);
      const group = h(
        "select",
        { "aria-label": "Vehicle group" },
        options(groups, stored("jtak-vehicle-group", DEFAULT_VEHICLE_GROUP)),
      );
      const outline = h("input", { type: "checkbox", checked: stored("jtak-vehicle-outline", "off") === "on" });
      const colors = colorChoice("vehicle-color", "Color", stored("jtak-vehicle-color", DEFAULT_VEHICLE_COLOR));
      const grid = h("div", { class: "point-grid" });
      const vehicleButton = (vehicle) => {
        const pick = () => {
          const hex = checkedHex(colors);
          store("jtak-vehicle-color", hex);
          const model = {
            name: vehicle.name,
            category: vehicle.group,
            outline: outline.checked,
            height: vehicle.height,
          };
          place({
            request: { type: VEHICLE_TYPE, model: model, color: String(argbOf(hex)) },
            name: () => vehicle.name,
            picture: () => vehicleSwatch(vehicle.name, SWATCH_PX, "point-swatch"),
          });
        };
        return choiceButton(vehicleSwatch(vehicle.name, VEHICLE_SWATCH_PX, "vehicle-swatch"), vehicle.name, pick);
      };
      const fill = () => grid.replaceChildren(...Vehicles.list(group.value).map(vehicleButton));
      group.addEventListener("change", () => {
        store("jtak-vehicle-group", group.value);
        fill();
      });
      outline.addEventListener("change", () => store("jtak-vehicle-outline", outline.checked ? "on" : "off"));
      fill();
      const outlineRow = h("label", { class: "check" }, outline, "Outline only");
      return h("div", { class: "drop-form" }, group, outlineRow, colors, grid);
    }

    // Name boxes in chosen colors, named by the prefix and index.
    function referencePalette(place, naming) {
      const note = h("div");
      const background = colorChoice(
        "reference-background",
        "Background",
        stored("jtak-reference-background", DEFAULT_REFERENCE_BACKGROUND),
      );
      const text = colorChoice("reference-text", "Text", stored("jtak-reference-text", DEFAULT_REFERENCE_TEXT));
      const start = () => {
        if (!naming.isSet()) {
          flash(note, "error", "Set a prefix and an index first, such as A and 1.");
          return;
        }
        const backgroundHex = checkedHex(background);
        const textHex = checkedHex(text);
        store("jtak-reference-background", backgroundHex);
        store("jtak-reference-text", textHex);
        const box = { background: argbOf(backgroundHex), text: argbOf(textHex) };
        place({
          request: { type: SPOT_TYPE, color: String(box.background), box: box },
          name: () => "",
          picture: () => labelSwatch("A1", backgroundHex, textHex),
        });
      };
      return h(
        "div",
        { class: "drop-form" },
        note,
        h("div", { class: "drop-label" }, "Background"),
        background,
        h("div", { class: "drop-label" }, "Text"),
        text,
        h("button", { type: "button", class: "primary", onclick: start }, "Place reference point"),
      );
    }

    // One icon set, showing one of its groups or the icons a search finds.
    function iconSetPalette(set, place) {
      const groups = [...new Set(set.icons.map((icon) => icon.group))];
      const titles = groups.map((g) => [g, g === NO_GROUP ? "Ungrouped" : g]);
      const group = h("select", { "aria-label": "Group" }, options(titles, groups[0]));
      const search = h("input", { type: "text", placeholder: "Search icons", "aria-label": "Search icons" });
      const grid = h("div", { class: "icon-grid" });
      const iconButton = (icon) => {
        const path = set.uid + "/" + icon.group + "/" + icon.name;
        const title = icon.name.replace(/\.[a-z]+$/i, "");
        const picture = () =>
          h("img", { src: TakPoints.iconUrl(path), alt: "", loading: "lazy", width: ICON_PX, height: ICON_PX });
        const choice = {
          request: { type: icon.type || DEFAULT_ICON_TYPE, icon: path, color: OPAQUE_WHITE_ARGB },
          name: () => nextNumberedName(title, ui.names()),
          picture: picture,
        };
        const attributes = { type: "button", class: "icon-choice", title: title, "aria-label": title };
        return h("button", Object.assign(attributes, { onclick: () => place(choice) }), picture());
      };
      const fill = () => {
        const words = search.value.trim().toLowerCase();
        const isShown = (icon) => (words ? icon.name.toLowerCase().includes(words) : icon.group === group.value);
        const found = set.icons.filter(isShown).map(iconButton);
        grid.replaceChildren(...(found.length ? found : [h("div", { class: "hint" }, "No icons match.")]));
      };
      group.addEventListener("change", () => {
        search.value = "";
        fill();
      });
      search.addEventListener("input", fill);
      fill();
      return h("div", { class: "drop-form" }, group, search, grid);
    }

    function uploadPalette() {
      const note = h("div");
      const file = h("input", { type: "file", accept: ".zip", required: true });
      const upload = async (ev) => {
        ev.preventDefault();
        try {
          const r = await fetch("/Marti/api/iconset", {
            method: "POST",
            credentials: "same-origin",
            headers: { "Content-Type": "application/zip" },
            body: file.files[0],
          });
          const answer = await r.text();
          if (!r.ok) throw new Error(answer || "The icon set could not be uploaded.");
          store("jtak-palette", ICONSET_PREFIX + answer.trim());
          await loadIconSets();
          showDropper();
        } catch (ex) {
          flash(note, "error", ex.message);
        }
      };
      return h(
        "form",
        { class: "drop-form", onsubmit: upload },
        note,
        file,
        h("div", { class: "hint" }, "An ATAK icon set (.zip) with an iconset.xml inside."),
        h("button", { type: "submit", class: "primary" }, "Upload"),
      );
    }

    async function loadIconSets() {
      try {
        iconSets = await api("GET", "/api/iconsets");
        iconSetError = "";
      } catch (ex) {
        iconSetError = ex.message;
      }
    }

    // The prefix and index, which ATAK uses in place of a point's usual name and counts up.
    function dropNaming(palette) {
      const prefixKey = "jtak-drop-prefix-" + palette;
      const indexKey = "jtak-drop-index-" + palette;
      const box = (key, title, attributes) => {
        const shared = { type: "text", value: stored(key, ""), placeholder: title, "aria-label": title };
        const input = h("input", Object.assign(shared, attributes));
        input.addEventListener("input", () => store(key, input.value));
        return input;
      };
      const prefix = box(prefixKey, "Name prefix");
      const index = box(indexKey, "Index", { inputmode: "numeric" });
      const isSet = () => prefix.value.trim() !== "" && /^\d+$/.test(index.value.trim());
      return {
        row: h("div", { class: "drop-naming" }, prefix, index),
        isSet: isSet,
        apply(choice) {
          if (!isSet()) return choice;
          const name = prefix.value.trim() + " " + index.value.trim();
          const next = String(Number(index.value.trim()) + 1);
          return Object.assign({}, choice, { name: () => name, placed: () => store(indexKey, next) });
        },
      };
    }

    function paletteBody(key, naming) {
      const place = (choice) => startPlacing(naming.apply(choice));
      if (key === "markers") return markersPalette(place);
      if (key === "mission") return missionPalette(place);
      if (key === "spot") return spotPalette(place);
      if (key === "vehicles") return vehiclePalette(place);
      if (key === "reference") return referencePalette(place, naming);
      return iconSetPalette(
        iconSets.find((set) => ICONSET_PREFIX + set.uid === key),
        place,
      );
    }

    function paletteChoices() {
      const sets = (iconSets || []).map((set) => [ICONSET_PREFIX + set.uid, set.name]);
      const upload = ui.isAdmin ? [[UPLOAD_PALETTE, "Upload an icon set"]] : [];
      return PALETTES.concat(sets, upload);
    }

    function showDropper() {
      const choices = paletteChoices();
      const wanted = stored("jtak-palette", DEFAULT_PALETTE);
      const isKnown = choices.some(([key]) => key === wanted);
      const palette = h("select", { "aria-label": "Palette" }, options(choices, isKnown ? wanted : DEFAULT_PALETTE));
      const slot = h("div");
      const render = () => {
        if (palette.value === UPLOAD_PALETTE) {
          slot.replaceChildren(uploadPalette());
          return;
        }
        const naming = dropNaming(palette.value);
        slot.replaceChildren(naming.row, paletteBody(palette.value, naming));
      };
      palette.addEventListener("change", () => {
        if (palette.value !== UPLOAD_PALETTE) store("jtak-palette", palette.value);
        render();
      });
      render();
      const problem = iconSetError ? h("div", { class: "error" }, "Icon sets did not load. " + iconSetError) : "";
      show(problem, palette, slot);
      if (iconSets === null && !iconSetError)
        loadIconSets().then(() => {
          if (document.body.contains(palette) && !panel.hidden) showDropper();
        });
    }

    return { button: button, panel: panel, hint: hint };
  }

  window.PointPalettes = { create: create };
})();
