import { connectCalls, stopCalls } from "./calls.js";
import { pageAccount } from "./pages/account.js";
import { pageAnnotate } from "./pages/annotate.js";
import { pageAtakPlugins } from "./pages/atakplugins.js";
import { pageBackup } from "./pages/backup.js";
import { pageCalls } from "./pages/calls.js";
import { pageCertificates } from "./pages/certificates.js";
import { pageChat } from "./pages/chat.js";
import { pageChecklists } from "./pages/checklists.js";
import { pageClients } from "./pages/clients.js";
import { pageConnect } from "./pages/connect.js";
import { pageDatabase } from "./pages/database.js";
import { pageDevices } from "./pages/devices.js";
import { pageEmergency } from "./pages/emergency.js";
import { pageFederation } from "./pages/federation.js";
import { pageFeeds } from "./pages/feeds.js";
import { pageDataPackages } from "./pages/files.js";
import { pageGroups } from "./pages/groups.js";
import { pageHelp } from "./pages/help.js";
import { pageInjectors } from "./pages/injectors.js";
import { pageIssuedTokens } from "./pages/issuedtokens.js";
import { pageLogs } from "./pages/logs.js";
import { pageMap } from "./pages/map.js";
import { pageMapLayers } from "./pages/maplayers.js";
import { pageMissions } from "./pages/missions.js";
import { pagePerformance } from "./pages/performance.js";
import { pagePlugins } from "./pages/plugins.js";
import { pageProfiles } from "./pages/profiles.js";
import { pageRemote } from "./pages/remote.js";
import { pageReports } from "./pages/reports.js";
import { pageRetention } from "./pages/retention.js";
import { pageSearch } from "./pages/search.js";
import { pageSecurity } from "./pages/security.js";
import { pageSettings } from "./pages/settings.js";
import { pageServerStatus } from "./pages/status.js";
import { pageTokens } from "./pages/tokens.js";
import { pageUsers } from "./pages/users.js";
import { pageVbm } from "./pages/vbm.js";
import { pageVideo } from "./pages/video.js";
import { pageVideoFeeds } from "./pages/videofeeds.js";
import { pageVoice } from "./pages/voice.js";
import { dashboardPages, route, showFailure } from "./router.js";
import { api, session, signInEvents } from "./session.js";
import { renderShell, updateToolbar } from "./shell.js";
import { isMailedLink, publicScreen, renderLogin } from "./signin.js";

const PAGE_REFRESH_MS = 5000;

const PAGES = [
  { id: "map", title: "Situation map", icon: "map", render: pageMap },
  { id: "overview", title: "Server status", icon: "status", render: pageServerStatus },
  { id: "clients", title: "Connected clients", icon: "clients", admin: true, render: pageClients },
  { id: "devices", title: "Device history", icon: "devices", render: pageDevices },
  { id: "chat", title: "Chat", icon: "chat", render: pageChat },
  { id: "calls", title: "Calls", icon: "phone", render: pageCalls },
  { id: "voice", title: "Voice", icon: "headset", render: pageVoice },
  { id: "video", title: "Live video", icon: "video", render: pageVideo },
  { id: "videofeeds", title: "Video feeds", icon: "video", render: pageVideoFeeds },
  { id: "emergency", title: "Emergency alerts", icon: "emergency", render: pageEmergency },
  { id: "connect", title: "Connect a device", icon: "connect", render: pageConnect },
  { id: "missions", title: "Missions", icon: "missions", render: pageMissions },
  { id: "checklists", title: "Checklists", icon: "checklists", render: pageChecklists },
  { id: "reports", title: "Incident reports", icon: "reports", render: pageReports },
  { id: "files", title: "Data packages", icon: "packages", admin: true, render: pageDataPackages },
  { id: "annotate", title: "Image annotation", icon: "annotate", render: pageAnnotate },
  { id: "maplayers", title: "Map layers", icon: "layers", admin: true, render: pageMapLayers },
  { id: "search", title: "Message search", icon: "search", render: pageSearch },
  { id: "users", title: "User accounts", icon: "users", admin: true, render: pageUsers },
  { id: "groups", title: "Groups", icon: "groups", admin: true, render: pageGroups },
  { id: "certificates", title: "Certificates", icon: "certificates", admin: true, render: pageCertificates },
  { id: "security", title: "Security and LDAP", icon: "security", admin: true, render: pageSecurity },
  { id: "remote", title: "Remote access", icon: "remote", admin: true, render: pageRemote },
  { id: "federation", title: "Federation", icon: "federation", admin: true, render: pageFederation },
  { id: "profiles", title: "Device profiles", icon: "profiles", admin: true, render: pageProfiles },
  { id: "feeds", title: "Data feeds and inputs", icon: "feeds", admin: true, render: pageFeeds },
  { id: "plugins", title: "Server plugins", icon: "plugins", admin: true, render: pagePlugins },
  { id: "atakplugins", title: "ATAK plugins", icon: "apps", admin: true, render: pageAtakPlugins },
  { id: "settings", title: "Settings", icon: "configuration", admin: true, render: pageSettings },
  { id: "retention", title: "Data retention", icon: "retention", admin: true, render: pageRetention },
  { id: "backup", title: "Backup", icon: "backup", admin: true, render: pageBackup },
  { id: "performance", title: "Performance", icon: "performance", admin: true, render: pagePerformance },
  { id: "logs", title: "Event log", icon: "logs", admin: true, render: pageLogs },
  { id: "database", title: "Database", icon: "database", admin: true, render: pageDatabase },
  { id: "injectors", title: "Injectors", icon: "inject", admin: true, render: pageInjectors },
  { id: "vbm", title: "VBM settings", icon: "banner", admin: true, render: pageVbm },
  { id: "issuedtokens", title: "Issued tokens", icon: "tokens", admin: true, render: pageIssuedTokens },
  { id: "account", title: "My account", icon: "profile", render: pageAccount },
  { id: "tokens", title: "API tokens", icon: "tokens", render: pageTokens },
  { id: "help", title: "Help", icon: "help", render: pageHelp },
];

async function start() {
  if (publicScreen()) return;
  try {
    session.me = await api("GET", "/api/me");
  } catch (ex) {
    renderLogin();
    return;
  }
  try {
    session.status = await api("GET", "/api/status");
  } catch (ex) {
    session.status = null;
  }
  try {
    session.pluginPages = await api("GET", "/api/plugin-pages");
  } catch (ex) {
    session.pluginPages = [];
  }
  renderShell();
  route();
  connectCalls();
  const started = session.status ? session.status.started : null;
  clearInterval(session.statusTimer);
  session.statusTimer = setInterval(async () => {
    try {
      session.status = await api("GET", "/api/status");
      if (started && session.status.started !== started) {
        location.reload();
        return;
      }
      updateToolbar();
    } catch (ex) {
      // The next refresh tries again when the server is briefly unreachable.
    }
  }, PAGE_REFRESH_MS);
}

window.addEventListener("hashchange", () => {
  if (!session.me) {
    if (!publicScreen()) renderLogin();
    return;
  }
  if (isMailedLink()) location.reload();
  else route();
});

window.addEventListener("unhandledrejection", showFailure);

dashboardPages.push(...PAGES);

signInEvents.signedIn = start;

signInEvents.signedOut = (note) => {
  stopCalls();
  renderLogin(note);
};

start();
