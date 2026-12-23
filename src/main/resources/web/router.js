import { flash, h, message } from "./dom.js";
import { session } from "./session.js";

// Every page of the dashboard, in menu order.
export const dashboardPages = [];

export function visiblePages() {
  const extra = session.pluginPages.map((p) => ({
    id: "plugin-" + p.name,
    title: p.page,
    icon: "plugins",
    render: () => pagePluginView(p),
  }));
  return dashboardPages.filter((p) => !p.admin || session.me.admin).concat(extra);
}

function pagePluginView(p) {
  return h(
    "div",
    { class: "pluginview" },
    h("iframe", { src: p.url, title: p.page, class: "pluginframe" }),
    h(
      "div",
      { class: "actions" },
      h("a", { class: "button", href: p.url, target: "_blank", rel: "noopener" }, "Open in a new tab"),
    ),
  );
}

let openings = 0;

export async function route() {
  if (!session.me) return;
  const opening = ++openings;
  // A slow page must not replace one opened after it.
  const isCurrent = () => opening === openings;
  const id = (location.hash.replace(/^#\//, "") || "overview").split("/")[0];
  const page = visiblePages().find((p) => p.id === id) || dashboardPages.find((p) => p.id === "overview");
  for (const a of document.querySelectorAll(".navmenu a[data-page]"))
    a.classList.toggle("active", a.dataset.page === page.id);
  const main = document.getElementById("main");
  const title = () => h("h1", null, page.title);
  document.body.classList.toggle("page-full", page.id === "map");
  main.replaceChildren(title(), h("div", { class: "empty" }, "Loading..."));
  document.title = page.title + " - JTAK Server";
  try {
    const body = await page.render();
    if (isCurrent()) main.replaceChildren(title(), body);
  } catch (ex) {
    if (isCurrent() && ex.message !== "signed out") main.replaceChildren(title(), message("error", ex.message));
  }
}

// Runs one change to the server, then reloads the page or shows what went wrong in the note.
export function actionRunner(note) {
  return async (change, doneText) => {
    try {
      await change();
      if (doneText) flash(note, "ok", doneText);
      route();
    } catch (ex) {
      flash(note, "error", ex.message);
    }
  };
}
