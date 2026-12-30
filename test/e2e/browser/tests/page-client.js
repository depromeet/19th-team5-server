// Runs inside the test page as the frontend would: REST through the page's
// own origin (/api, which the fixture forwards to core like the Vercel
// rewrite), WebSocket and WebRTC straight to realtime.
const messages = [];
let accessToken = "";
let ws = null;
let pc = null;
let localStream = null;
const receivers = new Map();

async function api(method, path, body) {
  const headers = {};
  if (body !== undefined) headers["Content-Type"] = "application/json";
  if (accessToken) headers.Authorization = `Bearer ${accessToken}`;
  const res = await fetch(path, {
    method,
    headers,
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  if (!res.ok) throw new Error(`${method} ${path}: ${res.status} ${await res.text()}`);
  return res.status === 204 ? null : res.json();
}

function send(type, payload) {
  ws.send(JSON.stringify(payload === undefined ? { type } : { type, payload }));
}

async function handleOffer({ sdp, offerId }) {
  await pc.setRemoteDescription({ type: "offer", sdp });
  if (!pc.getSenders().some((s) => s.track)) {
    for (const track of localStream.getAudioTracks()) pc.addTrack(track, localStream);
  }
  await pc.setLocalDescription(await pc.createAnswer());
  send("voice.answer", { sdp: pc.localDescription.sdp, offerId });
}

window.e2e = {
  messages,

  async login(email, password) {
    ({ accessToken } = await api("POST", "/api/v1/auth/login", { email, password }));
  },

  api,
  send,

  // disconnect drops the WebSocket but keeps the voice connection, as a lost
  // network does. Messages received before are cleared.
  disconnect() {
    ws.onclose = null;
    ws.close();
    messages.length = 0;
  },

  async connect(realtimeURL, interviewId) {
    const { ticket } = await api("POST", "/api/v1/auth/ws-ticket");
    ws = new WebSocket(`${realtimeURL}/ws?ticket=${encodeURIComponent(ticket)}`);
    ws.onmessage = (event) => {
      const msg = JSON.parse(event.data);
      if (msg.type === "voice.offer") {
        handleOffer(msg.payload).catch((err) => messages.push({ type: "client.error", payload: String(err) }));
        return;
      }
      messages.push(msg);
    };
    ws.onclose = (event) => messages.push({ type: "ws.close", payload: { code: event.code, reason: event.reason } });
    await new Promise((resolve, reject) => {
      ws.onopen = resolve;
      ws.onerror = () => reject(new Error("WebSocket failed to open"));
    });
    send("room.join", { interviewId });
  },

  async joinVoice() {
    localStream = await navigator.mediaDevices.getUserMedia({ audio: true });
    pc = new RTCPeerConnection();
    pc.ontrack = (event) => {
      // realtime sets each remote stream's ID to the sender's participant ID.
      receivers.set(event.streams[0].id, event.receiver);
    };
    pc.onicecandidate = (event) => {
      if (event.candidate) send("voice.candidate", event.candidate.toJSON());
    };
    send("voice.join");
  },

  voiceState() {
    return pc.connectionState;
  },

  // bytesReceived returns the audio bytes received from participantId.
  async bytesReceived(participantId) {
    const receiver = receivers.get(participantId);
    if (!receiver) return 0;
    let bytes = 0;
    (await receiver.getStats()).forEach((r) => {
      if (r.type === "inbound-rtp") bytes += r.bytesReceived || 0;
    });
    return bytes;
  },

  // selectedPath describes the selected ICE candidate pair, such as
  // "udp 52.62.68.79:50000".
  async selectedPath() {
    const stats = await pc.getStats();
    let path = "";
    stats.forEach((r) => {
      if (r.type === "transport" && r.selectedCandidatePairId) {
        const remote = stats.get(stats.get(r.selectedCandidatePairId).remoteCandidateId);
        path = `${remote.protocol} ${remote.address}:${remote.port}`;
      }
    });
    return path;
  },
};
