(() => {
  // CRITICAL FOR MOBILE NETPLAY:
  // Force preserveDrawingBuffer: true on WebGL contexts so Android Chrome can capture
  // live game frames from RetroArch's WebGL canvas instead of cleared black frames.
  const origGetContext = HTMLCanvasElement.prototype.getContext;
  HTMLCanvasElement.prototype.getContext = function (type, attrs) {
    if (type === "webgl" || type === "webgl2" || type === "experimental-webgl") {
      attrs = Object.assign({}, attrs, { preserveDrawingBuffer: true });
    }
    return origGetContext.call(this, type, attrs);
  };

  const DB_NAME = "sb5-online-db";
  const STORE_NAME = "roms";
  const ROM_KEY = "last-rom";
  const STORAGE_NETPLAY = "sb5_netplay_url";
  const STORAGE_GAME_ID = "sb5_game_id";
  const DEFAULT_GAME_ID = 5005;

  const lobbyEl = document.getElementById("lobby");
  const stageEl = document.getElementById("stage");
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
  const netplayBadgeEl = document.getElementById("netplay-badge");
  const netplayBtn = document.getElementById("netplay-btn");
  const helpBtn = document.getElementById("help-btn");
  const fullscreenBtn = document.getElementById("fullscreen-btn");
  const joystickZoneEl = document.getElementById("joystick-zone");
  const joystickBaseEl = document.getElementById("joystick-base");
  const joystickKnobEl = document.getElementById("joystick-knob");
  const stageToastEl = document.getElementById("stage-toast");
  const helpDialogEl = document.getElementById("mp-help-dialog");
  const closeHelpBtn = document.getElementById("close-help-btn");
  const openNetplayFromHelpBtn = document.getElementById("open-netplay-from-help");
  const installAppBtn = document.getElementById("install-app-btn");

  let cachedRom = null;
  let toastTimer = null;
  let deferredInstallPrompt = null;

  function showStageToast(msg, ms = 2600) {
    if (!stageToastEl) return;
    stageToastEl.textContent = msg;
    stageToastEl.classList.remove("hidden");
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => {
      stageToastEl.classList.add("hidden");
    }, ms);
  }

  function setNetplayBadge(text, mode) {
    if (!netplayBadgeEl) return;
    if (!text) {
      netplayBadgeEl.className = "netplay-badge hidden";
      netplayBadgeEl.textContent = "";
      return;
    }
    netplayBadgeEl.textContent = text;
    netplayBadgeEl.className = `netplay-badge ${mode ? "mode-" + mode : ""}`;
  }

  function isTouchDevice() {
    return (
      window.matchMedia("(pointer: coarse)").matches ||
      "ontouchstart" in window ||
      navigator.maxTouchPoints > 0
    );
  }

  // --- Adaptive Floating Circular Joystick (Free Fire style) ---
  function initFloatingJoystick() {
    if (!isTouchDevice() || !joystickZoneEl || !joystickBaseEl || !joystickKnobEl) return;

    document.body.classList.add("custom-joystick-active");
    joystickZoneEl.classList.remove("hidden");

    const BTN = { UP: 4, DOWN: 5, LEFT: 6, RIGHT: 7 };
    const MAX_RADIUS = 46;
    const FOLLOW_THRESHOLD = 54;
    const DEADZONE = 7;

    let activeTouchId = null;
    let originX = 0;
    let originY = 0;
    const pressed = { 4: 0, 5: 0, 6: 0, 7: 0 };

    function sendInput(id, value) {
      if (pressed[id] === value) return;
      pressed[id] = value;
      const gm = window.EJS_emulator && window.EJS_emulator.gameManager;
      if (gm && typeof gm.simulateInput === "function") {
        gm.simulateInput(0, id, value);
      }
    }

    function setDirections(up, down, left, right) {
      sendInput(BTN.UP, up ? 1 : 0);
      sendInput(BTN.DOWN, down ? 1 : 0);
      sendInput(BTN.LEFT, left ? 1 : 0);
      sendInput(BTN.RIGHT, right ? 1 : 0);
      joystickBaseEl.dataset.up = up ? "1" : "0";
      joystickBaseEl.dataset.down = down ? "1" : "0";
      joystickBaseEl.dataset.left = left ? "1" : "0";
      joystickBaseEl.dataset.right = right ? "1" : "0";
    }

    function resetJoystick() {
      activeTouchId = null;
      setDirections(false, false, false, false);
      joystickBaseEl.classList.remove("active");
      joystickBaseEl.style.left = "";
      joystickBaseEl.style.top = "";
      joystickKnobEl.style.transform = "translate(-50%, -50%)";
    }

    function clampOrigin(x, y, rect) {
      const pad = 42;
      return {
        x: Math.max(pad, Math.min(rect.width - pad, x)),
        y: Math.max(pad, Math.min(rect.height - pad, y)),
      };
    }

    function updateFromTouch(touch) {
      const rect = joystickZoneEl.getBoundingClientRect();
      const tx = touch.clientX - rect.left;
      const ty = touch.clientY - rect.top;

      let dx = tx - originX;
      let dy = ty - originY;
      let dist = Math.hypot(dx, dy);

      // Free Fire-style adaptive floating: if thumb drags far, base follows smoothly
      if (dist > FOLLOW_THRESHOLD) {
        const excess = dist - MAX_RADIUS;
        const next = clampOrigin(
          originX + (dx / dist) * excess,
          originY + (dy / dist) * excess,
          rect
        );
        originX = next.x;
        originY = next.y;
        joystickBaseEl.style.left = `${originX}px`;
        joystickBaseEl.style.top = `${originY}px`;
        dx = tx - originX;
        dy = ty - originY;
        dist = Math.hypot(dx, dy);
      }

      const clampedDist = Math.min(dist, MAX_RADIUS);
      const kx = dist > 0 ? (dx / dist) * clampedDist : 0;
      const ky = dist > 0 ? (dy / dist) * clampedDist : 0;
      joystickKnobEl.style.transform = `translate(calc(-50% + ${kx}px), calc(-50% + ${ky}px))`;

      if (dist < DEADZONE) {
        setDirections(false, false, false, false);
        return;
      }

      const deg = (Math.atan2(dy, dx) * 180) / Math.PI;
      // 4-way primary sectors with slight diagonal overlap for smooth Bomberman cornering
      const right = deg >= -56 && deg <= 56;
      const down = deg >= 34 && deg <= 146;
      const left = deg >= 124 || deg <= -124;
      const up = deg <= -34 && deg >= -146;
      setDirections(up, down, left, right);
    }

    joystickZoneEl.addEventListener(
      "touchstart",
      (e) => {
        if (activeTouchId !== null) return;
        const touch = e.changedTouches[0];
        if (!touch) return;
        e.preventDefault();
        e.stopPropagation();

        activeTouchId = touch.identifier;
        const rect = joystickZoneEl.getBoundingClientRect();
        const start = clampOrigin(touch.clientX - rect.left, touch.clientY - rect.top, rect);
        originX = start.x;
        originY = start.y;

        joystickBaseEl.style.left = `${originX}px`;
        joystickBaseEl.style.top = `${originY}px`;
        joystickBaseEl.classList.add("active");
        updateFromTouch(touch);
      },
      { passive: false }
    );

    joystickZoneEl.addEventListener(
      "touchmove",
      (e) => {
        if (activeTouchId === null) return;
        for (const touch of e.changedTouches) {
          if (touch.identifier === activeTouchId) {
            e.preventDefault();
            e.stopPropagation();
            updateFromTouch(touch);
            break;
          }
        }
      },
      { passive: false }
    );

    const handleTouchEnd = (e) => {
      if (activeTouchId === null) return;
      for (const touch of e.changedTouches) {
        if (touch.identifier === activeTouchId) {
          e.preventDefault();
          resetJoystick();
          break;
        }
      }
    };

    joystickZoneEl.addEventListener("touchend", handleTouchEnd, { passive: false });
    joystickZoneEl.addEventListener("touchcancel", handleTouchEnd, { passive: false });

    // Hide/passthrough joystick whenever an EmulatorJS menu (like Netplay) is open
    setInterval(() => {
      const emu = window.EJS_emulator;
      const menuOpen = Boolean(
        (emu && emu.frontend && typeof emu.frontend.isMenuOpen === "function" && emu.frontend.isMenuOpen()) ||
        (emu && emu.netplay && typeof emu.netplay.isMenuOpen === "function" && emu.netplay.isMenuOpen()) ||
        (emu && emu.netplayMenu && emu.netplayMenu.style && emu.netplayMenu.style.display !== "none")
      );
      if (menuOpen) {
        if (activeTouchId !== null) resetJoystick();
        joystickZoneEl.classList.add("passthrough");
      } else {
        joystickZoneEl.classList.remove("passthrough");
      }
    }, 250);
  }

  function openNetplayMenu() {
    const emu = window.EJS_emulator;
    if (!emu) {
      showStageToast("Espera un segundo a que cargue el juego...");
      return;
    }

    if (typeof emu.openNetplayMenu === "function") {
      emu.openNetplayMenu();
      return;
    }

    if (emu.netplay && typeof emu.netplay.openMenu === "function") {
      emu.netplay.openMenu();
      return;
    }

    const netplayButton =
      (emu.frontend &&
        emu.frontend.elements &&
        emu.frontend.elements.bottomBar &&
        emu.frontend.elements.bottomBar.netplay &&
        emu.frontend.elements.bottomBar.netplay[0]) ||
      (emu.elements &&
        emu.elements.bottomBar &&
        emu.elements.bottomBar.netplay &&
        emu.elements.bottomBar.netplay[0]);

    if (netplayButton) {
      netplayButton.click();
      return;
    }

    showStageToast("Netplay no está disponible aún. Verifica la URL del servidor.");
  }

  // --- Patch EmulatorJS Netplay for reliable Android/iOS video + automatic Socket.IO relay fallback ---
  function installNetplayVideoFix() {
    const timer = setInterval(() => {
      const emu = window.EJS_emulator;
      const np = emu && emu.netplay;
      if (!np || np.__sb5Patched) return;

      np.__sb5Patched = true;
      clearInterval(timer);

      const emulatorWrap = document.querySelector(".emulator-wrap") || stageEl;

      // Helper: crop only the actual 4:3 SNES viewport out of emuCanvas
      // (removes portrait bottom black space or landscape side pillars so guest gets full-size video!)
      function drawCroppedEmu(ctx, src, dstW, dstH) {
        const sw = src.width;
        const sh = src.height;
        if (!sw || !sh) return false;
        const nativeAspect = 4 / 3;
        const srcAspect = sw / sh;
        let sx = 0;
        let sy = 0;
        let cw = sw;
        let ch = sh;
        if (srcAspect > nativeAspect + 0.05) {
          ch = sh;
          cw = sh * nativeAspect;
          sx = (sw - cw) / 2;
        } else if (srcAspect < nativeAspect - 0.05) {
          cw = sw;
          ch = sw / nativeAspect;
          sy = 0;
        }
        ctx.imageSmoothingEnabled = false;
        ctx.drawImage(src, Math.round(sx), Math.round(sy), Math.max(1, Math.round(cw)), Math.max(1, Math.round(ch)), 0, 0, dstW, dstH);
        return true;
      }

      // Detect WebP encoding support for smaller/faster Relay frames
      const relayMime = (() => {
        try {
          const c = document.createElement("canvas");
          c.width = 2;
          c.height = 2;
          return c.toDataURL("image/webp").startsWith("data:image/webp") ? "image/webp" : "image/jpeg";
        } catch {
          return "image/jpeg";
        }
      })();

      // --- HOST: 2D Canvas WebRTC capture (512x384, 16-aligned) ---
      let hostCaptureRaf = null;
      let hostCaptureCanvas = null;

      // --- HOST: Socket.IO binary JPEG relay fallback (256x224 @ ~18fps) ---
      let hostRelayTimer = null;
      let hostRelayCanvas = null;
      let hostRelayCtx = null;
      let hostRelayEncoding = false;
      let hostRelayActive = false;
      let hostRelayLastRequest = 0;

      // --- GUEST: Fallback canvas + WebRTC vs Relay monitor ---
      let guestMonitorTimer = null;
      let guestDecodingFrame = false;
      let guestUsingRelay = false;
      let guestLastVideoTime = -1;
      let guestVideoStallTicks = 0;

      function stopHostCapture() {
        if (hostCaptureRaf) {
          cancelAnimationFrame(hostCaptureRaf);
          hostCaptureRaf = null;
        }
        if (hostCaptureCanvas && hostCaptureCanvas.parentNode) {
          hostCaptureCanvas.parentNode.removeChild(hostCaptureCanvas);
        }
        hostCaptureCanvas = null;
      }

      function stopHostRelay() {
        hostRelayActive = false;
        hostRelayEncoding = false;
        if (hostRelayTimer) {
          clearInterval(hostRelayTimer);
          hostRelayTimer = null;
        }
        hostRelayCanvas = null;
        hostRelayCtx = null;
      }

      function startHostRelay() {
        if (hostRelayActive || !np.owner || !np.socket || !np.socket.connected) return;
        hostRelayActive = true;
        hostRelayCanvas = document.createElement("canvas");
        hostRelayCanvas.width = 256;
        hostRelayCanvas.height = 224;
        hostRelayCtx = hostRelayCanvas.getContext("2d", { alpha: false });
        hostRelayCtx.imageSmoothingEnabled = false;

        hostRelayTimer = setInterval(() => {
          if (
            !hostRelayActive ||
            !np.emu.isNetplay ||
            !np.owner ||
            !np.socket ||
            !np.socket.connected ||
            Date.now() - hostRelayLastRequest > 7000
          ) {
            stopHostRelay();
            return;
          }
          if (hostRelayEncoding) return;

          const src =
            (np.emu.frontend && np.emu.frontend.canvas) ||
            np.emu.canvas ||
            document.querySelector("#game canvas");
          if (!src || src.width === 0 || src.height === 0) return;

          hostRelayEncoding = true;
          try {
            if (!drawCroppedEmu(hostRelayCtx, src, hostRelayCanvas.width, hostRelayCanvas.height)) {
              hostRelayEncoding = false;
              return;
            }
            hostRelayCanvas.toBlob(
              (blob) => {
                if (!blob || !hostRelayActive || !np.socket || !np.socket.connected) {
                  hostRelayEncoding = false;
                  return;
                }
                blob
                  .arrayBuffer()
                  .then((buf) => {
                    if (hostRelayActive && np.socket && np.socket.connected) {
                      // Use volatile emit so congested networks drop old frames instead of building lag
                      np.socket.volatile.emit("snapshot", { sb5Frame: buf, mime: relayMime });
                    }
                  })
                  .catch(() => {})
                  .finally(() => {
                    hostRelayEncoding = false;
                  });
              },
              relayMime,
              0.46
            );
          } catch {
            hostRelayEncoding = false;
          }
        }, 42); // ~24 fps ultra-light WebP SNES relay (~2.5-4 KB/frame)
      }

      function removeGuestVideo() {
        const existing = document.getElementById("guest-remote-video");
        if (existing) existing.remove();
      }

      function removeGuestFallbackCanvas() {
        const existing = document.getElementById("guest-fallback-canvas");
        if (existing) existing.remove();
      }

      function ensureGuestFallbackCanvas() {
        let canvas = document.getElementById("guest-fallback-canvas");
        if (!canvas) {
          canvas = document.createElement("canvas");
          canvas.id = "guest-fallback-canvas";
          canvas.width = 256;
          canvas.height = 224;
          const ctx = canvas.getContext("2d", { alpha: false });
          ctx.fillStyle = "#080c18";
          ctx.fillRect(0, 0, 256, 224);
          ctx.fillStyle = "#facc15";
          ctx.font = "bold 14px system-ui, sans-serif";
          ctx.textAlign = "center";
          ctx.textBaseline = "middle";
          ctx.fillText("Conectando video...", 128, 112);
          emulatorWrap.appendChild(canvas);
        }
        canvas.style.display = "block";
        return canvas;
      }

      function stopGuestMonitor() {
        if (guestMonitorTimer) {
          clearInterval(guestMonitorTimer);
          guestMonitorTimer = null;
        }
        guestUsingRelay = false;
        guestDecodingFrame = false;
        guestLastVideoTime = -1;
        guestVideoStallTicks = 0;
      }

      // Attach Socket.IO fallback handlers once per socket instance
      function attachSocketFallback(socket) {
        if (!socket || socket.__sb5FallbackBound) return;
        socket.__sb5FallbackBound = true;

        // HOST receives fallback guest inputs over Socket.IO when WebRTC DataChannel isn't open
        socket.on("input", (payload) => {
          if (!np.owner || !np.emu.isNetplay || !payload || !Array.isArray(payload.sb5Input)) return;
          const [player, index, value] = payload.sb5Input;
          const gm = np.emu.gameManager;
          if (gm && gm.functions && typeof gm.functions.simulateInput === "function") {
            gm.functions.simulateInput(player, index, value);
          }
        });

        // HOST receives relay requests from guests whose WebRTC video didn't decode
        socket.on("data-message", (d) => {
          if (!np.owner || !np.emu.isNetplay || !d || typeof d !== "object") return;
          if (d.sb5NeedRelay === true) {
            hostRelayLastRequest = Date.now();
            startHostRelay();
          }
        });

        // GUEST receives binary JPEG frames over Socket.IO when in Relay mode
        socket.on("snapshot", (payload) => {
          if (np.owner || !np.emu.isNetplay || !payload || !payload.sb5Frame) return;
          if (guestDecodingFrame) return;

          // If WebRTC video is actively playing & advancing, skip relay drawing
          const vid = document.getElementById("guest-remote-video");
          if (vid && vid.style.display !== "none" && vid.videoWidth > 0 && vid.readyState >= 2 && !guestUsingRelay) {
            return;
          }

          guestDecodingFrame = true;
          const canvas = ensureGuestFallbackCanvas();
          if (np.emu.netplayCanvas) np.emu.netplayCanvas.style.display = "none";
          if (vid) vid.style.display = "none";

          // Mark netplay healthy so EmulatorJS never auto-kicks guest
          np.webRtcReady = true;
          np._gotVideoEver = true;
          clearTimeout(np.connectionTimeout);

          if (!guestUsingRelay) {
            guestUsingRelay = true;
            setNetplayBadge("🟠 Relay", "relay");
          }

          const blob = new Blob([payload.sb5Frame], { type: payload.mime || "image/jpeg" });
          const ctx = canvas.getContext("2d", { alpha: false });

          if (typeof createImageBitmap === "function") {
            createImageBitmap(blob)
              .then((bmp) => {
                ctx.imageSmoothingEnabled = false;
                ctx.drawImage(bmp, 0, 0, canvas.width, canvas.height);
                bmp.close();
              })
              .catch(() => {})
              .finally(() => {
                guestDecodingFrame = false;
              });
          } else {
            const url = URL.createObjectURL(blob);
            const img = new Image();
            img.onload = () => {
              ctx.imageSmoothingEnabled = false;
              ctx.drawImage(img, 0, 0, canvas.width, canvas.height);
              URL.revokeObjectURL(url);
              guestDecodingFrame = false;
            };
            img.onerror = () => {
              URL.revokeObjectURL(url);
              guestDecodingFrame = false;
            };
            img.src = url;
          }
        });
      }

      // 1. HOST FIX: Capture through a clean attached 2D canvas (512x384, 16-aligned)
      np.initWebRTCStream = function () {
        if (this.localStream) return Promise.resolve();

        if (this.emu.Module && this.emu.Module.AL && this.emu.Module.AL.currentCtx && this.emu.Module.AL.currentCtx.audioCtx) {
          this.emu.Module.AL.currentCtx.audioCtx.resume().catch(() => {});
        }

        return new Promise((resolve) => {
          try {
            const emuCanvas =
              (this.emu.frontend && this.emu.frontend.canvas) ||
              this.emu.canvas ||
              document.querySelector("#game canvas");

            if (!emuCanvas) {
              resolve();
              return;
            }

            stopHostCapture();
            // Native 1:1 SNES resolution (256x224, 16-aligned) -> 4x faster encode/decode = much lower latency!
            hostCaptureCanvas = document.createElement("canvas");
            hostCaptureCanvas.width = 256;
            hostCaptureCanvas.height = 224;
            Object.assign(hostCaptureCanvas.style, {
              position: "fixed",
              left: "0",
              top: "0",
              width: "1px",
              height: "1px",
              opacity: "0.01",
              pointerEvents: "none",
              zIndex: "-1",
            });
            document.body.appendChild(hostCaptureCanvas);
            const ctx = hostCaptureCanvas.getContext("2d", { alpha: false });
            ctx.imageSmoothingEnabled = false;
            ctx.fillStyle = "#000";
            ctx.fillRect(0, 0, hostCaptureCanvas.width, hostCaptureCanvas.height);

            try {
              drawCroppedEmu(ctx, emuCanvas, hostCaptureCanvas.width, hostCaptureCanvas.height);
            } catch {}

            let lastDraw = 0;
            const FRAME_MS = 1000 / 60;
            const pumpFrame = (now) => {
              if (!this.captureRunning || !hostCaptureCanvas) return;
              if (now - lastDraw >= FRAME_MS) {
                try {
                  const src =
                    (this.emu.frontend && this.emu.frontend.canvas) ||
                    this.emu.canvas ||
                    emuCanvas;
                  if (src) {
                    drawCroppedEmu(ctx, src, hostCaptureCanvas.width, hostCaptureCanvas.height);
                  }
                } catch {}
                lastDraw = now;
              }
              hostCaptureRaf = requestAnimationFrame(pumpFrame);
            };

            const rawStream = hostCaptureCanvas.captureStream(60);
            if (!rawStream || rawStream.getVideoTracks().length === 0) {
              resolve();
              return;
            }

            try {
              rawStream.getVideoTracks()[0].contentHint = "motion";
            } catch {}

            const finalStream = new MediaStream();
            rawStream.getVideoTracks().forEach((t) => finalStream.addTrack(t));

            try {
              let audioAdded = false;
              if (typeof this._captureHostAudio === "function") {
                const directAudio = this._captureHostAudio();
                if (directAudio && directAudio.getAudioTracks().length > 0) {
                  directAudio.getAudioTracks().forEach((t) => finalStream.addTrack(t));
                  audioAdded = true;
                }
              }
              if (!audioAdded && typeof this.emu.collectScreenRecordingMediaTracks === "function") {
                const tmp = document.createElement("canvas");
                tmp.width = 2;
                tmp.height = 2;
                const fallbackStream = this.emu.collectScreenRecordingMediaTracks(tmp);
                if (fallbackStream) {
                  fallbackStream.getAudioTracks().forEach((t) => finalStream.addTrack(t));
                }
              }
            } catch {}

            this.localStream = finalStream;
            this.captureRunning = true;
            hostCaptureRaf = requestAnimationFrame(pumpFrame);
            resolve();
          } catch (err) {
            console.error("[SB5 HOST] initWebRTCStream patch error:", err);
            resolve();
          }
        });
      };

      // 2. CODEC & LOW-LATENCY FIX: Prefer VP8, set 60fps low-latency encoding, and disable redundant sync-control spam
      np._preferH264 = function (pc) {
        try {
          if (!window.RTCRtpSender || !RTCRtpSender.getCapabilities) return;
          const caps = RTCRtpSender.getCapabilities("video");
          if (!caps || !caps.codecs) return;
          const vp8 = caps.codecs.filter((c) => (c.mimeType || "").toLowerCase() === "video/vp8");
          if (!vp8.length) return;
          const trans = pc.getTransceivers().find((t) => t && t.sender && t.sender.track && t.sender.track.kind === "video");
          if (trans && trans.setCodecPreferences) {
            const rest = caps.codecs.filter((c) => (c.mimeType || "").toLowerCase() !== "video/vp8");
            trans.setCodecPreferences([...vp8, ...rest]);
          }
        } catch {}
      };

      // Avoid echoing every guest button press back over Socket.IO sync-control (cuts extra latency & bandwidth)
      np._initModulePostMainLoop = function () {
        if (this._origPostMainLoop) {
          try {
            this._origPostMainLoop();
          } catch {}
        }
      };

      // Tune WebRTC sender/receiver for minimum video latency (60fps, 0ms jitter buffer target)
      const origCreatePC = np.createPeerConnection.bind(np);
      np.createPeerConnection = function (peerId) {
        const pc = origCreatePC(peerId);
        if (!pc) return pc;

        const tuneLowLatency = () => {
          try {
            if (this.owner) {
              const sender = pc.getSenders().find((s) => s.track && s.track.kind === "video");
              if (sender) {
                const p = sender.getParameters();
                p.degradationPreference = "maintain-framerate";
                if (!p.encodings || !p.encodings.length) p.encodings = [{}];
                p.encodings[0].maxFramerate = 60;
                p.encodings[0].maxBitrate = 900000;
                p.encodings[0].priority = "high";
                p.encodings[0].networkPriority = "high";
                sender.setParameters(p).catch(() => {});
              }
            } else {
              pc.getReceivers().forEach((r) => {
                if (r.track && r.track.kind === "video") {
                  try { r.playoutDelayHint = 0; } catch {}
                  try { r.jitterBufferTarget = 0; } catch {}
                }
              });
            }
          } catch {}
        };

        pc.addEventListener("connectionstatechange", () => {
          if (pc.connectionState === "connected") tuneLowLatency();
        });
        pc.addEventListener("track", () => tuneLowLatency());

        return pc;
      };

      // 3. ROOM JOINED HOOK: Prevent 15s auto-kick + wire Socket.IO video & input fallback!
      const origRoomJoined = np.roomJoined.bind(np);
      np.roomJoined = function (isOwner, roomName, password, roomId) {
        const result = origRoomJoined(isOwner, roomName, password, roomId);
        attachSocketFallback(this.socket);

        if (isOwner) {
          setNetplayBadge("🟢 Host", "hd");
          return result;
        }

        // GUEST: cancel EmulatorJS's aggressive 15s auto-leave timeout so mobile users aren't kicked
        clearTimeout(this.connectionTimeout);
        this.connectionTimeout = null;
        setNetplayBadge("🟡 Conectando...", "wait");

        if (this.emu.netplayCanvas) {
          this.emu.netplayCanvas.style.display = "none";
        }
        ensureGuestFallbackCanvas();

        // Hybrid input forwarding: WebRTC DataChannel if open, otherwise Socket.IO "input" relay!
        if (this.emu.gameManager && this.emu.gameManager.functions) {
          this.emu.gameManager.functions.simulateInput = (player, index, value) => {
            const pidx = this.getUserIndex();
            const pcs = this.peerConnections || {};
            let sentViaDc = false;
            for (const key in pcs) {
              if (pcs[key] && pcs[key].dataChannel && pcs[key].dataChannel.readyState === "open") {
                try {
                  pcs[key].dataChannel.send(JSON.stringify({ player: pidx, index, value }));
                  sentViaDc = true;
                } catch {}
              }
            }
            if (!sentViaDc && this.socket && this.socket.connected) {
              this.socket.emit("input", { sb5Input: [pidx, index, value] });
            }
          };
        }

        // Monitor WebRTC video health; automatically activate Socket.IO Relay if WebRTC video doesn't play within 2s!
        stopGuestMonitor();
        const joinedAt = Date.now();
        guestMonitorTimer = setInterval(() => {
          if (!this.emu.isNetplay || this.owner) {
            stopGuestMonitor();
            return;
          }

          const vid = document.getElementById("guest-remote-video");
          const hasLiveWebRtc =
            vid &&
            vid.videoWidth > 0 &&
            vid.readyState >= 2 &&
            !vid.paused &&
            vid.currentTime > 0;

          if (hasLiveWebRtc) {
            if (vid.currentTime !== guestLastVideoTime) {
              guestLastVideoTime = vid.currentTime;
              guestVideoStallTicks = 0;

              // WebRTC is actively decoding live frames! Use WebRTC HD video & stop relay.
              vid.style.display = "block";
              const fb = document.getElementById("guest-fallback-canvas");
              if (fb) fb.style.display = "none";
              if (guestUsingRelay) {
                guestUsingRelay = false;
                if (this.socket && this.socket.connected) {
                  this.socket.emit("data-message", { sb5NeedRelay: false });
                }
              }
              setNetplayBadge("🟢 HD", "hd");
              return;
            } else {
              guestVideoStallTicks++;
            }
          }

          // After 3.5 seconds without live WebRTC video (or if WebRTC stalled >= 3s), request Socket.IO video relay
          const elapsed = Date.now() - joinedAt;
          if (elapsed >= 3500 || guestVideoStallTicks >= 3) {
            if (this.socket && this.socket.connected) {
              this.socket.emit("data-message", { sb5NeedRelay: true });
            }
          }
        }, 1000);

        return result;
      };

      // 4. GUEST FIX: Mount WebRTC <video> visibly in DOM (hidden until frames actually decode)
      const origDrawVideoToCanvas = np.drawVideoToCanvas.bind(np);
      np.drawVideoToCanvas = function () {
        const video = this.video;
        if (!video) return origDrawVideoToCanvas();

        removeGuestVideo();
        video.id = "guest-remote-video";
        video.muted = true;
        video.autoplay = true;
        video.playsInline = true;
        video.setAttribute("playsinline", "");
        video.setAttribute("webkit-playsinline", "");
        video.style.display = "none"; // Revealed once frames are actually decoded (fallback canvas shows until then)
        video.style.visibility = "visible";

        emulatorWrap.appendChild(video);

        if (this.emu.netplayCanvas) {
          this.emu.netplayCanvas.style.display = "none";
        }

        const ensurePlaying = () => {
          if (!video.srcObject) return;
          const p = video.play();
          if (p && typeof p.catch === "function") {
            p.catch(() => {});
          }
        };

        ensurePlaying();
        video.onloadedmetadata = ensurePlaying;
        video.onloadeddata = () => {
          ensurePlaying();
          if (video.videoWidth > 0) {
            video.style.display = "block";
            const fb = document.getElementById("guest-fallback-canvas");
            if (fb) fb.style.display = "none";
            setNetplayBadge("🟢 HD", "hd");
            showStageToast("Video conectado", 1500);
          }
        };

        const watchdog = setInterval(() => {
          if (!document.getElementById("guest-remote-video")) {
            clearInterval(watchdog);
            return;
          }
          if (video.paused && video.srcObject) {
            ensurePlaying();
          }
        }, 1000);

        const unlockPlay = () => {
          ensurePlaying();
          if (video.readyState >= 2 && !video.paused) {
            document.removeEventListener("touchstart", unlockPlay, true);
            document.removeEventListener("pointerdown", unlockPlay, true);
          }
        };
        document.addEventListener("touchstart", unlockPlay, true);
        document.addEventListener("pointerdown", unlockPlay, true);

        this.stopDrawLoop = () => {
          clearInterval(watchdog);
          document.removeEventListener("touchstart", unlockPlay, true);
          document.removeEventListener("pointerdown", unlockPlay, true);
          removeGuestVideo();
        };
      };

      // 5. Clean up everything on room leave
      const origLeaveRoom = np.leaveRoom.bind(np);
      np.leaveRoom = function () {
        stopHostCapture();
        stopHostRelay();
        stopGuestMonitor();
        removeGuestVideo();
        removeGuestFallbackCanvas();
        setNetplayBadge("");
        return origLeaveRoom();
      };
    }, 150);
  }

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
  async function launchGame(romName, arrayBuffer) {
    const blob = new Blob([arrayBuffer], { type: "application/octet-stream" });
    const blobUrl = URL.createObjectURL(blob);

    const netplayUrl = normalizeServerUrl(netplayUrlEl.value);
    const gameId = Number(gameIdEl.value) || DEFAULT_GAME_ID;

    let iceServers = [
      { urls: "stun:stun.l.google.com:19302" },
      { urls: "stun:stun1.l.google.com:19302" },
      { urls: "stun:stun.cloudflare.com:3478" },
    ];

    if (netplayUrl) {
      try {
        const res = await fetch(`${netplayUrl}/ice-config`, { mode: "cors" });
        if (res.ok) {
          const data = await res.json();
          if (Array.isArray(data.iceServers) && data.iceServers.length > 0) {
            iceServers = data.iceServers;
          }
        }
      } catch {
        // Fallback to default ICE servers
      }
    }

    lobbyEl.classList.add("hidden");
    stageEl.classList.remove("hidden");
    document.body.classList.add("in-game");
    initFloatingJoystick();

    // Prevent Google Password Manager breach popup on EmulatorJS room password inputs
    const pwObserver = new MutationObserver(() => {
      const pwInputs = document.querySelectorAll('#game input[type="password"]');
      pwInputs.forEach((inp) => {
        inp.type = "text";
        inp.setAttribute("autocomplete", "off");
        inp.setAttribute("autocorrect", "off");
        inp.setAttribute("autocapitalize", "off");
        inp.setAttribute("spellcheck", "false");
      });
    });
    pwObserver.observe(stageEl, { childList: true, subtree: true });

    // Prevent accidental Chrome pull-to-refresh while dragging down during gameplay
    stageEl.addEventListener(
      "touchmove",
      (e) => {
        const target = e.target;
        if (target && target.closest && target.closest(".ejs_popup_box, dialog, input, textarea, select")) {
          return;
        }
        e.preventDefault();
      },
      { passive: false }
    );

    // Configure EmulatorJS globals before loading loader.js
    window.EJS_player = "#game";
    window.EJS_core = "snes";
    window.EJS_gameName = romName;
    window.EJS_gameUrl = blobUrl;
    window.EJS_pathtodata = "https://cdn.emulatorjs.org/nightly/data/";
    window.EJS_color = "#f97316";
    window.EJS_language = "es-ES";
    window.EJS_startOnLoaded = true;
    window.EJS_multitap = true;
    window.EJS_gameID = gameId;

    if (netplayUrl) {
      window.EJS_netplayServer = netplayUrl;
      window.EJS_netplayICEServers = iceServers;
    }

    const script = document.createElement("script");
    script.src = "https://cdn.emulatorjs.org/nightly/data/loader.js";
    script.async = true;
    document.body.appendChild(script);
    installNetplayVideoFix();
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

  if (netplayBtn) {
    netplayBtn.addEventListener("click", () => {
      openNetplayMenu();
    });
  }

  if (helpBtn && helpDialogEl) {
    helpBtn.addEventListener("click", () => {
      if (typeof helpDialogEl.showModal === "function") {
        helpDialogEl.showModal();
      }
    });
  }

  if (closeHelpBtn && helpDialogEl) {
    closeHelpBtn.addEventListener("click", () => {
      helpDialogEl.close();
    });
  }

  if (helpDialogEl) {
    helpDialogEl.addEventListener("click", (e) => {
      if (e.target === helpDialogEl) helpDialogEl.close();
    });
  }

  if (openNetplayFromHelpBtn && helpDialogEl) {
    openNetplayFromHelpBtn.addEventListener("click", () => {
      helpDialogEl.close();
      openNetplayMenu();
    });
  }

  fullscreenBtn.addEventListener("click", () => {
    const el = document.documentElement;
    if (!document.fullscreenElement) {
      if (el.requestFullscreen) el.requestFullscreen().catch(() => {});
    } else if (document.exitFullscreen) {
      document.exitFullscreen().catch(() => {});
    }
  });

  // --- PWA Install & Service Worker ---
  if ("serviceWorker" in navigator) {
    navigator.serviceWorker.register("./sw.js").catch(() => {});
  }

  window.addEventListener("beforeinstallprompt", (e) => {
    e.preventDefault();
    deferredInstallPrompt = e;
    if (installAppBtn) {
      installAppBtn.classList.remove("hidden");
    }
  });

  if (installAppBtn) {
    installAppBtn.addEventListener("click", async () => {
      if (!deferredInstallPrompt) return;
      deferredInstallPrompt.prompt();
      const choice = await deferredInstallPrompt.userChoice.catch(() => null);
      if (choice && choice.outcome === "accepted") {
        installAppBtn.classList.add("hidden");
      }
      deferredInstallPrompt = null;
    });
  }

  window.addEventListener("appinstalled", () => {
    if (installAppBtn) installAppBtn.classList.add("hidden");
    deferredInstallPrompt = null;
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
