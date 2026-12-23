import { h, panel, table } from "../dom.js";
import { api } from "../session.js";

export async function pageHelp() {
  const sec = (title, ...body) => panel(title, h("div", { class: "body help" }, body));
  const host = location.hostname;
  const p = (await api("GET", "/api/status")).ports || {};
  const port = (v, d) => (v > 0 ? String(v) : d);
  return h(
    "div",
    null,
    sec(
      "Connecting devices",
      h(
        "p",
        null,
        "Open Connect a device to download a connection package or scan its QR code with ATAK, iTAK or WinTAK. Packages either carry a certificate or ask for a user name and password and enroll on port " +
          port(p.enroll, "8446") +
          ".",
      ),
      h(
        "p",
        null,
        "To connect by hand, use ",
        h("code", null, host + ":" + port(p.tls, "8089")),
        " with SSL for certificate connections or ",
        h("code", null, host + ":" + port(p.tcp, "8087")),
        " for plain TCP.",
      ),
    ),
    sec(
      "Ports",
      table(
        [
          ["Port", (r) => r[0], "mono"],
          ["Use", (r) => r[1]],
        ],
        [
          [port(p.tls, "off"), "CoT over TLS with client certificates"],
          [port(p.tcp, "off"), "CoT over plain TCP"],
          [port(p.udp, "off"), "CoT over UDP"],
          [port(p.https, "off"), "HTTPS API and web dashboard, client certificate or password"],
          [port(p.enroll, "off"), "Certificate enrollment with user name and password"],
          [port(p.http, "off"), "Plain HTTP API and web dashboard"],
          ["9000", "Federation v1, once federation is turned on"],
          ["9001", "Federation v2 (gRPC), once federation is turned on"],
          ["9002", "Federation sign-in with a token, off unless turned on"],
        ],
      ),
    ),
    sec(
      "Users, groups and certificates",
      h(
        "p",
        null,
        "User accounts sign in with a password and get client certificates through enrollment. Groups decide who sees whose traffic: a user receives messages from the groups they read and sends to the groups they write.",
      ),
      h("p", null, "Certificates lists every certificate the server issued, and any of them can be revoked there."),
    ),
    sec(
      "Missions, data packages and checklists",
      h(
        "p",
        null,
        "Missions group map items, files and logs that subscribers keep in sync. Data packages are files sent to devices or downloaded by them. Checklists are ExCheck templates and active checklists.",
      ),
    ),
    sec(
      "Federation",
      h(
        "p",
        null,
        "Federation shares traffic with other TAK servers. Turn it on in Federation, add the other server's CA certificate, and either connect out to it or let it connect in. Federation v2 also carries missions and their content.",
      ),
    ),
    sec(
      "Command line",
      h(
        "pre",
        { class: "log" },
        [
          "jtak run                         start the server",
          "jtak user add NAME [--admin] [--groups A,B]",
          "jtak user passwd NAME",
          "jtak users import UserAuthenticationFile.xml",
          "jtak package cert --user NAME --out NAME.zip",
          "jtak plugin add NAME [--admin] [--groups A,B] -- COMMAND [ARGS...]",
          "jtak plugin list",
          "jtak plugin del NAME",
          "jtak uninstall",
        ].join("\n"),
      ),
    ),
    sec(
      "Settings files",
      h(
        "p",
        null,
        "Settings live in config.json in the data folder (/var/lib/jtak on Linux, %ProgramData%\\JTAK on Windows), and federation settings in federation.json next to it. Most settings can be changed on this page.",
      ),
    ),
  );
}
