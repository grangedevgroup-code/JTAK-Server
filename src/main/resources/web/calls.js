import { field, flash, h, panel } from "./dom.js";
import { route } from "./router.js";
import { api, changeConfig, session } from "./session.js";
import { DEFAULT_PORT, MAX_PORT } from "./units.js";

// Calls reconnect with growing delays up to this, ring for this long, and beep on this beat.
const CALL_RECONNECT_MAX_MS = 30000;

const CALL_RING_MS = 45000;

const CALL_BEEP_EVERY_MS = 1500;

const CALL_BEEP_SECONDS = 0.4;

const NOTICE_MS = 5000;

const CALL_ID_BYTES = 12;

const HTTPS_NOTE = "Calls need the HTTPS dashboard so the browser allows the camera and microphone.";

const CALL = {
  ws: null,
  id: "",
  ice: [],
  online: [],
  room: "",
  peers: new Map(),
  local: null,
  screen: null,
  video: true,
  ringing: null,
  overlay: null,
  grid: null,
  delay: 1000,
  tone: null,
};

function callSend(msg) {
  if (CALL.ws && CALL.ws.readyState === 1) CALL.ws.send(JSON.stringify(msg));
}

export function connectCalls() {
  if (CALL.ws || !session.me) return;
  let ws;
  try {
    ws = new WebSocket((location.protocol === "https:" ? "wss://" : "ws://") + location.host + "/api/calls/ws");
  } catch (ex) {
    return;
  }
  CALL.ws = ws;
  ws.onopen = () => {
    CALL.delay = 1000;
  };
  ws.onmessage = (ev) => {
    try {
      onCallMessage(JSON.parse(ev.data));
    } catch (ex) {
      console.warn("ignored a call message that was not JSON", ex);
    }
  };
  ws.onclose = () => {
    CALL.ws = null;
    if (!session.me) return;
    setTimeout(connectCalls, CALL.delay);
    CALL.delay = Math.min(CALL.delay * 2, CALL_RECONNECT_MAX_MS);
  };
}

export function stopCalls() {
  endCall();
  if (CALL.ws) {
    const ws = CALL.ws;
    CALL.ws = null;
    ws.onclose = null;
    ws.close();
  }
}

function ringTone(on) {
  if (CALL.tone) {
    clearInterval(CALL.tone.timer);
    try {
      CALL.tone.ctx.close();
    } catch (ex) {
      // The ring tone may already be closed.
    }
    CALL.tone = null;
  }
  if (!on) return;
  try {
    const ctx = new AudioContext();
    const beep = () => {
      const o = ctx.createOscillator(),
        g = ctx.createGain();
      o.frequency.value = 660;
      g.gain.value = 0.08;
      o.connect(g).connect(ctx.destination);
      o.start();
      o.stop(ctx.currentTime + CALL_BEEP_SECONDS);
    };
    beep();
    CALL.tone = { ctx, timer: setInterval(beep, CALL_BEEP_EVERY_MS) };
  } catch (ex) {
    // The ring tone is optional, so the call still shows when audio is unavailable.
  }
}

export function callNote(text) {
  const n = h("div", { class: "call-note notice", role: "status" }, text);
  document.body.append(n);
  setTimeout(() => n.remove(), NOTICE_MS);
}

function onCallMessage(m) {
  switch (m.t) {
    case "hello":
      CALL.id = m.id;
      CALL.ice = m.ice || [];
      break;
    case "presence":
      CALL.online = m.users || [];
      renderCallList();
      break;
    case "ring":
      if (CALL.room) {
        callSend({ t: "decline", room: m.room });
        return;
      }
      incomingCall(m);
      break;
    case "peers":
      for (const p of m.peers || []) startPeer(p.id, p.user, true);
      break;
    case "joined":
      startPeer(m.peer, m.user, false);
      break;
    case "signal":
      onSignal(m.from, m.user, m.data);
      break;
    case "left":
      dropPeer(m.peer);
      break;
    case "declined":
      callNote(m.user + " declined the call.");
      break;
    case "error":
      callNote(m.error);
      if (!CALL.peers.size) endCall();
      break;
  }
}

