import { h } from "./dom.js";
import { store, stored } from "./storage.js";

const THEME_KEY = "jtak-theme";

export const app = document.getElementById("app");

export function theme() {
  return stored(THEME_KEY, "dark") === "light" ? "light" : "dark";
}

export function applyTheme(t) {
  document.documentElement.dataset.theme = t;
  for (const b of document.querySelectorAll(".themetoggle")) {
    b.setAttribute("aria-label", t === "dark" ? "Switch to light mode" : "Switch to dark mode");
    b.title = b.getAttribute("aria-label");
    b.setAttribute("aria-pressed", String(t === "dark"));
  }
  window.dispatchEvent(new Event("jtak-theme"));
}

export function themeToggle() {
  const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  svg.setAttribute("viewBox", "0 0 24 24");
  svg.setAttribute("width", "22");
  svg.setAttribute("height", "22");
  svg.setAttribute("aria-hidden", "true");
  svg.innerHTML =
    '<path class="moon" d="M20.5 14.6A8.5 8.5 0 0 1 9.4 3.5a8.5 8.5 0 1 0 11.1 11.1z"/>' +
    '<g class="sun"><circle cx="12" cy="12" r="4.2"/><path d="M12 1.8v2.6M12 19.6v2.6M1.8 12h2.6M19.6 12h2.6M4.8 4.8l1.8 1.8M17.4 17.4l1.8 1.8M4.8 19.2l1.8-1.8M17.4 6.6l1.8-1.8"/></g>';
  const b = h(
    "button",
    {
      type: "button",
      class: "themetoggle",
      onclick: () => {
        const next = theme() === "dark" ? "light" : "dark";
        store(THEME_KEY, next);
        applyTheme(next);
      },
    },
    svg,
  );
  return b;
}

document.documentElement.dataset.theme = theme();
