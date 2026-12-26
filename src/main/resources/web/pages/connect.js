import { field, h, kv, message, panel } from "../dom.js";
import { saveFile } from "../download.js";
import { fmtTime } from "../format.js";
import { api, session } from "../session.js";

const UNTRUSTED =
  "ATAK enrolls by code only with a server that a public certificate authority vouches for, so with this address the code ends with \"The TAK Server's identity could not be verified\". Use a connection package instead, which brings this server's own certificate, or turn on Let's Encrypt on the Security and LDAP page and connect by that name.";

export async function pageConnect() {
  const c = await api("GET", "/api/connect");
  const users = session.me.admin ? await api("GET", "/api/users") : [{ name: session.me.name }];
  const pick = h(
    "select",
    null,
    users.map((u) => h("option", { value: u.name, selected: u.name === session.me.name }, u.name)),
  );
  const host = h("input", { type: "text", value: c.host });
  const link = (kind) =>
    "/api/packages/" +
    kind +
    "?user=" +
    encodeURIComponent(pick.value) +
    "&host=" +
    encodeURIComponent(host.value.trim());
  const dl = (kind, label) =>
    h(
      "button",
      {
        type: "button",
        onclick: () => saveFile(link(kind)),
      },
      label,
    );
  return h(
    "div",
    null,
    panel(
      "Connection packages",
      h(
        "div",
        { class: "body" },
        h(
          "p",
          null,
          "Download a package and import it in ATAK, WinTAK or TAKX (Import Manager, then Local SD). The device connects with no further setup.",
        ),
        h(
          "form",
          { class: "fields", onsubmit: (e) => e.preventDefault() },
          field("Server address", host, "The name or address devices use to reach this server."),
          field("For user", pick),
          h(
            "div",
            { class: "actions" },
            dl("cert", "Package with certificate"),
            " ",
            dl("enroll", "Enrollment package"),
            " ",
            dl("tcp", "Unencrypted TCP package"),
          ),
        ),
      ),
    ),
    qrPanel(pick, host),
    linkPanel(pick, host),
    panel(
      "Manual settings",
      kv([
        ["Server", c.host],
        ["Streaming (TLS)", c.host + ":" + c.tlsPort + ":ssl"],
        ["Enrollment port", c.enrollPort],
        ["iTAK server string", h("span", { class: "mono" }, c.itakTls)],
        ["ATAK enrollment link", h("span", { class: "mono" }, c.atakEnroll)],
        ["CA fingerprint", h("span", { class: "mono" }, c.caFingerprint)],
      ]),
    ),
  );
}

function linkPanel(pick, host) {
  const out = h("div", { class: "qr-out" });
  const minutes = h(
    "select",
    null,
    [
      [30, "30 minutes"],
      [240, "4 hours"],
      [1440, "1 day"],
      [10080, "7 days"],
    ].map(([v, t]) => h("option", { value: v }, t)),
  );
  const make = async (kind) => {
    try {
      const r = await api("POST", "/api/package/link", {
        type: kind,
        user: pick.value,
        host: host.value.trim(),
        minutes: Number(minutes.value),
      });
      out.replaceChildren(
        h("img", {
          class: "qr",
          alt: "QR code for the download link",
          src: "data:image/svg+xml;charset=utf-8," + encodeURIComponent(r.qr),
        }),
        h(
          "div",
          null,
          kv([
            ["Link", h("span", { class: "mono" }, r.url)],
            ["Expires", fmtTime(r.expires)],
          ]),
          h(
            "p",
            { class: "hint" },
            "The link works once and needs no sign-in, so send it only to the person it is for.",
          ),
        ),
      );
    } catch (ex) {
      out.replaceChildren(message("error", ex.message));
    }
  };
  return panel(
    "Download link",
    h(
      "div",
      { class: "body" },
      h("p", null, "Make a one-time link to a connection package, to open on the device or send to its user."),
      h(
        "form",
        { class: "fields", onsubmit: (e) => e.preventDefault() },
        field("Link works for", minutes),
        h(
          "div",
          { class: "actions" },
          h("button", { type: "button", onclick: () => make("cert") }, "Link to package with certificate"),
          " ",
          h("button", { type: "button", onclick: () => make("enroll") }, "Link to enrollment package"),
        ),
      ),
      out,
    ),
  );
}

function qrPanel(pick, host) {
  const out = h("div", { class: "qr-out" }, h("p", { class: "hint" }, "Pick a code, then scan it with the device."));
  const show = async (kind) => {
    out.replaceChildren(h("p", { class: "hint" }, "Making the code..."));
    try {
      const r = await api("POST", "/api/connect/qr", { kind, user: pick.value, host: host.value.trim() });
      const notes = {
        atak:
          "ATAK or TAKX: Settings, Network preferences, Manage server connections, Add, then scan. The code signs the device in as " +
          pick.value +
          " and works until " +
          fmtTime(r.expires) +
          ".",
        itak: "iTAK: Settings, Network, Servers, Add, Scan QR. iTAK then asks for the user name and password.",
        dashboard: "Opens this dashboard on a phone or tablet.",
      };
      out.replaceChildren(
        h("img", {
          class: "qr",
          alt: "QR code",
          src: "data:image/svg+xml;charset=utf-8," + encodeURIComponent(r.svg),
        }),
        h(
          "div",
          null,
          h("p", null, notes[kind]),
          kind === "atak" && !r.trusted ? message("notice", UNTRUSTED) : null,
          h("p", { class: "mono" }, kind === "atak" ? r.text.replace(/token=[^&]+/, "token=(hidden)") : r.text),
        ),
      );
    } catch (ex) {
      out.replaceChildren(h("div", { class: "error" }, ex.message));
    }
  };
  return panel(
    "Scan to connect",
    h(
      "div",
      { class: "body" },
      h(
        "div",
        { class: "actions" },
        h("button", { type: "button", onclick: () => show("atak") }, "ATAK or TAKX code"),
        " ",
        h("button", { type: "button", onclick: () => show("itak") }, "iTAK code"),
        " ",
        h("button", { type: "button", onclick: () => show("dashboard") }, "Dashboard link"),
      ),
      out,
    ),
  );
}