function incomingCall(m) {
  if (CALL.ringing) CALL.ringing.close();
  ringTone(true);
  let timer = 0;
  const box = h("div", { class: "call-ring", role: "alertdialog", "aria-label": "Incoming call" });
  const close = () => {
    ringTone(false);
    box.remove();
    clearTimeout(timer);
    CALL.ringing = null;
  };
  timer = setTimeout(() => {
    callSend({ t: "decline", room: m.room });
    close();
  }, CALL_RING_MS);
  box.append(
    h("b", null, (m.video ? "Video call from " : "Voice call from ") + m.from),
    h(
      "div",
      { class: "actions" },
      h(
        "button",
        {
          type: "button",
          onclick: () => {
            callSend({ t: "decline", room: m.room });
            close();
          },
        },
        "Decline",
      ),
      " ",
      h(
        "button",
        {
          type: "button",
          class: "primary",
          onclick: () => {
            close();
            joinCall(m.room, !!m.video);
          },
        },
        "Answer",
      ),
    ),
  );
  document.body.append(box);
  CALL.ringing = { close };
}

async function getMedia(video) {
  try {
    return await navigator.mediaDevices.getUserMedia({
      audio: true,
      video: video ? { width: { ideal: 1280 }, height: { ideal: 720 } } : false,
    });
  } catch (ex) {
    if (!video) throw ex;
    callNote("No camera, joining with the microphone only.");
    return await navigator.mediaDevices.getUserMedia({ audio: true, video: false });
  }
}

export async function startCall(users, video) {
  if (!users.length) return;
  if (!window.isSecureContext) {
    callNote(HTTPS_NOTE);
    return;
  }
  const b = new Uint8Array(CALL_ID_BYTES);
  crypto.getRandomValues(b);
  const room = Array.from(b, (x) => x.toString(16).padStart(2, "0")).join("");
  callSend({ t: "ring", room, to: users, video });
  await joinCall(room, video);
}

async function joinCall(room, video) {
  if (CALL.room) endCall();
  if (!window.isSecureContext) {
    callNote(HTTPS_NOTE);
    callSend({ t: "decline", room });
    return;
  }
  try {
    CALL.local = await getMedia(video);
  } catch (ex) {
    callNote("The microphone is not available: " + ex.message);
    callSend({ t: "decline", room });
    return;
  }
  CALL.room = room;
  CALL.video = video;
  showCallOverlay();
  callSend({ t: "join", room });
}

function endCall() {
  if (!CALL.room && !CALL.local) return;
  callSend({ t: "leave" });
  for (const id of [...CALL.peers.keys()]) dropPeer(id);
  for (const s of [CALL.local, CALL.screen]) if (s) for (const t of s.getTracks()) t.stop();
  CALL.local = null;
  CALL.screen = null;
  CALL.room = "";
  if (CALL.overlay) CALL.overlay.remove();
  CALL.overlay = null;
  CALL.grid = null;
}

function startPeer(id, user, offer) {
  if (CALL.peers.has(id) || !CALL.local) return;
  const pc = new RTCPeerConnection({ iceServers: CALL.ice });
  const tile = callTile(user, false);
  const peer = { pc, user, tile, polite: CALL.id > id, making: false, ignore: false, started: offer };
  CALL.peers.set(id, peer);
  for (const t of CALL.local.getTracks()) pc.addTrack(t, CALL.local);
  if (CALL.screen) {
    const sender = pc.getSenders().find((s) => s.track && s.track.kind === "video");
    if (sender) sender.replaceTrack(CALL.screen.getVideoTracks()[0]);
  }
  pc.ontrack = (ev) => {
    tile.video.srcObject = ev.streams[0];
  };
  pc.onicecandidate = (ev) => {
    if (ev.candidate) callSend({ t: "signal", to: id, data: { candidate: ev.candidate } });
  };
  pc.onconnectionstatechange = () => {
    tile.el.classList.toggle("weak", pc.connectionState === "disconnected" || pc.connectionState === "failed");
    if (pc.connectionState === "failed") pc.restartIce();
  };
  pc.onnegotiationneeded = async () => {
    if (!peer.started) return;
    try {
      peer.making = true;
      await pc.setLocalDescription();
      callSend({ t: "signal", to: id, data: { description: pc.localDescription } });
    } catch (ex) {
      console.warn("could not renegotiate the call", ex);
    } finally {
      peer.making = false;
    }
  };
}

