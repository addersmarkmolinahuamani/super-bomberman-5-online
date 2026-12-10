const path = require("path");
const http = require("http");
const express = require("express");
const cors = require("cors");
const { Server } = require("socket.io");
const { WebSocketServer } = require("ws");

const app = express();
const server = http.createServer(app);

app.use(cors({ origin: "*", methods: ["GET", "POST", "OPTIONS"] }));
app.use(express.json());

// Serve the mobile web app from /public (no-store for HTML/JS/CSS so mobile always gets latest fixes)
app.use(
  express.static(path.join(__dirname, "public"), {
    setHeaders(res, filePath) {
      if (/\.(html|js|css)$/i.test(filePath)) {
        res.setHeader("Cache-Control", "no-store, must-revalidate");
      }
    },
  })
);

// EmulatorJS-compatible Netplay state (mirrors EmulatorJS/EmulatorJS-Netplay protocol)
const rooms = new Map(); // sessionId -> { owner, players: Map<playerId, extra>, peers: [], room_name, game_id, domain, password, max_players }
const socketIndex = new Map(); // socketId -> { sessionId, playerId, lastChatAt }
const games = {};

function normalizePassword(p) {
  if (typeof p !== "string") return null;
  const trimmed = p.trim();
  if (!trimmed || trimmed.toLowerCase() === "none") return null;
  return trimmed;
}

function toStringLossy(obj, key) {
  if (!obj || typeof obj !== "object") return null;
  const val = obj[key];
  if (typeof val === "string") return val;
  if (typeof val === "number" || typeof val === "boolean") return String(val);
  return null;
}

function playersMapToObject(playersMap) {
  const out = {};
  for (const [k, v] of playersMap.entries()) {
    out[k] = v;
  }
  return out;
}

function collectSocketIds(playersMap) {
  const ids = [];
  for (const p of playersMap.values()) {
    if (p && typeof p.socketId === "string") {
      ids.push(p.socketId);
    }
  }
  return ids;
}

// Health check for Render / hosting platforms
app.get("/health", (_req, res) => {
  res.json({ ok: true, rooms: rooms.size });
});

// Optional ICE/TURN config (fast STUN by default; avoids slow dead public TURN timeouts)
app.get("/ice-config", (_req, res) => {
  const iceServers = [
    { urls: "stun:stun.l.google.com:19302" },
    { urls: "stun:stun1.l.google.com:19302" },
    { urls: "stun:stun.cloudflare.com:3478" },
  ];

  if (process.env.TURN_URL) {
    const turnEntry = { urls: process.env.TURN_URL };
    if (process.env.TURN_USER) turnEntry.username = process.env.TURN_USER;
    if (process.env.TURN_PASS) turnEntry.credential = process.env.TURN_PASS;
    iceServers.push(turnEntry);
  }

  res.json({ iceServers });
});

// EmulatorJS Netplay HTTP endpoints
app.get("/list", (req, res) => {
  const dom = req.query.domain;
  const gid = req.query.game_id;
  if (!dom || !gid) return res.json({});

  const out = {};
  for (const [sessionId, room] of rooms.entries()) {
    if (String(room.domain) !== String(dom) || String(room.game_id) !== String(gid)) {
      continue;
    }

    let ownerName = "Unknown";
    for (const p of room.players.values()) {
      if (p && p.socketId === room.owner && typeof p.player_name === "string") {
        ownerName = p.player_name;
        break;
      }
    }

    out[sessionId] = {
      room_name: room.room_name,
      current: room.players.size,
      max: room.max_players,
      player_name: ownerName,
      hasPassword: room.password !== null,
      gameId: room.game_id,
    };
  }

  res.json(out);
});

app.get("/games", (_req, res) => {
  res.json(games);
});

const io = new Server(server, {
  cors: {
    origin: "*",
    methods: ["GET", "POST"],
  },
  destroyUpgrade: false,
  pingInterval: 10000,
  pingTimeout: 25000,
  maxHttpBufferSize: 50 * 1024 * 1024, // Support large SNES save-state snapshots
});

