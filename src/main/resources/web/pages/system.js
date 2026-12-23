import { h, kv, panel, table } from "../dom.js";
import { fmtBytes, fmtRate } from "../format.js";
import { LIVE_REFRESH_MS, api } from "../session.js";

// Percent used that turns a meter amber or red, and the temperature that counts as hot.
const METER_MID_PERCENT = 70;

const METER_HIGH_PERCENT = 90;

const HOT_CELSIUS = 85;

function meter(label, pct, text) {
  const known = pct !== undefined && pct >= 0;
  const p = known ? Math.max(0, Math.min(100, pct)) : 0;
  let level = "low";
  if (p >= METER_HIGH_PERCENT) level = "high";
  else if (p >= METER_MID_PERCENT) level = "mid";
  const fill = h("div", { class: "meter-fill " + level });
  fill.style.width = p + "%";
  return h(
    "div",
    { class: "meter" },
    h("div", { class: "meter-label" }, h("span", null, label), h("span", null, known ? text : "n/a")),
    h(
      "div",
      {
        class: "meter-bar",
        role: "progressbar",
        "aria-label": label,
        "aria-valuemin": 0,
        "aria-valuemax": 100,
        "aria-valuenow": Math.round(p),
      },
      fill,
    ),
  );
}

export async function systemPanels() {
  const host = h("div", { class: "system" });
  const refresh = async () => host.replaceChildren(...systemGrids(await api("GET", "/api/system")));
  await refresh();
  const poll = setInterval(async () => {
    if (!document.body.contains(host)) {
      clearInterval(poll);
      return;
    }
    try {
      await refresh();
    } catch (ex) {
      clearInterval(poll);
    }
  }, LIVE_REFRESH_MS);
  return host;
}

function systemGrids(system) {
  const use = panel("Resource use", h("div", { class: "body" }, resourceMeters(system)));
  return [
    h("div", { class: "grid" }, use, hostPanel(system), processPanel(system.process, system.memory)),
    h(
      "div",
      { class: "grid" },
      networkPanel(system.network),
      graphicsPanel(system.gpus),
      temperaturePanel(system.temperatures),
    ),
  ];
}

function resourceMeters({ cpu, memory, disk, gpus }) {
  const meters = [
    meter("CPU, whole system", cpu.systemPercent, cpu.systemPercent + "% of " + cpu.cores + " cores"),
    meter("CPU, JTAK Server", cpu.processPercent, cpu.processPercent + "%"),
    meter(
      "Memory",
      percentOf(memory.usedBytes, memory.totalBytes),
      fmtBytes(memory.usedBytes) + " of " + fmtBytes(memory.totalBytes),
    ),
    memory.swapTotalBytes > 0
      ? meter(
          "Swap",
          percentOf(memory.swapUsedBytes, memory.swapTotalBytes),
          fmtBytes(memory.swapUsedBytes) + " of " + fmtBytes(memory.swapTotalBytes),
        )
      : null,
    meter(
      "Java heap",
      percentOf(memory.heapUsedBytes, memory.heapMaxBytes),
      fmtBytes(memory.heapUsedBytes) + " of " + fmtBytes(memory.heapMaxBytes),
    ),
    meter(
      "Disk (data folder)",
      percentOf(disk.usedBytes, disk.totalBytes),
      fmtBytes(disk.usedBytes) + " of " + fmtBytes(disk.totalBytes),
    ),
  ];
  for (const g of gpus) {
    meters.push(meter(g.name + " load", g.busyPercent, g.busyPercent + "%"));
    if (g.memoryTotalBytes > 0)
      meters.push(
        meter(
          g.name + " memory",
          percentOf(g.memoryUsedBytes, g.memoryTotalBytes),
          fmtBytes(g.memoryUsedBytes) + " of " + fmtBytes(g.memoryTotalBytes),
        ),
      );
  }
  return meters;
}