async function onSignal(from, user, data) {
  if (!CALL.peers.has(from)) startPeer(from, user, false);
  const peer = CALL.peers.get(from);
  if (!peer) return;
  const pc = peer.pc;
  peer.started = true;
  try {
    if (data.description) {
      const collision = data.description.type === "offer" && (peer.making || pc.signalingState !== "stable");
      peer.ignore = !peer.polite && collision;
      if (peer.ignore) return;
      await pc.setRemoteDescription(data.description);
      if (data.description.type === "offer") {
        await pc.setLocalDescription();
        callSend({ t: "signal", to: from, data: { description: pc.localDescription } });
      }
    } else if (data.candidate) {
      try {
        await pc.addIceCandidate(data.candidate);
      } catch (ex) {
        if (!peer.ignore) throw ex;
      }
    }
  } catch (ex) {
    console.warn("could not apply a call signal", ex);
  }
}

function dropPeer(id) {
  const peer = CALL.peers.get(id);
  if (!peer) return;
  peer.pc.close();
  peer.tile.el.remove();
  CALL.peers.delete(id);
  layoutTiles();
}

function callTile(name, local) {
  const video = h("video", { autoplay: true, playsinline: true });
  video.muted = local;
  const el = h("div", { class: "call-tile" + (local ? " me" : "") }, video, h("span", { class: "who" }, name));
  if (CALL.grid) CALL.grid.append(el);
  layoutTiles();
  return { el, video };
}

function layoutTiles() {
  if (!CALL.grid) return;
  const n = CALL.grid.children.length;
  let columns = 3;
  if (n <= 1) columns = 1;
  else if (n <= 4) columns = 2;
  CALL.grid.style.gridTemplateColumns = "repeat(" + columns + ", minmax(0, 1fr))";
}

function videoSender(p) {
  return p.pc.getSenders().find((s) => s.track && s.track.kind === "video");
}

function showCallOverlay() {
  if (CALL.overlay) CALL.overlay.remove();
  CALL.grid = h("div", { class: "call-grid" });
  const ownTile = callTile("You", true);
  ownTile.video.srcObject = CALL.local;
  let micOff = false,
    camOff = false;
  const mic = h(
    "button",
    {
      type: "button",
      onclick: () => {
        micOff = !micOff;
        for (const t of CALL.local.getAudioTracks()) t.enabled = !micOff;
        mic.textContent = micOff ? "Unmute" : "Mute";
      },
    },
    "Mute",
  );
  const cam = h(
    "button",
    {
      type: "button",
      disabled: !CALL.local.getVideoTracks().length,
      onclick: () => {
        camOff = !camOff;
        for (const t of CALL.local.getVideoTracks()) t.enabled = !camOff;
        cam.textContent = camOff ? "Camera on" : "Camera off";
      },
    },
    "Camera off",
  );
  const share = shareButton(ownTile);
  const { pick, add } = addPersonButton();
  const hang = h("button", { type: "button", class: "danger", onclick: endCall }, "Hang up");
  CALL.overlay = h(
    "div",
    { class: "call-overlay", role: "dialog", "aria-label": "Call" },
    CALL.grid,
    pick,
    h("div", { class: "call-bar" }, mic, cam, share, add, hang),
  );
  CALL.grid.append(ownTile.el);
  document.body.append(CALL.overlay);
  layoutTiles();
}

function shareButton(ownTile) {
  const stopShare = () => {
    if (!CALL.screen) return;
    for (const t of CALL.screen.getTracks()) t.stop();
    CALL.screen = null;
    const cameraTrack = CALL.local && CALL.local.getVideoTracks()[0];
    for (const p of CALL.peers.values()) {
      const s = videoSender(p);
      if (s) s.replaceTrack(cameraTrack || null);
    }
    ownTile.video.srcObject = CALL.local;
    share.textContent = "Share screen";
  };
  const share = h(
    "button",
    {
      type: "button",
      onclick: async () => {
        if (CALL.screen) return stopShare();
        if (!navigator.mediaDevices.getDisplayMedia) {
          callNote("This browser cannot share its screen.");
          return;
        }
        try {
          CALL.screen = await navigator.mediaDevices.getDisplayMedia({ video: true });
        } catch (ex) {
          return;
        }
        const track = CALL.screen.getVideoTracks()[0];
        track.onended = stopShare;
        for (const p of CALL.peers.values()) {
          const s = videoSender(p);
          if (s) s.replaceTrack(track);
          else p.pc.addTrack(track, CALL.screen);
        }
        ownTile.video.srcObject = CALL.screen;
        share.textContent = "Stop sharing";
      },
    },
    "Share screen",
  );
  return share;
}