function leaveInternal(socket) {
  const sid = socket.id;
  const idx = socketIndex.get(sid);
  if (!idx) return;

  const { sessionId, playerId } = idx;
  const room = rooms.get(sessionId);

  let playersSnapshot = null;
  let socketIdsSnapshot = [];
  let newOwnerRenegotiate = null;

  if (room) {
    room.players.delete(playerId);
    room.peers = room.peers.filter((p) => p.source !== sid && p.target !== sid);

    if (room.owner === sid && room.players.size > 0) {
      const nextPlayer = room.players.values().next().value;
      if (nextPlayer && typeof nextPlayer.socketId === "string") {
        const newOwner = nextPlayer.socketId;
        room.owner = newOwner;
        for (const peer of room.peers) {
          if (peer.source === sid) peer.source = newOwner;
        }
        if (room.peers.length > 0) {
          newOwnerRenegotiate = {
            newOwner,
            target: room.peers[0].target,
          };
        }
      }
    }

    playersSnapshot = playersMapToObject(room.players);
    socketIdsSnapshot = collectSocketIds(room.players);

    if (room.players.size === 0) {
      rooms.delete(sessionId);
    }
  }

  if (newOwnerRenegotiate) {
    io.to(newOwnerRenegotiate.newOwner).emit("webrtc-signal", {
      target: newOwnerRenegotiate.target,
      requestRenegotiate: true,
    });
  }

  if (socketIdsSnapshot.length > 0 && playersSnapshot) {
    for (const targetSid of socketIdsSnapshot) {
      if (targetSid !== sid) {
        io.to(targetSid).emit("users-updated", playersSnapshot);
      }
    }
  }

  socketIndex.delete(sid);
  socket.leave(sessionId);
}

