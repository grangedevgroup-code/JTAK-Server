export const MISSION_ROLES = [
  ["MISSION_SUBSCRIBER", "Subscriber"],
  ["MISSION_READONLY_SUBSCRIBER", "Read only"],
  ["MISSION_OWNER", "Owner"],
];

export function roleName(r) {
  const t = r && r.type ? r.type : r;
  const f = MISSION_ROLES.find((x) => x[0] === t);
  return f ? f[1] : t || "";
}

export function missionPath(name) {
  return "/Marti/api/missions/" + encodeURIComponent(name);
}