function addPersonButton() {
  const pick = h("div", { class: "call-pick", hidden: true });
  const add = h(
    "button",
    {
      type: "button",
      onclick: () => {
        const others = CALL.online.filter((u) => ![...CALL.peers.values()].some((p) => p.user === u));
        pick.replaceChildren(
          ...(others.length
            ? others.map((u) => h("label", { class: "check" }, h("input", { type: "checkbox", value: u }), " ", u))
            : [h("span", null, "No one else is online.")]),
          ...(others.length
            ? [
                h(
                  "button",
                  {
                    type: "button",
                    class: "primary",
                    onclick: () => {
                      const to = [...pick.querySelectorAll("input:checked")].map((x) => x.value);
                      if (to.length) callSend({ t: "ring", room: CALL.room, to, video: CALL.video });
                      pick.hidden = true;
                    },
                  },
                  "Ring",
                ),
              ]
            : []),
        );
        pick.hidden = !pick.hidden;
      },
    },
    "Add people",
  );
  return { pick, add };
}

export function renderCallList(target) {
  const box = target || document.getElementById("call_list");
  if (!box) return;
  if (!CALL.online.length) {
    box.replaceChildren(
      h(
        "div",
        { class: "empty" },
        "No one you can call has the dashboard open right now. People in your groups show up here while they are signed in.",
      ),
    );
    return;
  }
  box.replaceChildren(
    ...CALL.online.map((u) =>
      h(
        "div",
        { class: "call-row" },
        h("label", { class: "check" }, h("input", { type: "checkbox", value: u }), " ", h("b", null, u)),
        h("span", { class: "spacer" }),
        h("button", { type: "button", onclick: () => startCall([u], false) }, "Voice"),
        " ",
        h("button", { type: "button", class: "primary", onclick: () => startCall([u], true) }, "Video"),
      ),
    ),
  );
}

export async function callSettingsPanel() {
  const cfg = await api("GET", "/api/config");
  const calls = cfg.calls || {};
  const note = h("div");
  const on = h("input", { type: "checkbox", checked: !calls.disabled });
  const port = h("input", { type: "number", min: -1, max: MAX_PORT, value: calls.turnPort || DEFAULT_PORT.callRelay });
  const ports = h("input", { type: "text", value: calls.relayPorts || "", placeholder: "49160-49200" });
  const addr = h("input", { type: "text", value: calls.relayAddress || "", placeholder: "Server address" });
  return panel(
    "Call settings",
    h(
      "div",
      { class: "body" },
      note,
      h(
        "form",
        {
          class: "fields",
          onsubmit: async (e) => {
            e.preventDefault();
            try {
              await changeConfig((next) => {
                next.calls = Object.assign({}, calls, {
                  disabled: !on.checked,
                  turnPort: Number(port.value) || 0,
                  relayPorts: ports.value.trim(),
                  relayAddress: addr.value.trim(),
                });
              });
              route();
            } catch (ex) {
              flash(note, "error", ex.message);
            }
          },
        },
        field("Calls", h("label", { class: "check" }, on, " Turned on")),
        field(
          "Relay port",
          port,
          "UDP port for STUN and TURN, so calls work through firewalls and NAT. -1 turns the relay off.",
        ),
        field("Relayed ports", ports, "UDP port range the relay uses for call media. Open it in the firewall."),
        field(
          "Relay address",
          addr,
          "The public address devices use to reach the relay. Empty means the server address.",
        ),
        h("div", { class: "actions" }, h("button", { class: "primary" }, "Save")),
      ),
    ),
  );
}
