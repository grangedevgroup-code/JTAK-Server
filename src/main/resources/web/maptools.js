"use strict";

(function () {
  // What the map's tools share, which is their colors and names, the panel they open in and the hint above the map.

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
  const OPAQUE_PERCENT = 100;
  const CHANNEL_MAX = 0xff;
  const ALPHA_SHIFT = 24;
  const HEX_RADIX = 16;

  const KEEP_CHOICES = [
    ["60", "1 hour"],
    ["1440", "1 day"],
    ["10080", "7 days"],
    ["43200", "30 days"],
  ];
  const DEFAULT_KEEP_MINUTES = "1440";
  const MAX_NAME_CHARS = 200;
  const TOOLBAR_ICON_PX = 24;

  // Turns RGB hex and an opacity into the signed ARGB number TAK clients write.
  function argbOf(hex, percent = OPAQUE_PERCENT) {
    const alpha = Math.round((percent * CHANNEL_MAX) / OPAQUE_PERCENT);
    return (alpha << ALPHA_SHIFT) | parseInt(hex, HEX_RADIX);
  }

  function cssOf(hex, percent) {
    const channels = hex.match(/../g).map((pair) => parseInt(pair, HEX_RADIX));
    return "rgba(" + channels.join(",") + "," + percent / OPAQUE_PERCENT + ")";
  }

  // Reads a color from the server back into RGB hex and an opacity in percent.
  function colorParts(css) {
    const found = /^rgba\((\d+),(\d+),(\d+),([\d.]+)\)$/.exec(css || "");
    if (!found) return null;
    const [red, green, blue, alpha] = found.slice(1).map(Number);
    const hex = [red, green, blue].map((channel) => channel.toString(HEX_RADIX).padStart(2, "0")).join("");
    return { hex: hex, percent: Math.round(alpha * OPAQUE_PERCENT) };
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

  // The buttons and form fields the map's tools are made of.
  function createControls({ h, field }) {
    function options(choices, selected) {
      return choices.map(([value, title]) => h("option", { value: value, selected: value === selected }, title));
    }

    function colorChoice(name, label, selectedHex) {
      const isListed = COLORS.some(([, hex]) => hex === selectedHex);
      const colors = isListed ? COLORS : [["Current color", selectedHex], ...COLORS];
      const swatch = ([title, hex]) => {
        const face = h("i");
        face.style.background = "#" + hex;
        const attributes = { type: "radio", name: name, value: hex, checked: hex === selectedHex, "aria-label": title };
        return h("label", { class: "color-swatch", title: title }, h("input", attributes), face);
      };
      return h("div", { class: "color-choice", role: "radiogroup", "aria-label": label }, colors.map(swatch));
    }

    function checkedHex(group) {
      return group.querySelector("input:checked").value;
    }

    function choiceButton(picture, title, onclick) {
      return h(
        "button",
        { type: "button", class: "point-choice", title: title, onclick: onclick },
        picture,
        h("span", null, title),
      );
    }

    function nameInput(value) {
      return h("input", { type: "text", value: value, required: true, maxlength: MAX_NAME_CHARS });
    }

    // The remarks and how long to keep it, which every point and drawing asks for last.
    function closingFields(remarksText) {
      const remarks = h("input", { type: "text", value: remarksText || "" });
      const keep = h("select", null, options(KEEP_CHOICES, DEFAULT_KEEP_MINUTES));
      return {
        rows: [field("Remarks", remarks), field("Keep for", keep)],
        read: () => ({ remarks: remarks.value, minutes: Number(keep.value) }),
      };
    }

    function iconButton(label, iconName, onclick) {
      const attributes = { type: "button", class: "icon-button", title: label, "aria-label": label, onclick: onclick };
      return h("button", attributes, Icon(iconName, TOOLBAR_ICON_PX));
    }

    return {
      options: options,
      colorChoice: colorChoice,
      checkedHex: checkedHex,
      choiceButton: choiceButton,
      nameInput: nameInput,
      closingFields: closingFields,
      iconButton: iconButton,
    };
  }

  // Builds the tool panel and hint for one map, where only one tool is in use at a time.
  function create(ui) {
    const { h, flash, map, canvas } = ui;
    const controls = createControls(ui);
    const heading = h("span");
    const body = h("div", { class: "drop-scroll" });
    const closeButton = h("button", { type: "button", class: "icon-button", "aria-label": "Close", title: "Close" });
    const panel = h(
      "section",
      { class: "drop-panel", hidden: true },
      h("div", { class: "drop-title" }, heading, closeButton),
      body,
    );
    const hint = h("div", { class: "map-hint", role: "status", hidden: true });
    const panelButtons = [];
    // The drawing or placing that map taps go to, or null when taps select items.
    let session = null;

    closeButton.append(Icon("close"));
    closeButton.addEventListener("click", close);

    function onKey(ev) {
      if (!document.body.contains(panel)) {
        document.removeEventListener("keydown", onKey);
        return;
      }
      if (ev.key === "Escape") {
        close();
        return;
      }
      const isTyping = ev.target.closest && ev.target.closest("input, select, textarea, button");
      if (!session || isTyping) return;
      const isUndo = ev.key === "Backspace" || (ev.key === "z" && (ev.ctrlKey || ev.metaKey));
      if (ev.key === "Enter" && session.finish) session.finish();
      if (isUndo && session.undo) {
        ev.preventDefault();
        session.undo();
      }
    }

    function show(title, ...content) {
      heading.textContent = title;
      panel.setAttribute("aria-label", title);
      body.replaceChildren(...content.flat().filter(Boolean));
      body.scrollTop = 0;
      panel.hidden = false;
      document.addEventListener("keydown", onKey);
    }

    function hidePanel() {
      panel.hidden = true;
      for (const button of panelButtons) button.setAttribute("aria-expanded", "false");
    }

    // Stops taking taps but leaves a finished sketch on the map while its form is open.
    function endSession() {
      session = null;
      map.tool = null;
      canvas.classList.remove("placing");
      hint.hidden = true;
      hint.replaceChildren();
    }

    function close() {
      endSession();
      hidePanel();
      document.removeEventListener("keydown", onKey);
      map.sketch = null;
      map.draw();
    }

    // Sends map taps to a drawing or placing until it ends, with what to do shown over the map.
    function begin(next, text, ...extras) {
      close();
      session = next;
      map.tool = Object.assign({ drags: false, hover: () => {} }, next);
      canvas.classList.add("placing");
      const cancel = h("button", { type: "button", onclick: close }, "Cancel");
      hint.replaceChildren(h("span", null, text), ...extras.filter(Boolean), cancel);
      hint.hidden = false;
      document.addEventListener("keydown", onKey);
    }

    // A form in the panel that stays open and says why when the server turns it down.
    function showForm(title, rows, action) {
      const note = h("div");
      const submit = async (ev) => {
        ev.preventDefault();
        try {
          await action.run();
        } catch (ex) {
          flash(note, "error", ex.message);
        }
      };
      const back = h("button", { type: "button", onclick: action.back || close }, action.back ? "Back" : "Cancel");
      const buttons = h(
        "div",
        { class: "actions" },
        h("button", { type: "submit", class: "primary" }, action.label),
        back,
      );
      show(title, note, h("form", { class: "fields", onsubmit: submit }, rows.flat(), buttons));
      const first = body.querySelector("input[type=text]");
      if (first) first.focus();
    }

    // A toolbar button that opens a panel, or closes it when it is already open.
    function panelButton(label, iconName, open) {
      const button = controls.iconButton(label, iconName, () => {
        const wasOpen = button.getAttribute("aria-expanded") === "true";
        close();
        if (wasOpen) return;
        open();
        button.setAttribute("aria-expanded", "true");
      });
      button.setAttribute("aria-expanded", "false");
      panelButtons.push(button);
      return button;
    }

    return Object.assign(controls, {
      panel: panel,
      hint: hint,
      show: show,
      close: close,
      begin: begin,
      endSession: endSession,
      showForm: showForm,
      panelButton: panelButton,
    });
  }

  window.MapTools = {
    COLORS: COLORS,
    argbOf: argbOf,
    cssOf: cssOf,
    colorParts: colorParts,
    nextNumberedName: nextNumberedName,
    create: create,
  };
})();
