import { h } from "./dom.js";
import { api, requireAccepted } from "./session.js";

// How long a file stays in memory after the browser was asked to save it.
const KEPT_FOR_SAVING_MS = 60_000;

/** Saves what an address gives as a file, or throws the server's reason while the page stays open. */
export async function saveFile(address) {
  const response = await fetch(address, { credentials: "same-origin" });
  await requireAccepted(response);
  const [, name] = /filename="([^"]+)"/.exec(response.headers.get("Content-Disposition")) || [];
  const file = URL.createObjectURL(await response.blob());
  save(file, name || "download");
  setTimeout(() => URL.revokeObjectURL(file), KEPT_FOR_SAVING_MS);
}

/** Lets the browser save a file that may be too large for memory, after checking that the session is still open. */
export async function saveLargeFile(address) {
  await api("GET", "/api/me");
  save(address, "");
}

// A link with a download name keeps the page open even when the server answers with an error.
function save(address, name) {
  h("a", { href: address, download: name }).click();
}
