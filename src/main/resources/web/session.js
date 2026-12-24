// Who is signed in, the last server status and its refresh timer, and the pages that plugins add.
export const session = { me: null, status: null, statusTimer: null, pluginPages: [] };

// How often live panels reload, in milliseconds.
export const LIVE_REFRESH_MS = 3000;

const PUBLIC_API = [
  "/login",
  "/api/login/verify",
  "/api/password/forgot",
  "/api/password/reset",
  "/api/register",
  "/api/register/verify",
  "/api/auth/options",
];

// What to do when the user signs in or the session ends, set once the page has loaded.
export const signInEvents = { signedIn: () => {}, signedOut: () => {} };

export async function api(method, path, body) {
  const opt = { method, credentials: "same-origin", headers: {} };
  if (body !== undefined) {
    opt.headers["Content-Type"] = "application/json";
    opt.body = JSON.stringify(body);
  }
  const r = await fetch(path, opt);
  if (r.status === 401 && !PUBLIC_API.includes(path)) {
    const wasSignedIn = session.me !== null;
    session.me = null;
    signInEvents.signedOut(wasSignedIn ? "Your session has ended. Log in again." : null);
    throw new Error("signed out");
  }
  const text = await r.text();
  let data = text;
  if ((r.headers.get("Content-Type") || "").includes("json") && text) data = JSON.parse(text);
  if (!r.ok)
    throw new Error(
      typeof data === "string" && data
        ? data
        : (data && (data.error || (data.type === "error" && data.data))) || "request failed (" + r.status + ")",
    );
  return data;
}

// Changes the server settings as they are now, so settings saved elsewhere since the page loaded stay.
export async function changeConfig(change) {
  const config = await api("GET", "/api/config");
  change(config);
  await api("PUT", "/api/config", config);
}

// Throws the server's reason when it turned an upload down.
export async function requireUploaded(response) {
  if (response.ok) return;
  throw new Error((await response.text()) || "upload failed (" + response.status + ")");
}
