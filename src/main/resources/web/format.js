import { SECONDS_PER_DAY } from "./units.js";

const SECONDS_PER_HOUR = 3600;

const BYTES_PER_KB = 1024;

const BYTES_PER_MB = 1024 * 1024;

const MAX_LATITUDE_DEGREES = 90;

// The entries of a comma-separated list, without spaces and empty ones.
export function commaList(text) {
  return text
    .split(",")
    .map((entry) => entry.trim())
    .filter(Boolean);
}

export function fmtTime(s) {
  if (!s) return "";
  const d = new Date(s);
  if (isNaN(d)) return s;
  const p = (n) => String(n).padStart(2, "0");
  return (
    d.getFullYear() +
    "-" +
    p(d.getMonth() + 1) +
    "-" +
    p(d.getDate()) +
    " " +
    p(d.getHours()) +
    ":" +
    p(d.getMinutes()) +
    ":" +
    p(d.getSeconds())
  );
}

export function fmtAgo(s) {
  const sec = Math.max(0, Math.round((Date.now() - new Date(s).getTime()) / 1000));
  if (sec < 60) return sec + " s ago";
  if (sec < 3600) return Math.round(sec / 60) + " min ago";
  if (sec < SECONDS_PER_DAY) return Math.round(sec / SECONDS_PER_HOUR) + " h ago";
  return Math.round(sec / SECONDS_PER_DAY) + " d ago";
}

export function fmtUptime(sec) {
  const d = Math.floor(sec / SECONDS_PER_DAY),
    hr = Math.floor((sec % SECONDS_PER_DAY) / SECONDS_PER_HOUR),
    m = Math.floor((sec % 3600) / 60);
  return (d ? d + "d " : "") + hr + "h " + m + "m";
}

export function fmtSize(n) {
  if (n < 1024) return n + " B";
  if (n < BYTES_PER_MB) return (n / BYTES_PER_KB).toFixed(1) + " KB";
  return (n / BYTES_PER_MB).toFixed(1) + " MB";
}

export function fmtPos(lat, lon) {
  if (lat === undefined || Math.abs(lat) > MAX_LATITUDE_DEGREES || (lat === 0 && lon === 0)) return "";
  return lat.toFixed(5) + ", " + lon.toFixed(5);
}

export function fmtBytes(n) {
  if (n === undefined || n < 0) return "n/a";
  const u = ["B", "KB", "MB", "GB", "TB"];
  let i = 0;
  while (n >= 1024 && i < u.length - 1) {
    n /= 1024;
    i++;
  }
  if (i === 0) return n + " " + u[i];
  return n.toFixed(n < 10 ? 2 : 1) + " " + u[i];
}

export function fmtRate(n) {
  return n === undefined || n < 0 ? "measuring" : fmtBytes(n) + "/s";
}