io.on("connection", (socket) => {
  socket.join(socket.id);

  socket.on("open-room", (data = {}, ack) => {
    const safeAck = typeof ack === "function" ? ack : () => {};
    const extra = data && typeof data.extra === "object" && data.extra !== null ? { ...data.extra } : {};

    const sessionId = toStringLossy(extra, "sessionid") || "";
    const playerId = toStringLossy(extra, "userid") || toStringLossy(extra, "playerId") || "";

    if (!sessionId || !playerId) {
      return safeAck("Invalid data: sessionId and playerId required");
    }

    if (rooms.has(sessionId)) {
      return safeAck("Room already exists");
    }

    const roomName = toStringLossy(extra, "room_name") || `Room ${sessionId}`;
    const gameId = toStringLossy(extra, "game_id") || "default";
    const domain = toStringLossy(extra, "domain") || "unknown";
    const maxPlayers = Number(data.maxPlayers) || 5;
    const password = normalizePassword(data.password);

    extra.socketId = socket.id;

    const players = new Map();
    players.set(playerId, extra);

    rooms.set(sessionId, {
      owner: socket.id,
      players,
      peers: [],
      room_name: roomName,
      game_id: gameId,
      domain,
      password,
      max_players: maxPlayers,
    });

    socket.join(sessionId);
    socketIndex.set(socket.id, {
      sessionId,
      playerId,
      lastChatAt: 0,
    });

    safeAck(null);

    const payload = playersMapToObject(players);
    socket.emit("users-updated", payload);
  });

  socket.on("join-room", (data = {}, ack) => {
    const safeAck = typeof ack === "function" ? ack : () => {};
    const extra = data && typeof data.extra === "object" && data.extra !== null ? { ...data.extra } : {};

    const sessionId = toStringLossy(extra, "sessionid") || "";
    const playerId = toStringLossy(extra, "userid") || toStringLossy(extra, "playerId") || "";

    if (!sessionId || !playerId) {
      return safeAck("Invalid data: sessionId and playerId required");
    }

    const room = rooms.get(sessionId);
    if (!room) {
      return safeAck("Room not found");
    }

    const providedPw = normalizePassword(data.password);
    if (room.password !== null && providedPw !== room.password) {
      return safeAck("Incorrect password");
    }

    if (room.players.size >= room.max_players) {
      return safeAck("Room full");
    }

    extra.socketId = socket.id;
    room.players.set(playerId, extra);

    socket.join(sessionId);
    socketIndex.set(socket.id, {
      sessionId,
      playerId,
      lastChatAt: 0,
    });

    const playersSnapshot = playersMapToObject(room.players);
    const socketIds = collectSocketIds(room.players);

    safeAck(null, playersSnapshot);

    for (const targetSid of socketIds) {
      io.to(targetSid).emit("users-updated", playersSnapshot);
    }
  });

  socket.on("leave-room", () => {
    leaveInternal(socket);
  });

  socket.on("disconnect", () => {
    leaveInternal(socket);
  });

  socket.on("chat-message", (data, ack) => {
    const safeAck = typeof ack === "function" ? ack : () => {};
    const idx = socketIndex.get(socket.id);
    if (!idx) return safeAck({ ok: false, error: "Not in a room" });

    const now = Date.now();
    if (now - idx.lastChatAt < 400) {
      return safeAck({ ok: false, error: "Slow down" });
    }
    idx.lastChatAt = now;

    let toStr = "all";
    let message = "";
    if (typeof data === "string") {
      message = data;
    } else if (data && typeof data === "object") {
      if (data.to != null) toStr = String(data.to).trim() || "all";
      if (typeof data.message === "string") message = data.message;
    }

    message = message.replace(/\s+/g, " ").trim().slice(0, 300);
    if (!message) return safeAck({ ok: false, error: "Empty message" });

    const room = rooms.get(idx.sessionId);
    if (!room) return safeAck({ ok: false, error: "Room not found" });

    const fromPlayer = room.players.get(idx.playerId);
    if (!fromPlayer) return safeAck({ ok: false, error: "Not in room" });

    const playerName = toStringLossy(fromPlayer, "player_name") || "Unknown";
    const isPrivate = toStr.toLowerCase() !== "all" && toStr !== idx.playerId;

    let targetSocket = null;
    if (isPrivate) {
      const targetPlayer = room.players.get(toStr);
      if (targetPlayer && typeof targetPlayer.socketId === "string") {
        targetSocket = targetPlayer.socketId;
      } else {
        for (const p of room.players.values()) {
          if (p && p.socketId === toStr) {
            targetSocket = toStr;
            break;
          }
        }
      }
    }

    const payload = {
      ts: now,
      to: targetSocket ? toStr : "all",
      userid: idx.playerId,
      player_name: playerName,
      message,
    };

    if (targetSocket) {
      socket.emit("chat-message", payload);
      io.to(targetSocket).emit("chat-message", payload);
    } else {
      for (const sid of collectSocketIds(room.players)) {
        io.to(sid).emit("chat-message", payload);
      }
    }

    safeAck({ ok: true });
  });

  socket.on("webrtc-signal", (data = {}) => {
    const sender = socket.id;
    const idx = socketIndex.get(sender);
    const request = Boolean(data.requestRenegotiate);

    if (!request && !data.target) return;
    const target = data.target || "";

    if (data.offer && idx) {
      const room = rooms.get(idx.sessionId);
      if (room) {
        const exists = room.peers.some((p) => p.source === sender && p.target === target);
        if (!exists) room.peers.push({ source: sender, target });
      }
    }

    const payload = { sender };
    if (request) {
      payload.requestRenegotiate = true;
    } else {
      if (data.candidate !== undefined) payload.candidate = data.candidate;
      if (data.offer !== undefined) payload.offer = data.offer;
      if (data.answer !== undefined) payload.answer = data.answer;
    }

    io.to(target).emit("webrtc-signal", payload);
  });

  for (const eventName of ["data-message", "snapshot", "input"]) {
    socket.on(eventName, (payload) => {
      const idx = socketIndex.get(socket.id);
      if (!idx) return;
      const room = rooms.get(idx.sessionId);
      if (!room) return;
      for (const sid of collectSocketIds(room.players)) {
        if (sid !== socket.id) {
          if (eventName === "snapshot") {
            // Volatile emit drops stale video frames instead of queuing multi-second lag
            io.to(sid).volatile.emit(eventName, payload);
          } else {
            io.to(sid).emit(eventName, payload);
          }
        }
      }
    });
  }
});

