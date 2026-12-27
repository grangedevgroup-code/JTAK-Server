"use strict";

(function () {
  // The map's point dropper, with ATAK's marker palettes, the uploaded icon sets and the form that places a point.

  const SWATCH_PX = 26;
  const SWATCH_MARGIN_PX = 4;
  const VEHICLE_SWATCH_PX = 56;
  const ICON_PX = 24;

  const OPAQUE_WHITE_ARGB = "-1";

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

  // ATAK names a dropped point by a lead, the day and the time, such as R.21.175526.
  function timeStampedName(lead) {
    const now = new Date();
    const two = (n) => String(n).padStart(2, "0");
    const clock = two(now.getHours()) + two(now.getMinutes()) + two(now.getSeconds());
    return lead + "." + two(now.getDate()) + "." + clock;
  }

  function swatchCanvas(h, sizePx, className, paint) {
    const ratio = window.devicePixelRatio;
    const size = Math.round(sizePx * ratio);
    const c = h("canvas", { width: size, height: size, class: className, "aria-hidden": "true" });
    const ctx = c.getContext("2d");
    ctx.scale(ratio, ratio);
    paint(ctx);
    return c;
  }

  // Draws a point the way the map draws it.
  function pointSwatch(h, v) {
    return swatchCanvas(h, SWATCH_PX, "point-swatch", (ctx) => {
      const middle = SWATCH_PX / 2;
      const style = TakPoints.styleOf(v, {});
      if (style) TakPoints.draw(ctx, style, { v: v, label: "" }, middle, middle, null);
      else MilSym.draw(ctx, v.type, middle, middle, MilSym.fitSize(v.type, SWATCH_PX - SWATCH_MARGIN_PX), "#000");
    });
  }

  function vehicleSwatch(h, name, sizePx, className) {
    return swatchCanvas(h, sizePx, className, (ctx) => Vehicles.swatch(ctx, name, sizePx));
  }

  function labelSwatch(h, text, backgroundHex, textHex) {
    const box = h("span", { class: "label-swatch", "aria-hidden": "true" }, text);
    if (backgroundHex) box.style.background = "#" + backgroundHex;
    if (textHex) box.style.color = "#" + textHex;
    return box;
  }

  function markersPalette(kit, place) {
    const { h, stored, store, options, choiceButton } = kit;
    const subtype = h(
      "select",
      { "aria-label": "Subtype" },
      options(MARKER_SUBTYPES, stored("jtak-marker-subtype", DEFAULT_SUBTYPE)),
    );
    const grid = h("div", { class: "point-grid" });
    const markerButton = (affiliation) => {
      const type = "a-" + affiliation.code + "-" + subtype.value;
      const icon = "COT_MAPPING_2525C/a-" + affiliation.code + "/" + type;
      const picture = () => pointSwatch(h, { type: type });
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

  function missionPalette(kit, place) {
    const { h, drawings, userName, choiceButton } = kit;
    const battlePosition = {
      place: drawings.placeBattlePosition,
      name: drawings.nextBattlePositionName,
      picture: () => h("span", { class: "bpha-swatch", "aria-hidden": "true" }),
    };
    const missionPoint = (type) => ({
      request: { type: type, color: OPAQUE_WHITE_ARGB },
      name: () => timeStampedName(userName),
      picture: () => pointSwatch(h, { type: type }),
    });
    const missionButton = ([type, title]) => {
      const choice = type === BATTLE_POSITION ? battlePosition : missionPoint(type);
      return choiceButton(choice.picture(), title, () => place(choice));
    };
    return h("div", { class: "point-grid" }, MISSION_POINTS.map(missionButton));
  }

  function spotPalette(kit, place) {
    const { h, numberedName, choiceButton } = kit;
    const spotButton = ([title, hex]) => {
      const argb = String(MapTools.argbOf(hex));
      const spot = { type: SPOT_TYPE, icon: "COT_MAPPING_SPOTMAP/" + SPOT_TYPE + "/" + argb, color: argb };
      const picture = () => pointSwatch(h, spot);
      const choice = { request: spot, name: () => numberedName(title.charAt(0)), picture: picture };
      return choiceButton(picture(), title, () => place(choice));
    };
    const labelPicture = () => labelSwatch(h, "Aa");
    const label = {
      request: { type: SPOT_TYPE, icon: "COT_MAPPING_SPOTMAP/" + SPOT_TYPE + "/LABEL", color: OPAQUE_WHITE_ARGB },
      name: () => numberedName(""),
      picture: labelPicture,
    };
    return h(
      "div",
      { class: "point-grid" },
      MapTools.COLORS.map(spotButton),
      choiceButton(labelPicture(), "Label", () => place(label)),
    );
  }

  // ATAK's vehicle models, one group at a time, in a color or as outlines.
  function vehiclePalette(kit, place) {
    const { h, stored, store, options, colorChoice, checkedHex, choiceButton } = kit;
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
          request: { type: VEHICLE_TYPE, model: model, color: String(MapTools.argbOf(hex)) },
          name: () => vehicle.name,
          picture: () => vehicleSwatch(h, vehicle.name, SWATCH_PX, "point-swatch"),
        });
      };
      return choiceButton(vehicleSwatch(h, vehicle.name, VEHICLE_SWATCH_PX, "vehicle-swatch"), vehicle.name, pick);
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
  function referencePalette(kit, place, naming) {
    const { h, stored, store, flash, colorChoice, checkedHex } = kit;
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
      const box = { background: MapTools.argbOf(backgroundHex), text: MapTools.argbOf(textHex) };
      place({
        request: { type: SPOT_TYPE, color: String(box.background), box: box },
        picture: () => labelSwatch(h, "A1", backgroundHex, textHex),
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
  function iconSetPalette(kit, set, place) {
    const { h, numberedName, options } = kit;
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
        name: () => numberedName(title),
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

  // The prefix and index, which ATAK uses in place of a point's usual name and counts up.
  function dropNaming(kit, palette) {
    const { h, stored, store } = kit;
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

  // Builds the point dropper, which opens in the map's tool panel.
  function create(ui, tools, drawings) {
    const { h, api, requireAccepted, stored, store, field, flash } = ui;
    const button = tools.panelButton("Add marker", "pin", openDropper);
    let iconSets = null;
    let iconSetError = "";

    // What the palettes need to draw their choices and remember the last ones.
    const kit = Object.assign({}, ui, tools, {
      drawings: drawings,
      numberedName: (prefix) => MapTools.nextNumberedName(prefix, ui.names()),
    });

    // Waits for a tap on the map, then asks for the point's details.
    function startPlacing(choice) {
      const tap = (lat, lon) => {
        tools.endSession();
        if (choice.place) choice.place(lat, lon, choice);
        else showForm(choice, lat, lon);
      };
      tools.begin({ tap: tap }, "Select a spot on the map", choice.picture());
    }

    function showForm(choice, lat, lon) {
      const name = tools.nameInput(choice.name());
      const heading = h("input", { type: "number", value: 0, min: 0, max: 360, step: 1, required: true });
      const closing = tools.closingFields();
      const hasHeading = Boolean(choice.request.model);
      const run = async () => {
        const point = { name: name.value, lat: lat, lon: lon, course: hasHeading ? Number(heading.value) : undefined };
        const placed = await api("POST", "/api/markers", Object.assign(point, closing.read(), choice.request));
        if (choice.placed) choice.placed();
        tools.close();
        await ui.onplaced(placed.uid);
      };
      const position = h("span", { class: "mono" }, MapGeo.toMgrs(lat, lon), h("br"), ui.fmtPos(lat, lon));
      const rows = [field("Name", name), field("Position", position)];
      if (hasHeading) rows.push(field("Heading", heading, "Degrees from true north"));
      tools.showForm("New marker", [...rows, ...closing.rows], {
        label: "Place marker",
        run: run,
        back: openDropper,
      });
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
          await requireAccepted(r);
          store("jtak-palette", ICONSET_PREFIX + (await r.text()).trim());
          await loadIconSets();
          openDropper();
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

    function paletteBody(key, naming) {
      const place = (choice) => startPlacing(naming.apply(choice));
      if (key === "markers") return markersPalette(kit, place);
      if (key === "mission") return missionPalette(kit, place);
      if (key === "spot") return spotPalette(kit, place);
      if (key === "vehicles") return vehiclePalette(kit, place);
      if (key === "reference") return referencePalette(kit, place, naming);
      return iconSetPalette(
        kit,
        iconSets.find((set) => ICONSET_PREFIX + set.uid === key),
        place,
      );
    }

    function paletteChoices() {
      const sets = (iconSets || []).map((set) => [ICONSET_PREFIX + set.uid, set.name]);
      const upload = ui.isAdmin ? [[UPLOAD_PALETTE, "Upload an icon set"]] : [];
      return PALETTES.concat(sets, upload);
    }

    function openDropper() {
      showDropper(stored("jtak-palette", DEFAULT_PALETTE));
    }

    function showDropper(wanted) {
      const palette = h("select", { "aria-label": "Palette" });
      const problem = h("div", { class: "error" });
      const slot = h("div");
      const listPalettes = () => {
        const choices = paletteChoices();
        const isKnown = choices.some(([key]) => key === wanted);
        palette.replaceChildren(...tools.options(choices, isKnown ? wanted : DEFAULT_PALETTE));
        problem.textContent = "Icon sets did not load. " + iconSetError;
        problem.hidden = !iconSetError;
      };
      const render = () => {
        if (palette.value === UPLOAD_PALETTE) {
          slot.replaceChildren(uploadPalette());
          return;
        }
        const naming = dropNaming(kit, palette.value);
        slot.replaceChildren(naming.row, paletteBody(palette.value, naming));
      };
      palette.addEventListener("change", () => {
        wanted = palette.value;
        if (palette.value !== UPLOAD_PALETTE) store("jtak-palette", palette.value);
        render();
      });
      listPalettes();
      render();
      tools.show("Add marker", problem, palette, slot);
      if (iconSets === null && !iconSetError)
        loadIconSets().then(() => {
          const shown = palette.value;
          listPalettes();
          // The form keeps what was typed or chosen in it, unless the wanted palette arrived only now.
          if (palette.value !== shown) render();
        });
    }

    return { button: button };
  }

  window.PointPalettes = { create: create };
})();
