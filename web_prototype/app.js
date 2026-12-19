(() => {
  "use strict";

  const STORAGE_TOKEN = "air_remote_token_v1";
  const STORAGE_PREFS = "air_remote_prefs_v1";

  const defaultPrefs = {
    sensitivity: 1.2,
    dragDamping: 0.55,
    deadzone: 1.8,
    touchSensitivity: 1.6,
    invertX: false,
    invertY: false,
    useGammaYaw: false,
  };

  let prefs = loadPrefs();
  let ws = null;
  let seq = 0;
  let heartbeatTimer = null;
  let moveFlushTimer = null;
  let wakeLock = null;
  let currentView = "pair"; // pair | remote | draft
  let hostPaused = false;
  let hostName = "";

  // Gyro state
  let gyroEnabled = true;
  let gyroPaused = false;
  let gyroLastTs = null;
  let gyroListenerBound = false;
  let gyroBiasX = 0;
  let gyroBiasY = 0;
  let calibrating = false;
  let calSamples = [];

  // Sub-pixel move accumulators
  let pendingMoveX = 0;
  let pendingMoveY = 0;
  let remX = 0;
  let remY = 0;

  // Single-owner left-button state
  let leftOwner = null; // null | "screen_left" | "drag_lock"
  let leftPointerId = null;

  // Draft submission state
  let submitMode = "enter";
  let inflightRequestId = null;

  // DOM helpers
  const $ = (id) => document.getElementById(id);

  const statusDot = $("statusDot");
  const statusText = $("statusText");
  const btnSettings = $("btnSettings");
  const btnSwitchView = $("btnSwitchView");

  const pairView = $("pairView");
  const remoteView = $("remoteView");
  const draftView = $("draftView");

  const inputDeviceName = $("inputDeviceName");
  const inputPin = $("inputPin");
  const btnConnect = $("btnConnect");
  const pairError = $("pairError");

  const btnGyroToggle = $("btnGyroToggle");
  const btnRecenter = $("btnRecenter");
  const btnCalibrate = $("btnCalibrate");
  const touchpad = $("touchpad");
  const padStateLabel = $("padStateLabel");
  const scrollStrip = $("scrollStrip");
  const btnLeft = $("btnLeft");
  const leftBtnSub = $("leftBtnSub");
  const btnDragLock = $("btnDragLock");
  const btnRight = $("btnRight");

  const targetBanner = $("targetBanner");
  const targetWindowText = $("targetWindowText");
  const btnRefreshTarget = $("btnRefreshTarget");
  const draftText = $("draftText");
  const draftFeedback = $("draftFeedback");
  const btnClearDraft = $("btnClearDraft");
  const btnBackRemote = $("btnBackRemote");
  const btnConfirmSend = $("btnConfirmSend");

  const settingsModal = $("settingsModal");
  const btnCloseSettings = $("btnCloseSettings");
  const rngSensitivity = $("rngSensitivity");
  const rngDamping = $("rngDamping");
  const rngDeadzone = $("rngDeadzone");
  const rngTouchSens = $("rngTouchSens");
  const chkInvertX = $("chkInvertX");
  const chkInvertY = $("chkInvertY");
  const chkUseGammaYaw = $("chkUseGammaYaw");
  const gyroTelemetry = $("gyroTelemetry");
  const btnForgetToken = $("btnForgetToken");

  function loadPrefs() {
    try {
      const raw = localStorage.getItem(STORAGE_PREFS);
      if (raw) return { ...defaultPrefs, ...JSON.parse(raw) };
    } catch (_) {}
    return { ...defaultPrefs };
  }

  function savePrefs() {
    try {
      localStorage.setItem(STORAGE_PREFS, JSON.stringify(prefs));
    } catch (_) {}
  }

  function syncSettingsUI() {
    rngSensitivity.value = String(prefs.sensitivity);
    $("valSensitivity").textContent = `${prefs.sensitivity.toFixed(2)}x`;
    rngDamping.value = String(prefs.dragDamping);
    $("valDamping").textContent = `${prefs.dragDamping.toFixed(2)}x`;
    rngDeadzone.value = String(prefs.deadzone);
    $("valDeadzone").textContent = prefs.deadzone.toFixed(1);
    rngTouchSens.value = String(prefs.touchSensitivity);
    $("valTouchSens").textContent = `${prefs.touchSensitivity.toFixed(2)}x`;
    chkInvertX.checked = prefs.invertX;
    chkInvertY.checked = prefs.invertY;
    chkUseGammaYaw.checked = prefs.useGammaYaw;
  }

  function setStatus(state, text) {
    statusDot.className = "dot " + (state === "on" ? "dot-on" : state === "paused" ? "dot-paused" : "dot-off");
    statusText.textContent = text;
  }

  function showView(view) {
    currentView = view;
    pairView.classList.toggle("hidden", view !== "pair");
    remoteView.classList.toggle("hidden", view !== "remote");
    draftView.classList.toggle("hidden", view !== "draft");

    btnSwitchView.disabled = view === "pair";
    btnSwitchView.textContent = view === "draft" ? "返回遥控" : "语音草稿";

    if (view === "remote") {
      resetGyroAccumulators();
      requestWakeLock();
      updatePadVisuals();
    } else {
      forceReleaseLeft();
      resetGyroAccumulators();
      if (view === "draft") {
        hideDraftFeedback();
        sendJson({ type: "draft_begin" });
      }
    }
  }

  function nextSeq() {
    seq += 1;
    return seq;
  }

  function isConnected() {
    return ws && ws.readyState === WebSocket.OPEN;
  }

  function sendJson(obj) {
    if (!isConnected()) return false;
    try {
      ws.send(JSON.stringify({ ...obj, seq: nextSeq() }));
      return true;
    } catch (_) {
      return false;
    }
  }

  function wsUrl() {
    const proto = location.protocol === "https:" ? "wss:" : "ws:";
    return `${proto}//${location.host}/ws`;
  }

  function showPairError(msg) {
    pairError.textContent = msg;
    pairError.classList.remove("hidden");
  }

  function hidePairError() {
    pairError.classList.add("hidden");
  }

  function connect({ pin = null, token = null } = {}) {
    hidePairError();
    if (ws) {
      try { ws.close(); } catch (_) {}
      ws = null;
    }
    setStatus("off", "连接中...");
    const socket = new WebSocket(wsUrl());
    ws = socket;

    socket.onopen = () => {
      seq = 0;
      if (pin) {
        socket.send(JSON.stringify({
          type: "pair",
          pin: pin.trim(),
          deviceName: inputDeviceName.value.trim() || "Huawei P50 Pro",
        }));
      } else if (token) {
        socket.send(JSON.stringify({ type: "auth", token }));
      }
    };

    socket.onmessage = (ev) => {
      let msg;
      try { msg = JSON.parse(ev.data); } catch (_) { return; }
      handleServerMessage(msg);
    };

    socket.onclose = () => {
      stopTimers();
      leftOwner = null;
      leftPointerId = null;
      updatePadVisuals();
      if (inflightRequestId) {
        inflightRequestId = null;
        btnConfirmSend.disabled = false;
        showDraftFeedback("warn", "连接中断，发送结果未确认。请先查看电脑再决定是否重试（不会自动重发）。");
      }
      if (ws === socket) {
        ws = null;
        setStatus("off", "已断开");
        if (currentView !== "pair") {
          const savedToken = localStorage.getItem(STORAGE_TOKEN);
          if (savedToken) {
            setTimeout(() => {
              if (!ws && localStorage.getItem(STORAGE_TOKEN)) {
                connect({ token: localStorage.getItem(STORAGE_TOKEN) });
              }
            }, 1500);
          } else {
            showView("pair");
          }
        }
      }
    };

    socket.onerror = () => {
      if (currentView === "pair") {
        showPairError("连接电脑失败，请确认与电脑在同一 Wi-Fi 且服务已运行。");
      }
    };
  }

  function handleServerMessage(msg) {
    switch (msg.type) {
      case "auth_ok":
        if (msg.token) {
          localStorage.setItem(STORAGE_TOKEN, msg.token);
        }
        hostName = msg.hostName || "Windows PC";
        hostPaused = Boolean(msg.paused);
        setStatus(hostPaused ? "paused" : "on", hostPaused ? `${hostName} (已暂停)` : `已连 ${hostName}`);
        startTimers();
        initGyroPermissionAndBind();
        if (currentView === "pair") {
          showView("remote");
        }
        break;

      case "auth_error":
        if (msg.code === "INVALID_TOKEN") {
          localStorage.removeItem(STORAGE_TOKEN);
        }
        showView("pair");
        showPairError(msg.message || "配对或认证失败。");
        setStatus("off", "未连接");
        break;

      case "pong":
        hostPaused = Boolean(msg.paused);
        setStatus(hostPaused ? "paused" : "on", hostPaused ? `${hostName} (已暂停)` : `已连 ${hostName}`);
        break;

      case "draft_target":
        if (msg.isPassword) {
          targetBanner.classList.add("warn");
          targetWindowText.textContent = `密码框（禁止发送）- ${msg.display || ""}`;
        } else {
          targetBanner.classList.remove("warn");
          targetWindowText.textContent = msg.display || "未知窗口";
        }
        break;

      case "text_result":
        if (inflightRequestId && msg.requestId === inflightRequestId) {
          inflightRequestId = null;
          btnConfirmSend.disabled = false;
        }
        if (msg.status === "sent") {
          draftText.value = "";
          showDraftFeedback("ok", msg.message || "已发送，请查看电脑。");
          setTimeout(() => {
            if (currentView === "draft" && !draftText.value) {
              showView("remote");
            }
          }, 650);
        } else if (msg.status === "window_changed" || msg.status === "password_field") {
          showDraftFeedback("warn", msg.message || "目标窗口变化，已保留草稿。");
        } else {
          showDraftFeedback("err", msg.message || "发送未完成，请查看电脑。");
        }
        break;

      case "error":
        if (inflightRequestId) {
          inflightRequestId = null;
          btnConfirmSend.disabled = false;
        }
        if (currentView === "draft") {
          showDraftFeedback("warn", msg.message || "电脑端拒绝了操作。");
        }
        break;
    }
  }

  function startTimers() {
    stopTimers();
    heartbeatTimer = setInterval(() => {
      sendJson({ type: "ping", ts: Date.now() });
    }, 250);

    // 60Hz coalesced relative move emitter
    moveFlushTimer = setInterval(() => {
      if (!isConnected() || currentView !== "remote" || hostPaused) {
        pendingMoveX = 0;
        pendingMoveY = 0;
        return;
      }
      const totalX = pendingMoveX + remX;
      const totalY = pendingMoveY + remY;
      pendingMoveX = 0;
      pendingMoveY = 0;

      const dx = Math.trunc(totalX);
      const dy = Math.trunc(totalY);
      remX = totalX - dx;
      remY = totalY - dy;

      if (dx !== 0 || dy !== 0) {
        sendJson({ type: "move", dx, dy });
      }
    }, 16);
  }

  function stopTimers() {
    if (heartbeatTimer) { clearInterval(heartbeatTimer); heartbeatTimer = null; }
    if (moveFlushTimer) { clearInterval(moveFlushTimer); moveFlushTimer = null; }
  }

  // Wake Lock to prevent screen sleeping mid-control
  async function requestWakeLock() {
    if (!("wakeLock" in navigator) || wakeLock) return;
    try {
      wakeLock = await navigator.wakeLock.request("screen");
      wakeLock.addEventListener("release", () => { wakeLock = null; });
    } catch (_) {}
  }

  // Gyroscope air-mouse handler
  function resetGyroAccumulators() {
    gyroLastTs = null;
    pendingMoveX = 0;
    pendingMoveY = 0;
    remX = 0;
    remY = 0;
  }

  async function initGyroPermissionAndBind() {
    if (typeof DeviceMotionEvent !== "undefined" && typeof DeviceMotionEvent.requestPermission === "function") {
      try {
        await DeviceMotionEvent.requestPermission();
      } catch (_) {}
    }
    if (gyroListenerBound) return;
    gyroListenerBound = true;
    window.addEventListener("devicemotion", onDeviceMotion, { passive: true });
  }

  function onDeviceMotion(ev) {
    const rr = ev.rotationRate;
    if (!rr) return;
    const alpha = Number(rr.alpha) || 0;
    const beta = Number(rr.beta) || 0;
    const gamma = Number(rr.gamma) || 0;

    if (!settingsModal.classList.contains("hidden")) {
      gyroTelemetry.textContent = `α=${alpha.toFixed(1)} β=${beta.toFixed(1)} γ=${gamma.toFixed(1)} deg/s`;
    }

    const rawYaw = prefs.useGammaYaw ? gamma : alpha;
    const rawPitch = beta;

    if (calibrating) {
      calSamples.push([rawYaw, rawPitch]);
      return;
    }

    if (!gyroEnabled || gyroPaused || currentView !== "remote" || hostPaused || !isConnected()) {
      gyroLastTs = null;
      return;
    }

    const now = performance.now();
    if (gyroLastTs === null) {
      gyroLastTs = now;
      return;
    }
    const dt = Math.min((now - gyroLastTs) / 1000, 0.08);
    gyroLastTs = now;
    if (dt <= 0) return;

    let wx = -(rawYaw - gyroBiasX);
    let wy = -(rawPitch - gyroBiasY);
    if (prefs.invertX) wx = -wx;
    if (prefs.invertY) wy = -wy;

    const speed = Math.hypot(wx, wy);
    if (speed < prefs.deadzone) return;

    // Gentle non-linear curve: precise when slow, effortless sweep when fast
    const effectiveMag = speed - prefs.deadzone;
    const scale = (1 + Math.min(effectiveMag / 70, 1.4)) * (effectiveMag / speed);
    const dragFactor = leftOwner !== null ? prefs.dragDamping : 1.0;
    const pxPerDeg = 14.0 * prefs.sensitivity * dragFactor;

    pendingMoveX += wx * scale * dt * pxPerDeg;
    pendingMoveY += wy * scale * dt * pxPerDeg;
  }

  function startCalibration() {
    if (calibrating) return;
    calibrating = true;
    calSamples = [];
    btnCalibrate.textContent = "请放稳...";
    btnCalibrate.classList.add("paused");
    setTimeout(() => {
      calibrating = false;
      if (calSamples.length > 0) {
        let sx = 0, sy = 0;
        for (const [x, y] of calSamples) { sx += x; sy += y; }
        gyroBiasX = sx / calSamples.length;
        gyroBiasY = sy / calSamples.length;
      }
      resetGyroAccumulators();
      btnCalibrate.textContent = "已校准 ✓";
      btnCalibrate.classList.remove("paused");
      setTimeout(() => { btnCalibrate.textContent = "静止校准"; }, 1200);
    }, 600);
  }

  // Left button & drag-lock single-owner logic
  function pressLeft(owner) {
    if (leftOwner !== null) return false;
    leftOwner = owner;
    sendJson({ type: "btn", button: "left", action: "down" });
    updatePadVisuals();
    return true;
  }

  function releaseLeft(owner) {
    if (leftOwner !== owner) return;
    leftOwner = null;
    leftPointerId = null;
    sendJson({ type: "btn", button: "left", action: "up" });
    updatePadVisuals();
  }

  function forceReleaseLeft() {
    if (leftOwner !== null) {
      leftOwner = null;
      leftPointerId = null;
      sendJson({ type: "release_all" });
      updatePadVisuals();
    }
  }

  function updatePadVisuals() {
    btnLeft.classList.toggle("pressed", leftOwner === "screen_left");
    btnDragLock.classList.toggle("locked", leftOwner === "drag_lock");
    btnDragLock.textContent = leftOwner === "drag_lock" ? "松开拖拽" : "锁定拖拽";
    touchpad.classList.toggle("dragging", leftOwner !== null);

    if (leftOwner !== null) {
      padStateLabel.textContent = "拖拽中（已启用降速防抖）";
      leftBtnSub.textContent = "松手即放下目标";
    } else if (!gyroEnabled) {
      padStateLabel.textContent = "纯触控板模式 · 单指滑动控鼠";
      leftBtnSub.textContent = "按住期间自动降速防抖";
    } else if (gyroPaused) {
      padStateLabel.textContent = "体感已暂停 · 可回正手腕";
      leftBtnSub.textContent = "点“暂停/回正”恢复体感";
    } else {
      padStateLabel.textContent = "空鼠就绪 · 也可单指滑屏微调";
      leftBtnSub.textContent = "按住期间自动降速防抖";
    }
  }

  // Touchpad micro-adjustment & tap-to-click
  const activeTouchPointers = new Map();
  let tapStartTime = 0;
  let tapMoved = false;
  let maxPointersInGesture = 0;

  touchpad.addEventListener("pointerdown", (e) => {
    e.preventDefault();
    touchpad.setPointerCapture(e.pointerId);
    if (activeTouchPointers.size === 0) {
      tapStartTime = performance.now();
      tapMoved = false;
      maxPointersInGesture = 0;
    }
    activeTouchPointers.set(e.pointerId, { x: e.clientX, y: e.clientY });
    maxPointersInGesture = Math.max(maxPointersInGesture, activeTouchPointers.size);
  });

  touchpad.addEventListener("pointermove", (e) => {
    const prev = activeTouchPointers.get(e.pointerId);
    if (!prev) return;
    e.preventDefault();
    const dx = e.clientX - prev.x;
    const dy = e.clientY - prev.y;
    activeTouchPointers.set(e.pointerId, { x: e.clientX, y: e.clientY });

    if (Math.hypot(dx, dy) > 2.2) tapMoved = true;

    if (activeTouchPointers.size === 1) {
      pendingMoveX += dx * prefs.touchSensitivity;
      pendingMoveY += dy * prefs.touchSensitivity;
    } else if (activeTouchPointers.size === 2) {
      // Two-finger vertical scroll on touchpad
      const scrollDelta = Math.round(dy * 5.0);
      if (Math.abs(scrollDelta) >= 8) {
        sendJson({ type: "scroll", delta: scrollDelta });
      }
    }
  });

  function onTouchpadEnd(e) {
    if (!activeTouchPointers.has(e.pointerId)) return;
    activeTouchPointers.delete(e.pointerId);
    if (activeTouchPointers.size === 0) {
      const elapsed = performance.now() - tapStartTime;
      if (!tapMoved && elapsed < 240 && leftOwner === null) {
        if (maxPointersInGesture === 1) {
          sendJson({ type: "btn", button: "left", action: "down" });
          sendJson({ type: "btn", button: "left", action: "up" });
        } else if (maxPointersInGesture === 2) {
          sendJson({ type: "btn", button: "right", action: "down" });
          sendJson({ type: "btn", button: "right", action: "up" });
        }
      }
    }
  }
  touchpad.addEventListener("pointerup", onTouchpadEnd);
  touchpad.addEventListener("pointercancel", onTouchpadEnd);

  // Dedicated right-side scroll strip
  let scrollPtrId = null;
  let scrollLastY = 0;
  let scrollAcc = 0;

  scrollStrip.addEventListener("pointerdown", (e) => {
    e.preventDefault();
    scrollPtrId = e.pointerId;
    scrollLastY = e.clientY;
    scrollAcc = 0;
    scrollStrip.setPointerCapture(e.pointerId);
    scrollStrip.classList.add("active");
  });

  scrollStrip.addEventListener("pointermove", (e) => {
    if (e.pointerId !== scrollPtrId) return;
    e.preventDefault();
    const dy = e.clientY - scrollLastY;
    scrollLastY = e.clientY;
    // Drag finger down -> scroll page up (natural touch), drag up -> scroll down
    scrollAcc += dy * 6.5;
    const step = Math.trunc(scrollAcc);
    if (Math.abs(step) >= 24) {
      scrollAcc -= step;
      sendJson({ type: "scroll", delta: step });
    }
  });

  function onScrollEnd(e) {
    if (e.pointerId !== scrollPtrId) return;
    scrollPtrId = null;
    scrollStrip.classList.remove("active");
  }
  scrollStrip.addEventListener("pointerup", onScrollEnd);
  scrollStrip.addEventListener("pointercancel", onScrollEnd);

  // Left / Right / DragLock button events
  btnLeft.addEventListener("pointerdown", (e) => {
    e.preventDefault();
    if (leftOwner === "drag_lock") {
      // Tapping Left while drag-locked releases the lock
      releaseLeft("drag_lock");
      return;
    }
    btnLeft.setPointerCapture(e.pointerId);
    leftPointerId = e.pointerId;
    pressLeft("screen_left");
  });

  function onLeftEnd(e) {
    if (e.pointerId !== leftPointerId) return;
    releaseLeft("screen_left");
  }
  btnLeft.addEventListener("pointerup", onLeftEnd);
  btnLeft.addEventListener("pointercancel", onLeftEnd);

  btnDragLock.addEventListener("click", () => {
    if (leftOwner === "drag_lock") {
      releaseLeft("drag_lock");
    } else if (leftOwner === null) {
      pressLeft("drag_lock");
    }
  });

  btnRight.addEventListener("pointerdown", (e) => {
    e.preventDefault();
    btnRight.classList.add("pressed");
    sendJson({ type: "btn", button: "right", action: "down" });
  });
  function onRightEnd() {
    if (!btnRight.classList.contains("pressed")) return;
    btnRight.classList.remove("pressed");
    sendJson({ type: "btn", button: "right", action: "up" });
  }
  btnRight.addEventListener("pointerup", onRightEnd);
  btnRight.addEventListener("pointercancel", onRightEnd);

  // Top & Gyro controls
  btnGyroToggle.addEventListener("click", () => {
    gyroEnabled = !gyroEnabled;
    resetGyroAccumulators();
    btnGyroToggle.textContent = gyroEnabled ? "体感空鼠：开" : "体感空鼠：关";
    btnGyroToggle.classList.toggle("active", gyroEnabled);
    updatePadVisuals();
  });

  btnRecenter.addEventListener("click", () => {
    gyroPaused = !gyroPaused;
    resetGyroAccumulators();
    btnRecenter.textContent = gyroPaused ? "恢复体感" : "暂停 / 回正";
    btnRecenter.classList.toggle("paused", gyroPaused);
    updatePadVisuals();
  });

  btnCalibrate.addEventListener("click", startCalibration);

  btnSwitchView.addEventListener("click", () => {
    if (currentView === "draft") {
      sendJson({ type: "draft_cancel" });
      showView("remote");
    } else if (currentView === "remote") {
      showView("draft");
    }
  });

  // Draft view controls
  function showDraftFeedback(kind, message) {
    draftFeedback.textContent = message;
    draftFeedback.className = "feedback-banner " + (
      kind === "ok" ? "feedback-ok" : kind === "warn" ? "feedback-warn" : "feedback-err"
    );
  }
  function hideDraftFeedback() {
    draftFeedback.classList.add("hidden");
  }

  document.querySelectorAll(".mode-pill").forEach((pill) => {
    pill.addEventListener("click", () => {
      submitMode = pill.dataset.mode || "enter";
      document.querySelectorAll(".mode-pill").forEach((p) => p.classList.toggle("active", p === pill));
    });
  });

  btnRefreshTarget.addEventListener("click", () => {
    targetWindowText.textContent = "刷新中...";
    sendJson({ type: "draft_begin" });
  });

  btnClearDraft.addEventListener("click", () => {
    draftText.value = "";
    hideDraftFeedback();
  });

  btnBackRemote.addEventListener("click", () => {
    sendJson({ type: "draft_cancel" });
    showView("remote");
  });

  btnConfirmSend.addEventListener("click", () => {
    if (inflightRequestId) return;
    const text = draftText.value;
    if (!text.trim()) {
      showDraftFeedback("warn", "草稿为空，请先语音听写或输入文字。");
      return;
    }
    if (!isConnected()) {
      showDraftFeedback("err", "当前未连接电脑，草稿已保留。");
      return;
    }
    const reqId = `req_${Date.now()}_${Math.random().toString(36).slice(2, 8)}`;
    inflightRequestId = reqId;
    btnConfirmSend.disabled = true;
    hideDraftFeedback();
    sendJson({
      type: "text_submit",
      requestId: reqId,
      text,
      submitMode,
    });
  });

  // Pairing button
  btnConnect.addEventListener("click", () => {
    const pin = inputPin.value.trim();
    if (!/^\d{4}$/.test(pin)) {
      showPairError("请输入 4 位数字配对码。");
      return;
    }
    initGyroPermissionAndBind();
    connect({ pin });
  });

  inputPin.addEventListener("keydown", (e) => {
    if (e.key === "Enter") btnConnect.click();
  });

  // Settings modal
  btnSettings.addEventListener("click", () => {
    syncSettingsUI();
    settingsModal.classList.remove("hidden");
  });
  btnCloseSettings.addEventListener("click", () => {
    settingsModal.classList.add("hidden");
  });

  rngSensitivity.addEventListener("input", () => {
    prefs.sensitivity = Number(rngSensitivity.value);
    $("valSensitivity").textContent = `${prefs.sensitivity.toFixed(2)}x`;
    savePrefs();
  });
  rngDamping.addEventListener("input", () => {
    prefs.dragDamping = Number(rngDamping.value);
    $("valDamping").textContent = `${prefs.dragDamping.toFixed(2)}x`;
    savePrefs();
  });
  rngDeadzone.addEventListener("input", () => {
    prefs.deadzone = Number(rngDeadzone.value);
    $("valDeadzone").textContent = prefs.deadzone.toFixed(1);
    savePrefs();
  });
  rngTouchSens.addEventListener("input", () => {
    prefs.touchSensitivity = Number(rngTouchSens.value);
    $("valTouchSens").textContent = `${prefs.touchSensitivity.toFixed(2)}x`;
    savePrefs();
  });
  chkInvertX.addEventListener("change", () => { prefs.invertX = chkInvertX.checked; savePrefs(); });
  chkInvertY.addEventListener("change", () => { prefs.invertY = chkInvertY.checked; savePrefs(); });
  chkUseGammaYaw.addEventListener("change", () => { prefs.useGammaYaw = chkUseGammaYaw.checked; savePrefs(); });

  btnForgetToken.addEventListener("click", () => {
    localStorage.removeItem(STORAGE_TOKEN);
    settingsModal.classList.add("hidden");
    if (ws) { try { ws.close(); } catch (_) {} ws = null; }
    showView("pair");
    setStatus("off", "已清除配对");
  });

  // Lifecycle safety: always release mouse buttons if phone goes background / sleeps
  document.addEventListener("visibilitychange", () => {
    if (document.hidden) {
      forceReleaseLeft();
      resetGyroAccumulators();
    } else if (currentView === "remote") {
      requestWakeLock();
    }
  });
  window.addEventListener("pagehide", () => {
    forceReleaseLeft();
  });

  // Bootstrap
  syncSettingsUI();
  const savedToken = localStorage.getItem(STORAGE_TOKEN);
  if (savedToken) {
    connect({ token: savedToken });
  } else {
    showView("pair");
  }
})();
