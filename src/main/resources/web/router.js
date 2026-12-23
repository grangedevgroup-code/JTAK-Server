import { h, message } from "./dom.js";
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

export async function route() {
  if (!session.me) return;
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
    main.replaceChildren(title(), body);
  } catch (ex) {
    if (ex.message !== "signed out") main.replaceChildren(title(), message("error", ex.message));
  }
}
