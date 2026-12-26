import { h, message } from "./dom.js";

/**
 * Loads something again every so often while its element is on the page, then calls leave once the element is gone.
 * Returns a notice that says why when loading fails and is hidden again once it works.
 */
export function keepFresh(element, everyMs, load, leave = () => {}) {
  const notice = h("div", { role: "status", hidden: true });
  const address = location.hash;
  let isLoading = false;
  let wasShown = false;
  const timer = setInterval(async () => {
    const isShown = document.body.contains(element);
    // The rest of a slow page may take longer than the first wait, so an element that is not there yet is not gone.
    if (!isShown && !wasShown && location.hash === address) return;
    if (!isShown) {
      clearInterval(timer);
      leave();
      return;
    }
    wasShown = true;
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
