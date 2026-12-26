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
export const signInEvents = { signedIn: null, signedOut: null };

export async function api(method, path, body) {
  const opt = { method, credentials: "same-origin", headers: {} };
  if (body !== undefined) {
    opt.headers["Content-Type"] = "application/json";
    opt.body = JSON.stringify(body);
  }
  const asker = session.me;
  const r = await fetch(path, opt);
  if (r.status === 401 && !PUBLIC_API.includes(path)) {
    // Later refusals of the same session must not clear the sign-in page or sign out the next person.
    if (asker !== null && asker === session.me) {
      session.me = null;
      signInEvents.signedOut("Your session has ended. Log in again.");
    }
    throw new Error("signed out");
  }
  await requireAccepted(r);
  return answerOf(r);
}

async function answerOf(response) {
  const text = await response.text();
  return isOfType(response, "json") && text ? JSON.parse(text) : text;
}

function isOfType(response, type) {
  return (response.headers.get("Content-Type") || "").includes(type);
}

/** Throws the server's reason when it turned a request down. */
export async function requireAccepted(response) {
  if (response.ok) return;
  const answer = await answerOf(response);
  // A web page comes from a proxy in front of the server and explains nothing here.
  const words = typeof answer === "string" && !isOfType(response, "html") ? answer : "";
  throw new Error(
    words || answer.error || (answer.type === "error" && answer.data) || "request failed (" + response.status + ")",
  );
}

// The most files the server lists in one answer.
const FILE_LIST_LIMIT = 1000;

// The newest files this user may open.
export async function readableFiles() {
  return (await api("GET", "/Marti/api/files/metadata?limit=" + FILE_LIST_LIMIT)).data || [];
}

// The names of the groups this user may share something with.
export async function sharingGroups() {
  if (session.me.admin) return (await api("GET", "/api/groups")).map((g) => g.name);
  return [...new Set([...session.me.inGroups, ...session.me.outGroups])].sort();
}

/** Saves only what a change makes different from the settings a page shows, so that what someone else saved meanwhile stays. */
export async function changeConfig(shown, change) {
  const wanted = JSON.parse(JSON.stringify(shown));
  change(wanted);
  const { config } = await api("PATCH", "/api/config", mergePatch(shown, wanted));
  Object.assign(shown, withoutHidden(wanted, config));
}

// Leaves out what the server does not show, such as a typed password, so that the next save sends it again.
function withoutHidden(saved, visible) {
  const names = Object.keys(saved).filter((name) => name in visible);
  const isGroup = (name) => isObject(saved[name]) && isObject(visible[name]);
  return Object.fromEntries(
    names.map((name) => [name, isGroup(name) ? withoutHidden(saved[name], visible[name]) : saved[name]]),
  );
}

// What turns one object into another as a JSON Merge Patch, where null takes a name out.
function mergePatch(before, after) {
  const patch = {};
  for (const name of Object.keys(before)) if (!(name in after)) patch[name] = null;
  for (const [name, value] of Object.entries(after)) {
    if (JSON.stringify(before[name]) === JSON.stringify(value)) continue;
    patch[name] = isObject(before[name]) && isObject(value) ? mergePatch(before[name], value) : value;
  }
  return patch;
}

function isObject(value) {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

/**
 * Returns a function that sends the parts of a form that were changed since it was drawn or last saved, joined into
 * one object, so that what someone else changed meanwhile stays.
 */
export function changesSaver(readParts, send) {
  const textsOf = (parts) => parts.map((part) => JSON.stringify(part));
  let shown = textsOf(readParts());
  return async () => {
    const parts = readParts();
    const texts = textsOf(parts);
    await send(Object.assign({}, ...parts.filter((part, i) => texts[i] !== shown[i])));
    shown = texts;
  };
}
