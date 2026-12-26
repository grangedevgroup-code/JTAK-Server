import { h, message } from "./dom.js";

/**
 * Loads something again every so often while its element is on the page, then calls leave once the element is gone.
 * Returns a notice that says why when loading fails and is hidden again once it works.
 */
export function keepFresh(element, everyMs, load, leave = () => {}) {
  const notice = h("div", { role: "status", hidden: true });
  let isLoading = false;
  const timer = setInterval(async () => {
    if (!document.body.contains(element)) {
      clearInterval(timer);
      leave();
      return;
    }
    // A slow answer must arrive before the next question, or both would add the same lines.
    if (isLoading) return;
    isLoading = true;
    try {
      await load();
      notice.hidden = true;
    } catch (ex) {
      notice.replaceChildren(message("error", "This is not updating. " + ex.message));
      notice.hidden = false;
    }
    isLoading = false;
  }, everyMs);
  return notice;
}