// Cleanup empty rooms periodically
setInterval(() => {
  for (const [id, room] of rooms.entries()) {
    if (room.players.size === 0) rooms.delete(id);
  }
}, 60_000);

// ============================================================================
// NATIVE ANDROID APP ONLINE RELAY (RollBack 2-byte inputs + GZIP state sync)
// Path: wss://<host>/online  |  Room list: GET /online/rooms
// ============================================================================
const nativeRooms = new Map(); // code -> { code, roomName, romCrc, createdAt, slots: Map<port(0..4), ws> }

function generateRoomCode() {
  for (let i = 0; i < 50; i++) {
    const code = String(Math.floor(1000 + Math.random() * 9000));
    if (!nativeRooms.has(code)) return code;
  }
  return String(Date.now()).slice(-4);
}

function sendJson(ws, obj) {
  if (ws && ws.readyState === 1) {
    ws.send(JSON.stringify(obj));
  }
}

function broadcastNativePlayerCount(room) {
  const count = room.slots.size;
  for (const peerWs of room.slots.values()) {
    sendJson(peerWs, { type: "players", count, maxPlayers: 5, code: room.code });
  }
}

app.get("/online/rooms", (_req, res) => {
  const list = [];
  for (const room of nativeRooms.values()) {
    if (room.slots.size > 0 && room.slots.has(0)) {
      list.push({
        code: room.code,
        roomName: room.roomName,
        players: room.slots.size,
        maxPlayers: 5,
        romCrc: room.romCrc,
      });
    }
  }
  res.json({ rooms: list });
});

const nativeWss = new WebSocketServer({ noServer: true, maxPayload: 4 * 1024 * 1024 });

server.on("upgrade", (req, socket, head) => {
  const urlPath = (req.url || "").split("?")[0];
  if (urlPath === "/online") {
    nativeWss.handleUpgrade(req, socket, head, (ws) => {
      nativeWss.emit("connection", ws, req);
    });
  }
  // Note: /socket.io/ upgrades are handled automatically by Socket.IO's own upgrade listener
});

