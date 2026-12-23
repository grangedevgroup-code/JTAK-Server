import { btn, h, panel } from "../dom.js";

export async function pageBackup() {
  return panel(
    "Backup",
    h(
      "div",
      { class: "body" },
      h(
        "p",
        null,
        "The backup holds the configuration, the certificate authority and its private key, user accounts, groups, API tokens and message history.",
      ),
      h(
        "div",
        { class: "notice" },
        "Keep backups somewhere safe. Anyone holding one can issue certificates that this server trusts.",
      ),
      h(
        "p",
        null,
        btn("Download backup", {
          onclick: () => {
            location.href = "/api/backup";
          },
        }),
        " ",
        btn("Download backup with data packages", {
          onclick: () => {
            location.href = "/api/backup?files=1";
          },
        }),
      ),
      h(
        "p",
        { class: "hint" },
        "To restore, stop the service, unpack the backup into the data folder and start it again.",
      ),
    ),
  );
}
