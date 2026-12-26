import { btn, h, panel } from "../dom.js";
import { saveLargeFile } from "../download.js";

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
          onclick: () => saveLargeFile("/api/backup"),
        }),
        " ",
        btn("Download backup with data packages", {
          onclick: () => saveLargeFile("/api/backup?files=1"),
        }),
      ),
      h(
        "p",
        { class: "hint" },
        "To restore, run this on the server computer as root or administrator: jtak restore BACKUP.zip. The data it replaces is kept in a folder of its own.",
      ),
    ),
  );
}
