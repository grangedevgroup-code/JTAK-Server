import { stopCalls } from "./calls.js";
import { h } from "./dom.js";
import { announce, visiblePages } from "./router.js";
import { api, session } from "./session.js";
import { renderLogin } from "./signin.js";
import { store, stored } from "./storage.js";
import { app, applyTheme, theme, themeToggle } from "./theme.js";

// Icon sizes in pixels.
const ICON_SIZE_PX = { toolbar: 26, nav: 44 };

export function renderShell() {
  const nav = h("nav", { class: "navmenu", id: "navmenu", hidden: true, "aria-label": "Tools" });
  const viewButton = h("button", { type: "button", class: "menuaction" });
  const setView = (v) => {
    nav.classList.toggle("view-grid", v === "grid");
    nav.classList.toggle("view-list", v === "list");
    const next = v === "grid" ? "list" : "grid";
    viewButton.dataset.view = next;
    viewButton.title = next === "list" ? "List" : "Grid";
    viewButton.setAttribute("aria-label", next === "list" ? "Show tools as a list" : "Show tools as a grid");
    viewButton.replaceChildren(Icon(next === "list" ? "viewlist" : "viewgrid", ICON_SIZE_PX.toolbar));
    store("jtak-menu-view", v);
  };
  viewButton.addEventListener("click", (e) => {
    e.stopPropagation();
    setView(viewButton.dataset.view);
  });
  const closeButton = h(
    "button",
    { type: "button", class: "menuaction", title: "Close", "aria-label": "Close tools" },
    Icon("close", ICON_SIZE_PX.toolbar),
  );
  nav.append(
    h("div", { class: "menuhead" }, h("b", null, "Tools"), h("div", { class: "menuactions" }, viewButton, closeButton)),
  );
  const items = toolLinks();
  nav.append(
    items,
    h(
      "div",
      { class: "who" },
      "Signed in as ",
      h("b", null, session.me.name),
      session.me.admin ? " (administrator)" : "",
    ),
  );
  const saved = stored("jtak-menu-view", "grid");
  setView(saved === "list" ? "list" : "grid");
  const main = h("div", { class: "main", id: "main" });
  const toggle = menuToggle();
  const wide = window.matchMedia("(min-width: 1100px)");
  const setOpen = (open) => {
    nav.hidden = !open;
    toggle.setAttribute("aria-expanded", String(open));
    document.body.classList.toggle("menu-docked", open && wide.matches);
    store("jtak-menu-open", open ? "1" : "0");
    window.dispatchEvent(new Event("resize"));
  };
  const close = () => setOpen(false);
  toggle.addEventListener("click", (e) => {
    e.stopPropagation();
    setOpen(nav.hidden);
  });
  closeButton.addEventListener("click", (e) => {
    e.stopPropagation();
    close();
  });
  nav.addEventListener("click", (e) => {
    if (e.target.closest("a") && !wide.matches) close();
  });
  document.addEventListener("click", (e) => {
    if (!nav.hidden && !wide.matches && !nav.contains(e.target)) close();
  });
  document.addEventListener("keydown", (e) => {
    if (e.key === "Escape" && !nav.hidden) close();
  });
  wide.addEventListener("change", () => {
    document.body.classList.toggle("menu-docked", !nav.hidden && wide.matches);
    window.dispatchEvent(new Event("resize"));
  });
  app.replaceChildren(
    h(
      "div",
      { class: "navbar" },
      h(
        "a",
        { class: "brand", href: "#/overview", "aria-label": "JTAK Server" },
        h("img", { src: "/web/logo-96.png", alt: "JTAK", width: 42, height: 42 }),
      ),
      h("div", { class: "navtools" }, themeToggle(), toggle),
      nav,
    ),
    main,
    h("div", { class: "footer", id: "footer" }),
  );
  applyTheme(theme());
  const wasOpen = stored("jtak-menu-open", "0") === "1";
  setOpen(wasOpen && wide.matches);
  updateToolbar();
}

function toolLinks() {
  const items = h("div", { class: "items" });
  for (const p of visiblePages()) {
    items.append(
      h(
        "a",
        { href: "#/" + p.id, "data-page": p.id, title: p.title },
        Icon(p.icon, ICON_SIZE_PX.nav),
        h("span", null, p.title),
      ),
    );
  }
  items.append(
    h(
      "a",
      { class: "signout", href: "#", onclick: logout, title: "Sign out" },
      Icon("signout", ICON_SIZE_PX.nav),
      h("span", null, "Sign out"),
    ),
  );
  return items;
}

function menuToggle() {
  return h(
    "button",
    {
      type: "button",
      class: "navtoggle",
      "aria-label": "Menu",
      "aria-expanded": "false",
      "aria-controls": "navmenu",
    },
    h("span"),
    h("span"),
    h("span"),
  );
}

export function updateToolbar() {
  const foot = document.getElementById("footer");
  if (!foot || !session.status) return;
  foot.replaceChildren(
    h("div", null, "JTAK Server " + session.status.version),
    h("div", { class: "node" }, "Node ID: " + session.status.nodeId),
  );
}

async function logout(e) {
  e.preventDefault();
  try {
    await api("POST", "/logout");
  } catch (ex) {
    // The session is still open, so this page must not look signed out to whoever uses the computer next.
    announce("error", "You are still signed in, because signing out failed. " + ex.message);
    return;
  }
  stopCalls();
  session.me = null;
  renderLogin("You have signed out.");
}
