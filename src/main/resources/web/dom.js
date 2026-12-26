export function h(tag, attrs, ...kids) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs || {})) {
    if (v === null || v === undefined || v === false) continue;
    if (k.startsWith("on")) el.addEventListener(k.slice(2), v);
    else if (k === "class") el.className = v;
    else if (k === "value") el.value = v;
    else if (k === "checked") el.checked = !!v;
    else el.setAttribute(k, v === true ? "" : v);
  }
  for (const kid of kids.flat(Infinity)) {
    if (kid === null || kid === undefined || kid === false) continue;
    el.append(kid instanceof Node ? kid : document.createTextNode(String(kid)));
  }
  return el;
}

export function panel(title, body, tools) {
  return h(
    "div",
    { class: "panel" },
    h("div", { class: "head" }, h("span", null, title), tools ? h("span", null, tools) : null),
    body,
  );
}

export function table(cols, rows, emptyText) {
  if (!rows.length) return h("div", { class: "empty" }, emptyText || "No records.");
  return h(
    "div",
    { class: "scroll" },
    h(
      "table",
      { class: "data" },
      h(
        "thead",
        null,
        h(
          "tr",
          null,
          cols.map((c) => h("th", null, c[0])),
        ),
      ),
      h(
        "tbody",
        null,
        rows.map((r) =>
          h(
            "tr",
            null,
            cols.map((c) => {
              const v = c[1](r);
              return h("td", { class: c[2] || null }, v);
            }),
          ),
        ),
      ),
    ),
  );
}

export function kv(pairs) {
  return h(
    "table",
    { class: "data kv" },
    h(
      "tbody",
      null,
      pairs.filter((p) => p).map(([k, v]) => h("tr", null, h("th", null, k), h("td", null, v))),
    ),
  );
}

export function message(kind, text) {
  return h("div", { class: kind }, text);
}

export function flash(host, kind, text) {
  host.replaceChildren(message(kind, text));
}

export function field(label, input, hint) {
  return [h("label", null, label), h("div", null, input, hint ? h("div", { class: "hint" }, hint) : null)];
}

export function btn(label, attrs) {
  return h("button", Object.assign({ type: "button" }, attrs || {}), label);
}

/** A button that copies what a box holds, or selects it for the keyboard where the browser does not allow copying. */
export function copyButton(label, box) {
  const result = h("span", { class: "hint" });
  const copy = async () => {
    try {
      await navigator.clipboard.writeText(box.value);
      result.textContent = " Copied.";
    } catch (ex) {
      box.select();
      result.textContent = " Press Ctrl+C to copy.";
    }
  };
  return h("span", null, btn(label, { onclick: copy }), result);
}

// Wraps a click handler so a failure is shown in the note.
export function errorReporter(note) {
  return (handler) => async () => {
    try {
      await handler();
    } catch (ex) {
      flash(note, "error", ex.message);
    }
  };
}