function hostPanel({ hostname, os, cpu, disk }) {
  const loadWindows = cpu.load.length === 3 ? " (1, 5, 15 min)" : "";
  return panel(
    "Host",
    kv([
      ["Host name", hostname],
      ["Operating system", os],
      ["Processor", cpu.model || cpu.cores + " cores"],
      ["Load average", cpu.load.length ? cpu.load.map((x) => x.toFixed(2)).join(", ") + loadWindows : "n/a"],
      ["Disk reads", fmtRate(disk.readBytesPerSecond)],
      ["Disk writes", fmtRate(disk.writeBytesPerSecond)],
      ["Free disk space", fmtBytes(disk.freeBytes)],
    ]),
  );
}

function processPanel(proc, memory) {
  const openFilesLimit = proc.maxOpenFiles > 0 ? " of " + proc.maxOpenFiles : "";
  return panel(
    "Server process",
    kv([
      ["Process ID", String(proc.pid)],
      ["Resident memory", fmtBytes(memory.processResidentBytes)],
      ["Non-heap memory", fmtBytes(memory.nonHeapUsedBytes)],
      ["Threads", proc.threads + " (peak " + proc.peakThreads + ")"],
      ["Open files", proc.openFiles < 0 ? "n/a" : proc.openFiles + openFilesLimit],
      ["Garbage collection", proc.gcCount + " runs, " + (proc.gcMillis / 1000).toFixed(1) + " s total"],
    ]),
  );
}

function networkPanel(interfaces) {
  return panel(
    "Network",
    h(
      "div",
      { class: "body flush" },
      table(
        [
          ["Interface", (r) => r.name],
          [
            "State",
            (r) =>
              r.state === "up"
                ? h("span", { class: "status-on" }, "Up")
                : h("span", { class: "status-off" }, r.state || "unknown"),
          ],
          ["Speed", (r) => (r.speedMbps > 0 ? r.speedMbps + " Mb/s" : "")],
          ["Receiving", (r) => fmtRate(r.rxBytesPerSecond), "num"],
          ["Sending", (r) => fmtRate(r.txBytesPerSecond), "num"],
          ["Received", (r) => fmtBytes(r.rxBytes), "num"],
          ["Sent", (r) => fmtBytes(r.txBytes), "num"],
        ],
        interfaces,
        "No network interfaces could be read.",
      ),
    ),
  );
}

function graphicsPanel(gpus) {
  if (!gpus.length)
    return panel("Graphics", h("div", { class: "empty" }, "No graphics card readings are available on this host."));
  return panel(
    "Graphics",
    h(
      "div",
      { class: "body flush" },
      table(
        [
          ["GPU", (g) => g.name],
          ["Load", (g) => (g.busyPercent >= 0 ? g.busyPercent + "%" : "n/a"), "num"],
          [
            "Memory",
            (g) =>
              g.memoryTotalBytes > 0 ? fmtBytes(g.memoryUsedBytes) + " of " + fmtBytes(g.memoryTotalBytes) : "n/a",
            "num",
          ],
          ["Temperature", (g) => (g.temperatureC >= 0 ? g.temperatureC + " °C" : "n/a"), "num"],
          ["Power", (g) => (g.powerWatts >= 0 ? g.powerWatts.toFixed(1) + " W" : "n/a"), "num"],
        ],
        gpus,
      ),
    ),
  );
}

function temperaturePanel(temperatures) {
  return panel(
    "Temperatures",
    h(
      "div",
      { class: "body flush" },
      table(
        [
          ["Sensor", (t) => t.sensor],
          ["Reading", (t) => t.label],
          [
            "Temperature",
            (t) => h("span", { class: t.celsius >= HOT_CELSIUS ? "status-alert" : null }, t.celsius.toFixed(1) + " °C"),
            "num",
          ],
        ],
        temperatures,
        "No temperature sensors could be read.",
      ),
    ),
  );
}

// Gives -1 when the total is unknown, which a meter shows as not available.
function percentOf(used, total) {
  return total > 0 ? (used * 100) / total : -1;
}
