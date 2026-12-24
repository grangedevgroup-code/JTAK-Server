import { btn, errorReporter, field, flash, h, kv, message, panel } from "../dom.js";
import { fmtTime } from "../format.js";
import { route } from "../router.js";
import { api } from "../session.js";

// Waiting for a restarted server, checked every RESTART_POLL_MS up to RESTART_POLL_TRIES times.
const RESTART_POLL_MS = 2000;

const RESTART_POLL_TRIES = 300;

export async function runAction(note, action, args, doneText) {
  flash(note, "notice", "Working on it...");
  const r = await api("POST", "/api/control/actions", { action, args: args || {} });
  for (let i = 0; i < RESTART_POLL_TRIES; i++) {
    await new Promise((res) => setTimeout(res, RESTART_POLL_MS));
    let res;
    try {
      res = await api("GET", "/api/control/actions/" + r.id);
    } catch (ex) {
      continue;
    }
    if (res.pending || res.running) continue;
    note.replaceChildren(
      message(res.ok ? "ok" : "error", res.message || doneText || "Done."),
      ...(res.output ? [h("pre", { class: "log" }, res.output)] : []),
    );
    return res;
  }
  flash(note, "notice", "Still working. Check back in a minute.");
  return null;
}

export async function updatesPanel() {
  const u = await api("GET", "/api/update").catch(() => null);
  if (!u) return h("div");
  const note = h("div");
  const auto = h("input", { type: "checkbox", checked: !!u.settings.auto });
  const hour = h("select", null, [
    h("option", { value: -1, selected: u.settings.hour === -1 }, "Any hour"),
    ...Array.from({ length: 24 }, (_, i) =>
      h("option", { value: i, selected: i === u.settings.hour }, String(i).padStart(2, "0") + ":00"),
    ),
  ]);
  const wrap = errorReporter(note);
  const latest = latestVersion(u);
  return panel(
    "Updates",
    h(
      "div",
      { class: "body" },
      note,
      u.blocked ? message("notice", "This server does not update itself: " + u.blocked + ".") : null,
      kv([
        ["Installed", u.current],
        ["Newest release", latest],
        u.published ? ["Released", fmtTime(u.published)] : null,
        ["Last check", u.checked ? fmtTime(u.checked) : "Never"],
        u.error ? ["Last error", u.error] : null,
      ]),
      h(
        "p",
        { class: "actions" },
        btn("Check now", {
          onclick: wrap(async () => {
            await api("POST", "/api/update/check");
            route();
          }),
        }),
        " ",
        u.available && !u.blocked
          ? btn("Install " + u.latest, {
              class: "primary",
              onclick: wrap(async () => {
                if (!confirm("Download JTAK Server " + u.latest + ", check it, and restart into it?")) return;
                flash(note, "notice", "Downloading and checking the release...");
                const r = await api("POST", "/api/update/install");
                flash(
                  note,
                  "ok",
                  "Version " + r.version + " is installing. The server restarts and this page reloads when it is back.",
                );
              }),
            })
          : null,
      ),
      h(
        "form",
        {
          class: "fields",
          onsubmit: (e) => {
            e.preventDefault();
            wrap(async () => {
              const c = await api("GET", "/api/config");
              c.updates = Object.assign({}, c.updates || {}, { auto: auto.checked, hour: Number(hour.value) });
              await api("PUT", "/api/config", c);
              flash(note, "ok", "Update settings saved.");
            })();
          },
        },
        field(
          "Automatic updates",
          h("label", { class: "check" }, auto, " Check every hour and install new releases on their own"),
        ),
        field(
          "At",
          hour,
          "When an automatic update may restart the server, in server time. Any hour installs at the next check.",
        ),
        h("div", { class: "actions" }, h("button", { class: "primary", type: "submit" }, "Save")),
      ),
    ),
  );
}

export async function controlPanel() {
  const c = await api("GET", "/api/control");
  const note = h("div");
  if (!c.agent) {
    return panel(
      "Server control",
      h(
        "div",
        { class: "body" },
        h(
          "p",
          null,
          "Restart, reboot, update and VPN settings need the JTAK control service, which runs with administrator rights.",
        ),
        h(
          "p",
          { class: "hint" },
          "It is set up by the install command. Run the install command again on this computer to add it.",
        ),
      ),
    );
  }

  const wrap = errorReporter(note);
  return panel(
    "Server control",
    h(
      "div",
      { class: "body" },
      note,
      c.certNeedsRestart
        ? message("notice", "New addresses were added for this server. Restart it so its certificate includes them.")
        : null,
      c.agentOutdated
        ? message(
            "notice",
            "The control service still runs an older version. Restart this computer or run the install command again to update it.",
          )
        : null,
      kv([
        ["Version", c.version],
        ["Control service", h("span", { class: "status-on" }, "Running")],
        ["Service manager", c.agent.serviceManager],
        ["Operating system", c.agent.os],
      ]),
      serviceButtons(note, wrap),
      installBuildForm(note, wrap),
      h(
        "p",
        { class: "hint" },
        "Use lib/jtak-server.jar from a JTAK Server release. The previous version is kept next to it as jtak-server.jar.prev.",
      ),
    ),
  );
}

function serviceButtons(note, wrap) {
  return h(
    "p",
    { class: "actions" },
    btn("Restart JTAK Server", {
      class: "primary",
      onclick: wrap(async () => {
        if (!confirm("Restart JTAK Server? Connected devices reconnect on their own within a minute.")) return;
        await runAction(note, "restart", {}, "Restarting. This page reloads when the server is back.");
      }),
    }),
    " ",
    btn("Reboot this computer", {
      class: "danger",
      onclick: wrap(async () => {
        if (prompt("This reboots the whole computer. Type REBOOT to go ahead.") !== "REBOOT") return;
        await runAction(note, "reboot", {});
      }),
    }),
  );
}

function installBuildForm(note, wrap) {
  const pick = h("input", { type: "file", accept: ".jar,.sig", multiple: true });
  return h(
    "form",
    {
      class: "inline",
      onsubmit: (e) => {
        e.preventDefault();
        const files = [...pick.files];
        const f = files.find((file) => file.name.endsWith(".jar"));
        const signatureFile = files.find((file) => file.name.endsWith(".sig"));
        wrap(async () => {
          if (!f || !signatureFile) throw new Error("Choose both the release program (.jar) and its signature (.sig).");
          if (!confirm("Install " + f.name + " and restart the server?")) return;
          flash(note, "notice", "Uploading...");
          const r = await fetch("/api/control/update", {
            method: "POST",
            credentials: "same-origin",
            headers: {
              "Content-Type": "application/java-archive",
              "X-JTAK-Signature": (await signatureFile.text()).trim(),
            },
            body: f,
          });
          const j = await r.json().catch(() => ({}));
          if (!r.ok) throw new Error(j.error || "upload failed (" + r.status + ")");
          flash(note, "ok", "Update uploaded. The server installs it and restarts; this page reloads when it is back.");
        })();
      },
    },
    h("label", null, "Update from a release's .jar and .sig files "),
    pick,
    " ",
    h("button", { type: "submit" }, "Install update"),
  );
}

function latestVersion(update) {
  if (!update.latest) return update.checked ? "Unknown" : "Not checked yet";
  if (!update.url) return update.latest;
  return h("a", { href: update.url, target: "_blank", rel: "noopener" }, update.latest);
}
