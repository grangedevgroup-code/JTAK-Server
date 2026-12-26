import { field, flash, h, kv } from "../dom.js";
import { fmtAgo, fmtPos, fmtTime } from "../format.js";
import { keepFresh } from "../refresh.js";
import { api, requireAccepted, session } from "../session.js";
import { store, stored } from "../storage.js";

export function pageMap() {
  return MapPage.render({
    h: h,
    api: api,
    stored: stored,
    store: store,
    field: field,
    flash: flash,
    kv: kv,
    fmtTime: fmtTime,
    fmtAgo: fmtAgo,
    fmtPos: fmtPos,
    keepFresh: keepFresh,
    requireAccepted: requireAccepted,
    userName: session.me.name,
    isAdmin: session.me.admin,
  });
}