nativeWss.on("connection", (ws) => {
  ws.isAlive = true;
  ws.nativeRoomCode = null;
  ws.nativePort = -1;

  ws.on("pong", () => {
    ws.isAlive = true;
  });

  ws.on("message", (data, isBinary) => {
    // Binary frames: ultra-fast raw relay for 2-byte inputs, GZIP state sync, and ping/pong!
    if (isBinary) {
      const buf = Buffer.isBuffer(data) ? data : Buffer.from(data);
      if (buf.length < 1) return;

      const msgType = buf[0];
      // 0x02 = PING -> echo back 0x03 PONG directly from server (or relay)
      if (msgType === 2 && buf.length >= 9) {
        const pong = Buffer.from(buf);
        pong[0] = 3;
        if (ws.readyState === 1) ws.send(pong, { binary: true });
        return;
      }

      const code = ws.nativeRoomCode;
      if (!code) return;
      const room = nativeRooms.get(code);
      if (!room) return;

      // 0x01 = INPUT, 0x04 = STATE_SYNC (Host -> all guests), 0x05 = REQUEST_SYNC (Guest -> Host)
      if (msgType === 5) {
        const hostWs = room.slots.get(0);
        if (hostWs && hostWs !== ws && hostWs.readyState === 1) {
          hostWs.send(buf, { binary: true });
        }
        return;
      }

      for (const [port, peerWs] of room.slots.entries()) {
        if (peerWs !== ws && peerWs.readyState === 1) {
          // Drop stale input frames only if socket backpressure is high (> 256 KB queued)
          if (msgType === 1 && peerWs.bufferedAmount > 262144) continue;
          peerWs.send(buf, { binary: true });
        }
      }
      return;
    }

    // Text JSON control frames: create / join / resync
    let msg;
    try {
      msg = JSON.parse(data.toString("utf8"));
    } catch {
      return;
    }

    if (msg.type === "create") {
      const code = (msg.code && /^\d{4,6}$/.test(String(msg.code)) && !nativeRooms.has(String(msg.code)))
        ? String(msg.code)
        : generateRoomCode();
      const roomName = String(msg.roomName || `Sala #${code}`).trim().slice(0, 32) || `Sala #${code}`;
      const romCrc = String(msg.romCrc || "").toUpperCase();

      const slots = new Map();
      slots.set(0, ws);
      const room = { code, roomName, romCrc, createdAt: Date.now(), slots };
      nativeRooms.set(code, room);

      ws.nativeRoomCode = code;
      ws.nativePort = 0;

      sendJson(ws, { type: "welcome", port: 0, code, roomName, count: 1, maxPlayers: 5 });
      return;
    }

    if (msg.type === "join") {
      const code = String(msg.code || "").trim();
      const romCrc = String(msg.romCrc || "").toUpperCase();
      const room = nativeRooms.get(code);

      if (!room || !room.slots.has(0)) {
        sendJson(ws, { type: "error", message: `No se encontró la sala #${code}` });
        return;
      }

      if (room.romCrc && romCrc && room.romCrc !== romCrc) {
        sendJson(ws, { type: "error", message: "Tu archivo ROM no coincide con el del anfitrión (usa el mismo BOMBER5.SMC)" });
        return;
      }

      let assignedPort = -1;
      for (let p = 1; p <= 4; p++) {
        if (!room.slots.has(p)) {
          assignedPort = p;
          break;
        }
      }

      if (assignedPort === -1) {
        sendJson(ws, { type: "error", message: "Sala llena (máximo 5 jugadores)" });
        return;
      }

      room.slots.set(assignedPort, ws);
      ws.nativeRoomCode = code;
      ws.nativePort = assignedPort;

      sendJson(ws, {
        type: "welcome",
        port: assignedPort,
        code: room.code,
        roomName: room.roomName,
        count: room.slots.size,
        maxPlayers: 5,
      });

      broadcastNativePlayerCount(room);

      // Ask Host to send a fresh GZIP save-state snapshot immediately
      const hostWs = room.slots.get(0);
      if (hostWs && hostWs.readyState === 1) {
        sendJson(hostWs, { type: "guest_joined", port: assignedPort, count: room.slots.size });
      }
      return;
    }
  });

  ws.on("close", () => {
    const code = ws.nativeRoomCode;
    const port = ws.nativePort;
    if (!code || port < 0) return;
    const room = nativeRooms.get(code);
    if (!room) return;

    room.slots.delete(port);

    if (port === 0) {
      // Host left -> notify guests and close room
      for (const peerWs of room.slots.values()) {
        sendJson(peerWs, { type: "error", message: "El anfitrión cerró la sala" });
        try { peerWs.close(); } catch {}
      }
      nativeRooms.delete(code);
    } else if (room.slots.size === 0) {
      nativeRooms.delete(code);
    } else {
      broadcastNativePlayerCount(room);
      const hostWs = room.slots.get(0);
      if (hostWs && hostWs.readyState === 1) {
        sendJson(hostWs, { type: "guest_left", port, count: room.slots.size });
      }
    }
  });
});

// Keepalive ping every 15s so Render reverse proxy never drops native WebSockets
setInterval(() => {
  for (const ws of nativeWss.clients) {
    if (!ws.isAlive) {
      ws.terminate();
      continue;
    }
    ws.isAlive = false;
    try { ws.ping(); } catch {}
  }
}, 15_000);

const PORT = Number(process.env.PORT) || 3000;
server.listen(PORT, "0.0.0.0", () => {
  console.log(`Super Bomberman 5 Online + Netplay Server escuchando en http://localhost:${PORT}`);
});
