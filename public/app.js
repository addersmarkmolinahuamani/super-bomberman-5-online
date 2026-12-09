(() => {
  const DB_NAME = "sb5-online-db";
  const STORE_NAME = "roms";
  const ROM_KEY = "last-rom";
  const STORAGE_NETPLAY = "sb5_netplay_url";
  const STORAGE_GAME_ID = "sb5_game_id";
  const DEFAULT_GAME_ID = 5005;

  const lobbyEl = document.getElementById("lobby");
  const stageEl = document.getElementById("stage");
  const stageTitleEl = document.getElementById("stage-title");
  const dropzoneEl = document.getElementById("dropzone");
  const romInputEl = document.getElementById("rom-input");
  const savedBoxEl = document.getElementById("saved-rom-box");
  const savedNameEl = document.getElementById("saved-rom-name");
  const playSavedBtn = document.getElementById("play-saved-btn");
  const clearSavedBtn = document.getElementById("clear-saved-btn");
  const netplayUrlEl = document.getElementById("netplay-url");
  const gameIdEl = document.getElementById("game-id");
  const saveConfigBtn = document.getElementById("save-config-btn");
  const shareLinkBtn = document.getElementById("share-link-btn");
  const configFeedbackEl = document.getElementById("config-feedback");
  const statusPillEl = document.getElementById("server-status");
  const statusTextEl = document.getElementById("server-status-text");
  const exitGameBtn = document.getElementById("exit-game-btn");
  const fullscreenBtn = document.getElementById("fullscreen-btn");

  let cachedRom = null;

  // --- IndexedDB helpers so mobile friends only pick BOMBER5.SMC once ---
  function openDb() {
    return new Promise((resolve, reject) => {
      const req = indexedDB.open(DB_NAME, 1);
      req.onupgradeneeded = () => {
        if (!req.result.objectStoreNames.contains(STORE_NAME)) {
          req.result.createObjectStore(STORE_NAME);
        }
      };
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => reject(req.error);
    });
  }

  async function saveRomLocally(name, buffer) {
    try {
      const db = await openDb();
      await new Promise((resolve, reject) => {
        const tx = db.transaction(STORE_NAME, "readwrite");
        tx.objectStore(STORE_NAME).put({ name, buffer }, ROM_KEY);
        tx.oncomplete = () => resolve();
        tx.onerror = () => reject(tx.error);
      });
    } catch {
      // Ignore storage quota / private mode issues
    }
  }

  async function loadSavedRom() {
    try {
      const db = await openDb();
      return await new Promise((resolve, reject) => {
        const tx = db.transaction(STORE_NAME, "readonly");
        const req = tx.objectStore(STORE_NAME).get(ROM_KEY);
        req.onsuccess = () => resolve(req.result || null);
        req.onerror = () => reject(req.error);
      });
    } catch {
      return null;
    }
  }

  async function clearSavedRom() {
    try {
      const db = await openDb();
      await new Promise((resolve, reject) => {
        const tx = db.transaction(STORE_NAME, "readwrite");
        tx.objectStore(STORE_NAME).delete(ROM_KEY);
        tx.oncomplete = () => resolve();
        tx.onerror = () => reject(tx.error);
      });
    } catch {
      // Ignore
    }
  }

  // --- Netplay server URL resolution ---
  function normalizeServerUrl(url) {
    return (url || "").trim().replace(/\/+$/, "");
  }

  function getDefaultServerUrl() {
    const params = new URLSearchParams(window.location.search);
    const fromQuery = normalizeServerUrl(params.get("server"));
    if (fromQuery) {
      localStorage.setItem(STORAGE_NETPLAY, fromQuery);
      return fromQuery;
    }

    const fromStorage = normalizeServerUrl(localStorage.getItem(STORAGE_NETPLAY));
    if (fromStorage) return fromStorage;

    // If served from our own Node server (Render / localhost / LAN), use same origin
    const host = window.location.hostname;
    if (host && !host.endsWith("github.io") && window.location.protocol.startsWith("http")) {
      return window.location.origin;
    }

    return "";
  }

  async function checkServerHealth(url) {
    const clean = normalizeServerUrl(url);
    statusPillEl.className = "status-pill status-checking";

    if (!clean) {
      statusPillEl.className = "status-pill status-offline";
      statusTextEl.textContent =
        "Modo local (solo). Configura una URL de servidor Netplay para jugar online.";
      return false;
    }

    statusTextEl.textContent = "Conectando al servidor Netplay...";

    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 5000);

    try {
      const res = await fetch(`${clean}/health`, {
        method: "GET",
        mode: "cors",
        signal: controller.signal,
      });
      clearTimeout(timer);
      if (res.ok) {
        const data = await res.json().catch(() => ({}));
        const roomsCount = typeof data.rooms === "number" ? data.rooms : 0;
        statusPillEl.className = "status-pill status-online";
        statusTextEl.textContent = `Servidor Netplay activo (${roomsCount} sala${roomsCount === 1 ? "" : "s"} abierta${roomsCount === 1 ? "" : "s"})`;
        return true;
      }
      throw new Error("Bad response");
    } catch {
      clearTimeout(timer);
      statusPillEl.className = "status-pill status-offline";
      statusTextEl.textContent =
        "No se pudo conectar al servidor Netplay (si está en Render Free, espera 30s y reintenta).";
      return false;
    }
  }

  // --- Launch EmulatorJS ---
  function launchGame(romName, arrayBuffer) {
    const blob = new Blob([arrayBuffer], { type: "application/octet-stream" });
    const blobUrl = URL.createObjectURL(blob);

    const netplayUrl = normalizeServerUrl(netplayUrlEl.value);
    const gameId = Number(gameIdEl.value) || DEFAULT_GAME_ID;

    lobbyEl.classList.add("hidden");
    stageEl.classList.remove("hidden");
    stageTitleEl.textContent = romName.replace(/\.(smc|sfc|zip)$/i, "");

    // Configure EmulatorJS globals before loading loader.js
    window.EJS_player = "#game";
    window.EJS_core = "snes";
    window.EJS_gameName = romName;
    window.EJS_gameUrl = blobUrl;
    window.EJS_pathtodata = "https://cdn.emulatorjs.org/stable/data/";
    window.EJS_color = "#f97316";
    window.EJS_language = "es-ES";
    window.EJS_startOnLoaded = true;
    window.EJS_multitap = true;
    window.EJS_gameID = gameId;

    if (netplayUrl) {
      window.EJS_netplayServer = netplayUrl;
      window.EJS_netplayICEServers = [
        { urls: "stun:stun.l.google.com:19302" },
        { urls: "stun:stun1.l.google.com:19302" },
        { urls: "stun:stun2.l.google.com:19302" },
        { urls: "stun:stun.nextcloud.com:3478" },
        {
          urls: "turn:openrelay.metered.ca:80",
          username: "openrelayproject",
          credential: "openrelayproject",
        },
        {
          urls: "turn:openrelay.metered.ca:443",
          username: "openrelayproject",
          credential: "openrelayproject",
        },
      ];
    }

    const script = document.createElement("script");
    script.src = "https://cdn.emulatorjs.org/stable/data/loader.js";
    script.async = true;
    document.body.appendChild(script);
  }

  async function handleFile(file) {
    if (!file) return;
    const buffer = await file.arrayBuffer();
    await saveRomLocally(file.name, buffer);
    cachedRom = { name: file.name, buffer };
    launchGame(file.name, buffer);
  }

  // --- UI Event listeners ---
  dropzoneEl.addEventListener("click", () => romInputEl.click());
  dropzoneEl.addEventListener("keydown", (e) => {
    if (e.key === "Enter" || e.key === " ") {
      e.preventDefault();
      romInputEl.click();
    }
  });

  romInputEl.addEventListener("change", (e) => {
    const file = e.target.files && e.target.files[0];
    handleFile(file);
  });

  dropzoneEl.addEventListener("dragover", (e) => {
    e.preventDefault();
    dropzoneEl.classList.add("dragover");
  });

  dropzoneEl.addEventListener("dragleave", () => {
    dropzoneEl.classList.remove("dragover");
  });

  dropzoneEl.addEventListener("drop", (e) => {
    e.preventDefault();
    dropzoneEl.classList.remove("dragover");
    const file = e.dataTransfer && e.dataTransfer.files && e.dataTransfer.files[0];
    handleFile(file);
  });

  playSavedBtn.addEventListener("click", () => {
    if (cachedRom) {
      launchGame(cachedRom.name, cachedRom.buffer);
    }
  });

  clearSavedBtn.addEventListener("click", async () => {
    await clearSavedRom();
    cachedRom = null;
    savedBoxEl.classList.add("hidden");
    romInputEl.value = "";
  });

  saveConfigBtn.addEventListener("click", async () => {
    const url = normalizeServerUrl(netplayUrlEl.value);
    const gid = Number(gameIdEl.value) || DEFAULT_GAME_ID;
    netplayUrlEl.value = url;
    gameIdEl.value = gid;

    if (url) {
      localStorage.setItem(STORAGE_NETPLAY, url);
    } else {
      localStorage.removeItem(STORAGE_NETPLAY);
    }
    localStorage.setItem(STORAGE_GAME_ID, String(gid));

    configFeedbackEl.textContent = "Configuración guardada. Probando servidor...";
    const ok = await checkServerHealth(url);
    configFeedbackEl.textContent = ok
      ? "Conexión exitosa con el servidor Netplay."
      : "Guardado, pero el servidor no respondió aún.";
  });

  shareLinkBtn.addEventListener("click", async () => {
    const url = normalizeServerUrl(netplayUrlEl.value);
    const shareUrl = new URL(window.location.href);
    if (url) {
      shareUrl.searchParams.set("server", url);
    } else {
      shareUrl.searchParams.delete("server");
    }

    try {
      await navigator.clipboard.writeText(shareUrl.toString());
      configFeedbackEl.textContent = "Enlace copiado. Compártelo por WhatsApp con tus amigos.";
    } catch {
      configFeedbackEl.textContent = `Copia este enlace: ${shareUrl.toString()}`;
    }
  });

  exitGameBtn.addEventListener("click", () => {
    window.location.reload();
  });

  fullscreenBtn.addEventListener("click", () => {
    const el = document.documentElement;
    if (!document.fullscreenElement) {
      if (el.requestFullscreen) el.requestFullscreen().catch(() => {});
    } else if (document.exitFullscreen) {
      document.exitFullscreen().catch(() => {});
    }
  });

  // --- Init ---
  async function init() {
    const initialServer = getDefaultServerUrl();
    netplayUrlEl.value = initialServer;

    const savedGid = localStorage.getItem(STORAGE_GAME_ID);
    if (savedGid) gameIdEl.value = savedGid;

    checkServerHealth(initialServer);

    cachedRom = await loadSavedRom();
    if (cachedRom && cachedRom.name && cachedRom.buffer) {
      savedNameEl.textContent = cachedRom.name;
      savedBoxEl.classList.remove("hidden");
    }
  }

  init();
})();
