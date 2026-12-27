package com.airremote.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.airremote.BuildConfig
import com.airremote.R
import com.airremote.data.PrefsStore
import com.airremote.input.DraftSessionManager
import com.airremote.input.DragAction
import com.airremote.input.DragOwner
import com.airremote.input.DragStateMachine
import com.airremote.input.SubmitResultAction
import com.airremote.input.TargetLockStatus
import com.airremote.model.AirMousePrefs
import com.airremote.model.DiscoveredHost
import com.airremote.model.DraftTarget
import com.airremote.model.HostCapabilities
import com.airremote.model.HotkeyAction
import com.airremote.model.ProtocolConstants
import com.airremote.model.SavedHost
import com.airremote.model.SubmitMode
import com.airremote.net.LanDiscovery
import com.airremote.net.ProbedHostIdentity
import com.airremote.net.RemoteClient
import com.airremote.net.RemoteClientListener
import com.airremote.net.TlsPinning
import com.airremote.net.UpdateChecker
import com.airremote.sensor.AndroidGyroController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

class MainActivity : AppCompatActivity(), RemoteClientListener {

    private enum class ViewMode { PAIR, REMOTE, DRAFT }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefsStore: PrefsStore
    private lateinit var mousePrefs: AirMousePrefs
    private lateinit var remoteClient: RemoteClient
    private lateinit var gyroController: AndroidGyroController
    private val dragMachine = DragStateMachine()
    private val draftManager = DraftSessionManager()

    private var currentView = ViewMode.PAIR
    private var settingsDialogOpen = false
    private var fingerprintDialogOpen = false
    private var hostPaused = false
    private var connectedHostName = ""
    private var connectedServerVersion = ""
    private var hostCapabilities: Set<String> = emptySet()
    private var lastRttMs: Long = -1L
    private var activePairIp = ""
    private var activePairPort = 27183
    private var submitMode = SubmitMode.ENTER
    private var scanJob: Job? = null
    private var probeJob: Job? = null
    private var submitTimeoutJob: Job? = null
    private var clipboardPullTimeoutJob: Job? = null
    private var pendingClipboardPullId: String? = null
    private var autoHealSavedHost: SavedHost? = null
    private var suppressingDraftWatch = false

    // Top bar
    private lateinit var statusDot: View
    private lateinit var tvStatus: TextView
    private lateinit var btnSettings: TextView
    private lateinit var btnSwitchMode: TextView

    // Containers
    private lateinit var pairContainer: View
    private lateinit var remoteContainer: View
    private lateinit var draftContainer: View

    // Pair views
    private lateinit var savedHostCard: View
    private lateinit var tvSavedHostTitle: TextView
    private lateinit var tvSavedHostSub: TextView
    private lateinit var btnReconnectSaved: TextView
    private lateinit var btnForgetSaved: TextView
    private lateinit var pendingApprovalCard: View
    private lateinit var tvPendingHost: TextView
    private lateinit var tvVerifyCode: TextView
    private lateinit var btnSwitchToPin: TextView
    private lateinit var btnCancelPair: TextView
    private lateinit var btnScanNow: TextView
    private lateinit var tvScanHint: TextView
    private lateinit var hostListContainer: LinearLayout
    private lateinit var tvPairError: TextView
    private lateinit var etManualIp: EditText
    private lateinit var etBackupPin: EditText
    private lateinit var btnManualConnect: TextView

    // Remote views
    private lateinit var btnGyroToggle: TextView
    private lateinit var btnRecenter: TextView
    private lateinit var btnCalibrate: TextView
    private lateinit var hotkeyBarContainer: View
    private lateinit var hotkeyBar: LinearLayout
    private lateinit var touchpadView: TouchpadView
    private lateinit var tvPadState: TextView
    private lateinit var scrollStripView: ScrollStripView
    private lateinit var thumbKeyDeck: View
    private lateinit var btnKeyTab: View
    private lateinit var btnKeyEnter: View
    private lateinit var btnScreenLeft: View
    private lateinit var tvLeftSub: TextView
    private lateinit var btnDragLock: TextView
    private lateinit var btnScreenRight: TextView

    // Draft views
    private lateinit var targetBanner: View
    private lateinit var tvTargetWindow: TextView
    private lateinit var btnRefreshTarget: TextView
    private lateinit var btnPullClipboard: TextView
    private lateinit var etDraft: EditText
    private lateinit var btnModeEnter: TextView
    private lateinit var btnModeCtrlEnter: TextView
    private lateinit var btnModePasteOnly: TextView
    private lateinit var tvDraftFeedback: TextView
    private lateinit var btnClearDraft: TextView
    private lateinit var btnBackRemote: TextView
    private lateinit var btnConfirmSend: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefsStore = PrefsStore(this)
        mousePrefs = prefsStore.loadMousePrefs()
        submitMode = prefsStore.loadSubmitMode()
        remoteClient = RemoteClient(this)
        gyroController = AndroidGyroController(
            context = this,
            prefsProvider = { mousePrefs },
            isDraggingProvider = { dragMachine.isDragging },
            onMoveDelta = { dx, dy ->
                if (currentView == ViewMode.REMOTE && !hostPaused) {
                    remoteClient.queueMove(dx, dy)
                }
            },
        )

        bindViews()
        setupListeners()
        buildHotkeyBar()
        setSubmitMode(submitMode, persist = false)
        refreshSavedHostCard()

        val saved = prefsStore.loadSavedHost()
        if (prefsStore.consumeLegacyCredentialsClearedNotice()) {
            showPairError(
                "已升级至 v1.1.1 强制加密传输（WSS / 协议 v${ProtocolConstants.PROTOCOL_VERSION}），旧版配对凭据已失效。请同步升级电脑端至 v1.1.1，并在核对证书指纹后重新配对。"
            )
        }
        if (saved != null) {
            autoHealSavedHost = saved
            setStatus(StatusTone.OFF, "正在加密重连 ${saved.name}...")
            remoteClient.connectWithToken(
                ip = saved.lastIp,
                port = saved.wsPort,
                token = saved.token,
                pinnedCaCertPem = saved.certPem,
                expectedFingerprintSha256 = saved.certFingerprint,
            )
        }
        startLanScan()
    }

    private fun bindViews() {
        statusDot = findViewById(R.id.statusDot)
        tvStatus = findViewById(R.id.tvStatus)
        btnSettings = findViewById(R.id.btnSettings)
        btnSwitchMode = findViewById(R.id.btnSwitchMode)

        pairContainer = findViewById(R.id.pairContainer)
        remoteContainer = findViewById(R.id.remoteContainer)
        draftContainer = findViewById(R.id.draftContainer)

        savedHostCard = findViewById(R.id.savedHostCard)
        tvSavedHostTitle = findViewById(R.id.tvSavedHostTitle)
        tvSavedHostSub = findViewById(R.id.tvSavedHostSub)
        btnReconnectSaved = findViewById(R.id.btnReconnectSaved)
        btnForgetSaved = findViewById(R.id.btnForgetSaved)
        pendingApprovalCard = findViewById(R.id.pendingApprovalCard)
        tvPendingHost = findViewById(R.id.tvPendingHost)
        tvVerifyCode = findViewById(R.id.tvVerifyCode)
        btnSwitchToPin = findViewById(R.id.btnSwitchToPin)
        btnCancelPair = findViewById(R.id.btnCancelPair)
        btnScanNow = findViewById(R.id.btnScanNow)
        tvScanHint = findViewById(R.id.tvScanHint)
        hostListContainer = findViewById(R.id.hostListContainer)
        tvPairError = findViewById(R.id.tvPairError)
        etManualIp = findViewById(R.id.etManualIp)
        etBackupPin = findViewById(R.id.etBackupPin)
        btnManualConnect = findViewById(R.id.btnManualConnect)

        btnGyroToggle = findViewById(R.id.btnGyroToggle)
        btnRecenter = findViewById(R.id.btnRecenter)
        btnCalibrate = findViewById(R.id.btnCalibrate)
        hotkeyBarContainer = findViewById(R.id.hotkeyBarContainer)
        hotkeyBar = findViewById(R.id.hotkeyBar)
        touchpadView = findViewById(R.id.touchpadView)
        tvPadState = findViewById(R.id.tvPadState)
        scrollStripView = findViewById(R.id.scrollStripView)
        thumbKeyDeck = findViewById(R.id.thumbKeyDeck)
        btnKeyTab = findViewById(R.id.btnKeyTab)
        btnKeyEnter = findViewById(R.id.btnKeyEnter)
        btnScreenLeft = findViewById(R.id.btnScreenLeft)
        tvLeftSub = findViewById(R.id.tvLeftSub)
        btnDragLock = findViewById(R.id.btnDragLock)
        btnScreenRight = findViewById(R.id.btnScreenRight)

        targetBanner = findViewById(R.id.targetBanner)
        tvTargetWindow = findViewById(R.id.tvTargetWindow)
        btnRefreshTarget = findViewById(R.id.btnRefreshTarget)
        btnPullClipboard = findViewById(R.id.btnPullClipboard)
        etDraft = findViewById(R.id.etDraft)
        btnModeEnter = findViewById(R.id.btnModeEnter)
        btnModeCtrlEnter = findViewById(R.id.btnModeCtrlEnter)
        btnModePasteOnly = findViewById(R.id.btnModePasteOnly)
        tvDraftFeedback = findViewById(R.id.tvDraftFeedback)
        btnClearDraft = findViewById(R.id.btnClearDraft)
        btnBackRemote = findViewById(R.id.btnBackRemote)
        btnConfirmSend = findViewById(R.id.btnConfirmSend)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupListeners() {
        btnSettings.setOnClickListener { openSettingsDialog() }

        btnSwitchMode.setOnClickListener {
            if (currentView == ViewMode.DRAFT) {
                cancelDraftAndReturnToRemote()
            } else if (currentView == ViewMode.REMOTE) {
                switchToView(ViewMode.DRAFT)
            }
        }

        btnScanNow.setOnClickListener { startLanScan() }

        btnReconnectSaved.setOnClickListener {
            val saved = prefsStore.loadSavedHost() ?: return@setOnClickListener
            hidePairError()
            autoHealSavedHost = saved
            setStatus(StatusTone.OFF, "正在加密重连 ${saved.name}...")
            remoteClient.connectWithToken(
                ip = saved.lastIp,
                port = saved.wsPort,
                token = saved.token,
                pinnedCaCertPem = saved.certPem,
                expectedFingerprintSha256 = saved.certFingerprint,
            )
            startLanScan()
        }

        btnForgetSaved.setOnClickListener {
            prefsStore.clearSavedHost()
            autoHealSavedHost = null
            remoteClient.disconnect()
            refreshSavedHostCard()
            startLanScan()
        }

        btnCancelPair.setOnClickListener {
            probeJob?.cancel()
            remoteClient.disconnect()
            pendingApprovalCard.visibility = View.GONE
            setStatus(StatusTone.OFF, "已取消配对")
        }

        btnSwitchToPin.setOnClickListener {
            probeJob?.cancel()
            remoteClient.disconnect()
            pendingApprovalCard.visibility = View.GONE
            etManualIp.setText(activePairIp)
            etBackupPin.requestFocus()
            showPairError("已填入电脑 IP，请输入电脑窗口的 4 位配对码后点“连接此电脑”（仍需核对证书指纹）。")
        }

        btnManualConnect.setOnClickListener {
            val ip = etManualIp.text.toString().trim()
            if (ip.isEmpty()) {
                showPairError("请先填写电脑的局域网 IP 地址。")
                return@setOnClickListener
            }
            hidePairError()
            val pin = etBackupPin.text.toString().trim()
            if (pin.isNotEmpty() && pin.length != 4) {
                showPairError("配对码为 4 位数字（或留空直接发电脑弹窗确认）。")
                return@setOnClickListener
            }
            activePairIp = ip
            activePairPort = 27183
            startVerifiedPairingFlow(
                ip = ip,
                port = 27183,
                displayName = ip,
                pin = pin.ifEmpty { null },
            )
        }

        // Touchpad & Scroll strip
        touchpadView.sensitivityProvider = { mousePrefs.touchSensitivity }
        touchpadView.onMove = { dx, dy ->
            if (!hostPaused) remoteClient.queueMove(dx, dy)
        }
        touchpadView.onScroll = { delta ->
            if (!hostPaused) remoteClient.sendScroll(delta)
        }
        touchpadView.onLeftTap = {
            if (!hostPaused && !dragMachine.isDragging) {
                remoteClient.sendButton("left", true)
                remoteClient.sendButton("left", false)
            }
        }
        touchpadView.onRightTap = {
            if (!hostPaused && !dragMachine.isRightPressed) {
                remoteClient.sendButton("right", true)
                remoteClient.sendButton("right", false)
            }
        }
        scrollStripView.onScroll = { delta ->
            if (!hostPaused) remoteClient.sendScroll(delta)
        }

        // Gyro toolbar
        btnGyroToggle.setOnClickListener {
            if (!gyroController.hasGyroscope) return@setOnClickListener
            mousePrefs = mousePrefs.copy(gyroEnabled = !mousePrefs.gyroEnabled)
            prefsStore.saveMousePrefs(mousePrefs)
            gyroController.processor.resetMotionState()
            updateRemoteVisuals()
        }

        btnRecenter.setOnClickListener {
            gyroController.processor.paused = !gyroController.processor.paused
            updateRemoteVisuals()
        }

        btnCalibrate.setOnClickListener {
            if (!gyroController.hasGyroscope) return@setOnClickListener
            gyroController.processor.startCalibration()
            btnCalibrate.text = "请放稳..."
            uiScope.launch {
                delay(550)
                gyroController.processor.finishCalibration()
                btnCalibrate.text = "已校准 ✓"
                delay(1100)
                btnCalibrate.text = "静止校准"
            }
        }

        // Bottom thumb key row: Tab (long-press Shift+Tab) & Enter
        btnKeyTab.setOnClickListener { v ->
            if (!remoteClient.isConnected || hostPaused || dragMachine.isDragging) return@setOnClickListener
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            remoteClient.sendHotkey(HotkeyAction.TAB)
        }
        btnKeyTab.setOnLongClickListener { v ->
            if (!remoteClient.isConnected || hostPaused || dragMachine.isDragging) return@setOnLongClickListener true
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            remoteClient.sendHotkey(HotkeyAction.SHIFT_TAB)
            tvPadState.text = "已发送 Shift+Tab（反向切换）"
            uiScope.launch {
                delay(900)
                if (currentView == ViewMode.REMOTE) updateRemoteVisuals()
            }
            true
        }
        btnKeyEnter.setOnClickListener { v ->
            if (!remoteClient.isConnected || hostPaused || dragMachine.isDragging) return@setOnClickListener
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            remoteClient.sendHotkey(HotkeyAction.ENTER)
        }

        // Bottom thumb deck buttons
        btnScreenLeft.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!hostPaused) applyDragAction(dragMachine.onScreenLeftDown())
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    applyDragAction(dragMachine.onScreenLeftUp())
                    true
                }
                else -> true
            }
        }

        btnDragLock.setOnClickListener {
            if (!hostPaused || dragMachine.owner == DragOwner.DRAG_LOCK) {
                applyDragAction(dragMachine.onDragLockToggle())
            }
        }

        btnScreenRight.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!hostPaused) {
                        v.isPressed = true
                        applyDragAction(dragMachine.onScreenRightDown())
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    applyDragAction(dragMachine.onScreenRightUp())
                    true
                }
                else -> true
            }
        }

        // Draft screen controls
        etDraft.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!suppressingDraftWatch) {
                    draftManager.onDraftTextChanged()
                }
            }
        })

        btnRefreshTarget.setOnClickListener {
            if (draftManager.inflight != null) {
                showDraftFeedback("当前有发送请求等待回执，请稍候再刷新目标。", isError = false)
                return@setOnClickListener
            }
            requestDraftTargetLock()
        }

        btnPullClipboard.setOnClickListener {
            if (!remoteClient.isConnected) {
                showDraftFeedback("当前未连接电脑，无法拉取剪贴板。", isError = true)
                return@setOnClickListener
            }
            if (hostPaused) {
                showDraftFeedback("电脑端已暂停遥控，恢复后再拉取剪贴板。", isError = true)
                return@setOnClickListener
            }
            if (pendingClipboardPullId != null) return@setOnClickListener
            val reqId = "clip_${UUID.randomUUID().toString().take(10)}"
            pendingClipboardPullId = reqId
            btnPullClipboard.isEnabled = false
            btnPullClipboard.text = "拉取中..."
            val sent = remoteClient.requestClipboardPull(reqId)
            if (!sent) {
                resetClipboardPullUi()
                showDraftFeedback("拉取剪贴板请求发送失败，请重试。", isError = true)
                return@setOnClickListener
            }
            clipboardPullTimeoutJob?.cancel()
            clipboardPullTimeoutJob = uiScope.launch {
                delay(4_000L)
                if (pendingClipboardPullId == reqId) {
                    resetClipboardPullUi()
                    showDraftFeedback("拉取电脑剪贴板超时，请重试。", isError = true)
                }
            }
        }

        btnModeEnter.setOnClickListener { setSubmitMode(SubmitMode.ENTER) }
        btnModeCtrlEnter.setOnClickListener { setSubmitMode(SubmitMode.CTRL_ENTER) }
        btnModePasteOnly.setOnClickListener { setSubmitMode(SubmitMode.PASTE_ONLY) }

        btnClearDraft.setOnClickListener {
            etDraft.setText("")
            tvDraftFeedback.visibility = View.GONE
        }

        btnBackRemote.setOnClickListener {
            cancelDraftAndReturnToRemote()
        }

        btnConfirmSend.setOnClickListener {
            if (draftManager.inflight != null) return@setOnClickListener
            if (!remoteClient.isConnected) {
                showDraftFeedback("当前未连接电脑，草稿已保留。", isError = true)
                updateDraftControls()
                return@setOnClickListener
            }
            if (!draftManager.canSubmit(remoteClient.isConnected, hostPaused)) {
                val reason = draftManager.lockState.reason.ifBlank { "请先等待或刷新锁定有效目标窗口后再发送。" }
                showDraftFeedback(reason, isError = true)
                updateDraftControls()
                return@setOnClickListener
            }

            // Commit any active IME composition before reading text
            etDraft.clearComposingText()
            val text = etDraft.text?.toString() ?: ""
            if (text.isBlank()) {
                showDraftFeedback("草稿为空，请先语音听写或输入内容。", isError = false)
                return@setOnClickListener
            }

            val reqId = "req_${UUID.randomUUID().toString().take(12)}"
            val inflight = draftManager.startSubmit(
                requestId = reqId,
                text = text,
                isConnected = remoteClient.isConnected,
                hostPaused = hostPaused,
            ) ?: return@setOnClickListener

            tvDraftFeedback.visibility = View.GONE
            updateDraftControls()

            val queued = remoteClient.sendTextSubmit(
                requestId = reqId,
                targetId = inflight.targetId,
                text = text,
                mode = submitMode,
            )
            if (!queued) {
                draftManager.onSendImmediateFailure(reqId)
                updateDraftControls()
                showDraftFeedback(
                    "发送命令未能写入网络通道（连接繁忙或已断开），草稿已保留，未自动重试。",
                    isError = true,
                )
                return@setOnClickListener
            }

            submitTimeoutJob?.cancel()
            submitTimeoutJob = uiScope.launch {
                delay(SUBMIT_ACK_TIMEOUT_MS)
                if (draftManager.onSubmitTimeout(reqId)) {
                    updateDraftControls()
                    showDraftFeedback(
                        "等待电脑回执超时，发送结果未知，草稿已保留（不会自动重发）。请先查看电脑再点击「刷新」重新锁定目标。",
                        isError = true,
                    )
                }
            }
        }
    }

    private fun startVerifiedPairingFlow(
        ip: String,
        port: Int,
        displayName: String,
        pin: String?,
    ) {
        probeJob?.cancel()
        remoteClient.disconnect()
        pendingApprovalCard.visibility = View.GONE
        hidePairError()
        setStatus(StatusTone.OFF, "正在获取 $displayName 的加密证书...")

        probeJob = uiScope.launch {
            val probeResult = withContext(Dispatchers.IO) {
                TlsPinning.probeHostIdentity(ip, port, timeoutMs = 4500)
            }
            probeResult.onFailure { err ->
                setStatus(StatusTone.OFF, "证书校验失败")
                showPairError(err.message ?: "无法获取电脑 TLS 证书，请确认电脑已升级并运行 AirRemote v1.1.1。")
            }.onSuccess { identity ->
                showFingerprintConfirmationDialog(identity, displayName, pin)
            }
        }
    }

    private fun showFingerprintConfirmationDialog(
        identity: ProbedHostIdentity,
        displayName: String,
        pin: String?,
    ) {
        fingerprintDialogOpen = true
        val modeNote = if (pin == null) {
            "确认一致后将通过加密通道发送配对请求，并在电脑窗口点击「允许并记住」。"
        } else {
            "确认一致后才会通过加密通道提交 4 位配对码。"
        }
        val body = buildString {
            append("目标地址：wss://${identity.ip}:${identity.port}\n")
            append("证书名称：${identity.subjectCommonName}\n\n")
            append("手机本地获取的证书指纹（前 16 位）：\n")
            append("${identity.shortFingerprint}\n\n")
            append("完整 SHA-256 指纹：\n")
            append("${identity.formattedFingerprint}\n\n")
            append("请核对电脑 AirRemote 窗口显示的「本机加密证书指纹」是否完全一致。\n")
            append(modeNote)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("核对电脑加密指纹（$displayName）")
            .setMessage(body)
            .setCancelable(true)
            .setPositiveButton("指纹一致，继续配对") { _, _ ->
                if (pin == null) {
                    setStatus(StatusTone.OFF, "正在加密呼叫 $displayName...")
                    remoteClient.requestInteractivePair(
                        ip = identity.ip,
                        port = identity.port,
                        deviceName = prefsStore.getDeviceName(),
                        deviceModel = prefsStore.getDeviceModel(),
                        confirmedCaCertPem = identity.caCertPem,
                        confirmedFingerprintSha256 = identity.fingerprintSha256,
                    )
                } else {
                    setStatus(StatusTone.OFF, "正在加密验证配对码...")
                    remoteClient.pairWithPin(
                        ip = identity.ip,
                        port = identity.port,
                        pin = pin,
                        deviceName = prefsStore.getDeviceName(),
                        confirmedCaCertPem = identity.caCertPem,
                        confirmedFingerprintSha256 = identity.fingerprintSha256,
                    )
                }
            }
            .setNegativeButton("取消") { _, _ ->
                setStatus(StatusTone.OFF, "已取消配对")
            }
            .create()

        dialog.setOnDismissListener {
            fingerprintDialogOpen = false
        }
        dialog.show()
    }

    private fun cancelDraftAndReturnToRemote() {
        hideKeyboard()
        submitTimeoutJob?.cancel()
        draftManager.onDraftCancel()
        remoteClient.sendDraftCancel()
        switchToView(ViewMode.REMOTE)
    }

    private fun requestDraftTargetLock() {
        val beginId = draftManager.beginLock()
        updateDraftControls()
        val ok = remoteClient.sendDraftBegin(beginId)
        if (!ok) {
            draftManager.onDraftBeginSendFailed(beginId)
            updateDraftControls()
        }
    }

    private fun updateDraftControls() {
        val lock = draftManager.lockState
        when (lock.status) {
            TargetLockStatus.LOCKED -> {
                val t = lock.target
                tvTargetWindow.text = t?.display ?: "已锁定目标"
                tvTargetWindow.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            }
            TargetLockStatus.LOCKING -> {
                tvTargetWindow.text = lock.reason.ifBlank { "锁定电脑目标中..." }
                tvTargetWindow.setTextColor(0xFFFDE68A.toInt())
            }
            TargetLockStatus.INVALID -> {
                tvTargetWindow.text = lock.reason.ifBlank { "未锁定有效目标（禁止发送）" }
                tvTargetWindow.setTextColor(0xFFFCA5A5.toInt())
            }
            TargetLockStatus.IDLE -> {
                tvTargetWindow.text = "未锁定目标"
                tvTargetWindow.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
            }
        }

        val canSend = draftManager.canSubmit(remoteClient.isConnected, hostPaused)
        btnConfirmSend.isEnabled = canSend
        btnConfirmSend.alpha = if (canSend) 1f else 0.45f
        btnConfirmSend.text = when {
            draftManager.inflight != null -> "发送中..."
            lock.status == TargetLockStatus.LOCKING -> "锁定目标中..."
            else -> "确认发送"
        }
        updateCapabilityViews()
    }

    private fun buildHotkeyBar() {
        hotkeyBar.removeAllViews()
        val density = resources.displayMetrics.density
        val padH = (12 * density).toInt()
        val padV = (7 * density).toInt()
        val gap = (6 * density).toInt()

        for ((idx, action) in HotkeyAction.TOP_BAR_ACTIONS.withIndex()) {
            val pill = TextView(this).apply {
                text = action.label
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                textSize = 12f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setBackgroundResource(R.drawable.bg_btn_surface)
                setPadding(padH, padV, padH, padV)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                if (idx > 0) lp.marginStart = gap
                layoutParams = lp
                setOnClickListener { v ->
                    if (!remoteClient.isConnected || hostPaused || dragMachine.isDragging) return@setOnClickListener
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    remoteClient.sendHotkey(action)
                }
            }
            hotkeyBar.addView(pill)
        }
    }

    private fun updateCapabilityViews() {
        val showHotkeys = remoteClient.isConnected && (HostCapabilities.HOTKEY in hostCapabilities)
        hotkeyBarContainer.visibility = if (showHotkeys) View.VISIBLE else View.GONE
        thumbKeyDeck.visibility = if (showHotkeys) View.VISIBLE else View.GONE
        val keysInteractive = !hostPaused && !dragMachine.isDragging
        thumbKeyDeck.alpha = if (keysInteractive) 1f else 0.45f
        hotkeyBarContainer.alpha = if (keysInteractive) 1f else 0.45f

        val showClipboardPull =
            remoteClient.isConnected && (HostCapabilities.CLIPBOARD_PULL in hostCapabilities)
        btnPullClipboard.visibility = if (showClipboardPull) View.VISIBLE else View.GONE
    }

    private fun resetClipboardPullUi() {
        pendingClipboardPullId = null
        clipboardPullTimeoutJob?.cancel()
        btnPullClipboard.isEnabled = true
        btnPullClipboard.text = "拉取电脑剪贴板"
    }

    private fun refreshConnectedStatusLine() {
        if (!remoteClient.isConnected) return
        if (hostPaused) {
            setStatus(StatusTone.PAUSED, "$connectedHostName (已暂停)")
        } else if (lastRttMs >= 0L) {
            setStatus(StatusTone.ON, "已加密连 $connectedHostName · ${lastRttMs}ms")
        } else {
            setStatus(StatusTone.ON, "已加密连 $connectedHostName")
        }
    }

    // Intercept physical Volume Down/Up ONLY on Remote control screen
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (
            currentView == ViewMode.REMOTE &&
            !settingsDialogOpen &&
            !fingerprintDialogOpen &&
            remoteClient.isConnected
        ) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    when (event.action) {
                        KeyEvent.ACTION_DOWN -> {
                            if (!hostPaused || dragMachine.owner == DragOwner.DRAG_LOCK) {
                                applyDragAction(dragMachine.onVolumeDownPressed(event.repeatCount))
                            }
                        }
                        KeyEvent.ACTION_UP -> applyDragAction(dragMachine.onVolumeDownReleased())
                    }
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    when (event.action) {
                        KeyEvent.ACTION_DOWN -> {
                            if (!hostPaused) {
                                applyDragAction(dragMachine.onVolumeUpPressed(event.repeatCount))
                            }
                        }
                        KeyEvent.ACTION_UP -> applyDragAction(dragMachine.onVolumeUpReleased())
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun applyDragAction(action: DragAction) {
        when (action) {
            DragAction.SEND_RELEASE_ALL -> remoteClient.sendReleaseAll()
            DragAction.SEND_LEFT_DOWN -> if (!hostPaused) remoteClient.sendButton("left", true)
            DragAction.SEND_LEFT_UP -> remoteClient.sendButton("left", false)
            DragAction.SEND_RIGHT_DOWN -> if (!hostPaused) remoteClient.sendButton("right", true)
            DragAction.SEND_RIGHT_UP -> remoteClient.sendButton("right", false)
            DragAction.NONE -> {}
        }
        updateRemoteVisuals()
    }

    private fun switchToView(mode: ViewMode) {
        currentView = mode
        pairContainer.visibility = if (mode == ViewMode.PAIR) View.VISIBLE else View.GONE
        remoteContainer.visibility = if (mode == ViewMode.REMOTE) View.VISIBLE else View.GONE
        draftContainer.visibility = if (mode == ViewMode.DRAFT) View.VISIBLE else View.GONE

        btnSwitchMode.visibility = if (mode == ViewMode.PAIR) View.GONE else View.VISIBLE
        btnSwitchMode.text = if (mode == ViewMode.DRAFT) "返回遥控" else "语音草稿"

        if (mode == ViewMode.REMOTE) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            gyroController.processor.paused = false
            gyroController.start()
            updateRemoteVisuals()
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            applyDragAction(dragMachine.forceReleaseAll())
            gyroController.stop()
            if (mode == ViewMode.DRAFT) {
                tvDraftFeedback.visibility = View.GONE
                requestDraftTargetLock()
            } else {
                submitTimeoutJob?.cancel()
                draftManager.onDraftCancel()
            }
        }
    }

    private fun updateRemoteVisuals() {
        val hasGyro = gyroController.hasGyroscope
        if (!hasGyro) {
            btnGyroToggle.text = "无陀螺仪"
            btnGyroToggle.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
        } else if (mousePrefs.gyroEnabled) {
            btnGyroToggle.text = "体感空鼠：开"
            btnGyroToggle.setTextColor(0xFFBBF7D0.toInt())
        } else {
            btnGyroToggle.text = "体感空鼠：关"
            btnGyroToggle.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
        }

        val paused = gyroController.processor.paused
        btnRecenter.text = if (paused) "恢复体感" else "暂停 / 回正"
        btnRecenter.setTextColor(
            if (paused) 0xFFFDE68A.toInt() else ContextCompat.getColor(this, R.color.text_primary)
        )

        val owner = dragMachine.owner
        btnScreenLeft.setBackgroundResource(
            if (owner == DragOwner.SCREEN_LEFT || owner == DragOwner.VOLUME_DOWN) R.drawable.bg_btn_primary
            else R.drawable.bg_btn_surface
        )
        btnDragLock.setBackgroundResource(
            if (owner == DragOwner.DRAG_LOCK) R.drawable.bg_btn_primary else R.drawable.bg_btn_surface
        )
        btnDragLock.text = if (owner == DragOwner.DRAG_LOCK) "松开拖拽" else "锁定拖拽"
        btnScreenRight.isPressed = dragMachine.isRightPressed
        btnScreenRight.setBackgroundResource(
            if (dragMachine.isRightPressed) R.drawable.bg_btn_primary else R.drawable.bg_btn_surface
        )

        tvPadState.text = when {
            owner == DragOwner.VOLUME_DOWN -> "音量键拖拽中（已自动降速防抖）"
            owner == DragOwner.SCREEN_LEFT || owner == DragOwner.DRAG_LOCK -> "拖拽中（已自动降速防抖）"
            !hasGyro -> "本机无陀螺仪 · 纯触控板模式"
            !mousePrefs.gyroEnabled -> "纯触控板模式 · 单指滑动控鼠"
            paused -> "体感已暂停 · 可回正手腕"
            else -> "空鼠就绪 · 单指滑屏微调"
        }
        tvLeftSub.text = if (owner != DragOwner.NONE) "松手即放下目标" else "拖拽自动降速防抖"
        updateCapabilityViews()
    }

    private fun startLanScan() {
        scanJob?.cancel()
        btnScanNow.text = "扫描中..."
        btnScanNow.isEnabled = false
        scanJob = uiScope.launch {
            val hosts = LanDiscovery.scanOnce(this@MainActivity, timeoutMs = 2000L)
            btnScanNow.text = "重新扫描"
            btnScanNow.isEnabled = true
            renderDiscoveredHosts(hosts)

            // Dynamic IP self-healing for saved host (using existing pinned TLS identity!)
            val saved = autoHealSavedHost
            if (saved != null && !remoteClient.isConnected && saved.hostId.isNotBlank()) {
                val match = hosts.firstOrNull { it.hostId == saved.hostId }
                if (match != null) {
                    if (!match.isCompatibleProtocol) {
                        showPairError(
                            "发现已配对电脑「${match.name}」正在运行旧版协议（v${match.protocolVersion}），请先升级电脑端至 v1.1.1。"
                        )
                    } else if (match.primaryIp.isNotBlank() && match.primaryIp != saved.lastIp) {
                        val healed = saved.copy(
                            lastIp = match.primaryIp,
                            wsPort = match.wsPort,
                            name = match.name,
                        )
                        prefsStore.saveHost(healed)
                        autoHealSavedHost = healed
                        setStatus(StatusTone.OFF, "已发现新 IP ${healed.lastIp}，加密重连中...")
                        remoteClient.connectWithToken(
                            ip = healed.lastIp,
                            port = healed.wsPort,
                            token = healed.token,
                            pinnedCaCertPem = healed.certPem,
                            expectedFingerprintSha256 = healed.certFingerprint,
                        )
                    }
                }
            }
        }
    }

    private fun renderDiscoveredHosts(hosts: List<DiscoveredHost>) {
        hostListContainer.removeAllViews()
        if (hosts.isEmpty()) {
            tvScanHint.text = "未自动搜到电脑：请确认电脑已运行 AirRemote v1.1.1、在同一 Wi-Fi 下，或在电脑端点击「一键放行防火墙」；也可在下方手填 IP。"
            return
        }
        tvScanHint.text = "已发现 ${hosts.size} 台电脑，点选后核对 TLS 证书指纹即可加密配对："
        val inflater = LayoutInflater.from(this)
        for (host in hosts) {
            val item = inflater.inflate(R.layout.item_host_card, hostListContainer, false)
            val tvName = item.findViewById<TextView>(R.id.tvHostName)
            val tvIp = item.findViewById<TextView>(R.id.tvHostIp)
            tvName.text = if (host.isCompatibleProtocol) {
                host.name
            } else if (host.protocolVersion < ProtocolConstants.PROTOCOL_VERSION) {
                "${host.name}（旧版，需升级电脑端）"
            } else {
                "${host.name}（版本更新，需升级手机端）"
            }
            tvIp.text = if (host.isCompatibleProtocol) {
                "wss://${host.primaryIp}:${host.wsPort}"
            } else {
                "${host.primaryIp}:${host.wsPort} · 协议 v${host.protocolVersion}"
            }
            item.setOnClickListener {
                hidePairError()
                if (!host.isCompatibleProtocol) {
                    val msg = if (host.protocolVersion < ProtocolConstants.PROTOCOL_VERSION) {
                        "电脑「${host.name}」运行的是旧版 AirRemote（协议 v${host.protocolVersion}），不支持 v1.1.1 WSS 加密连接。请将电脑端升级至 v1.1.1 后重试。"
                    } else {
                        "电脑「${host.name}」协议版本（v${host.protocolVersion}）高于当前手机端，请更新手机 App 后重试。"
                    }
                    showPairError(msg)
                    return@setOnClickListener
                }
                activePairIp = host.primaryIp
                activePairPort = host.wsPort
                startVerifiedPairingFlow(
                    ip = host.primaryIp,
                    port = host.wsPort,
                    displayName = host.name,
                    pin = null,
                )
            }
            hostListContainer.addView(item)
        }
    }

    private fun refreshSavedHostCard() {
        val saved = prefsStore.loadSavedHost()
        if (saved == null) {
            savedHostCard.visibility = View.GONE
        } else {
            savedHostCard.visibility = View.VISIBLE
            val shortFp = TlsPinning.formatShortFingerprint(saved.certFingerprint)
            tvSavedHostTitle.text = "已配对电脑：${saved.name}"
            tvSavedHostSub.text = "wss://${saved.lastIp}:${saved.wsPort} · 指纹 $shortFp（换 IP 也能校验身份后自动找回）"
        }
    }

    private fun setSubmitMode(mode: SubmitMode, persist: Boolean = true) {
        submitMode = mode
        if (persist) {
            prefsStore.saveSubmitMode(mode)
        }
        val pills = listOf(
            btnModeEnter to SubmitMode.ENTER,
            btnModeCtrlEnter to SubmitMode.CTRL_ENTER,
            btnModePasteOnly to SubmitMode.PASTE_ONLY,
        )
        for ((view, m) in pills) {
            val active = m == mode
            view.setBackgroundResource(if (active) R.drawable.bg_btn_primary else R.drawable.bg_btn_surface)
            view.setTextColor(
                if (active) 0xFFFFFFFF.toInt() else ContextCompat.getColor(this, R.color.text_muted)
            )
        }
    }

    private enum class StatusTone { ON, PAUSED, OFF }

    private fun setStatus(tone: StatusTone, text: String) {
        tvStatus.text = text
        statusDot.setBackgroundColor(
            when (tone) {
                StatusTone.ON -> ContextCompat.getColor(this, R.color.green)
                StatusTone.PAUSED -> ContextCompat.getColor(this, R.color.amber)
                StatusTone.OFF -> ContextCompat.getColor(this, R.color.red)
            }
        )
    }

    private fun showPairError(msg: String) {
        tvPairError.text = msg
        tvPairError.visibility = View.VISIBLE
    }

    private fun hidePairError() {
        tvPairError.visibility = View.GONE
    }

    private fun showDraftFeedback(msg: String, isError: Boolean) {
        tvDraftFeedback.text = msg
        tvDraftFeedback.setTextColor(if (isError) 0xFFFCA5A5.toInt() else 0xFFFDE68A.toInt())
        tvDraftFeedback.visibility = View.VISIBLE
    }

    private fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(etDraft.windowToken, 0)
    }

    private fun openSettingsDialog() {
        applyDragAction(dragMachine.forceReleaseAll())
        settingsDialogOpen = true
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)
        val tvSens = view.findViewById<TextView>(R.id.tvSensVal)
        val sbSens = view.findViewById<SeekBar>(R.id.sbSens)
        val tvDamp = view.findViewById<TextView>(R.id.tvDampVal)
        val sbDamp = view.findViewById<SeekBar>(R.id.sbDamp)
        val tvDead = view.findViewById<TextView>(R.id.tvDeadVal)
        val sbDead = view.findViewById<SeekBar>(R.id.sbDead)
        val tvTouch = view.findViewById<TextView>(R.id.tvTouchVal)
        val sbTouch = view.findViewById<SeekBar>(R.id.sbTouch)
        val cbInvX = view.findViewById<CheckBox>(R.id.cbInvertX)
        val cbInvY = view.findViewById<CheckBox>(R.id.cbInvertY)
        val tvAppVersion = view.findViewById<TextView>(R.id.tvAppVersion)
        val tvPeerVersion = view.findViewById<TextView>(R.id.tvPeerVersion)
        val tvUpdateStatus = view.findViewById<TextView>(R.id.tvUpdateStatus)
        val btnCheckUpdate = view.findViewById<TextView>(R.id.btnCheckUpdate)
        val btnOpenGithub = view.findViewById<TextView>(R.id.btnOpenGithub)
        val btnDownloadApk = view.findViewById<TextView>(R.id.btnDownloadApk)
        val etGithubToken = view.findViewById<EditText>(R.id.etGithubToken)
        val btnUnpair = view.findViewById<TextView>(R.id.btnUnpairDialog)

        tvAppVersion.text = "手机端版本：v${BuildConfig.VERSION_NAME} · ${BuildConfig.GITHUB_REPO}"
        if (remoteClient.isConnected) {
            val pcVer = connectedServerVersion.ifBlank { "未知（旧版）" }
            val mismatchHint = when {
                connectedServerVersion.isBlank() -> ""
                UpdateChecker.isNewerVersion(connectedServerVersion, BuildConfig.VERSION_NAME) ->
                    "（电脑较新，建议更新手机端）"
                UpdateChecker.isNewerVersion(BuildConfig.VERSION_NAME, connectedServerVersion) ->
                    "（电脑较旧，建议更新电脑端）"
                else -> "（双端一致）"
            }
            val verLabel = if (connectedServerVersion.isNotBlank()) "v${UpdateChecker.normalizeVersion(pcVer)}" else pcVer
            tvPeerVersion.text = "电脑端版本：$verLabel · $connectedHostName $mismatchHint"
            tvPeerVersion.setTextColor(
                if (mismatchHint.contains("建议")) 0xFFFDE68A.toInt() else 0xFF93C5FD.toInt()
            )
        } else {
            tvPeerVersion.text = "电脑端版本：当前未连接电脑"
            tvPeerVersion.setTextColor(ContextCompat.getColor(this, R.color.text_muted))
        }
        etGithubToken.setText(prefsStore.getGithubToken())
        var latestDownloadUrl: String? = null

        btnOpenGithub.setOnClickListener {
            val url = "https://github.com/${BuildConfig.GITHUB_REPO}/releases"
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {}
        }

        btnDownloadApk.setOnClickListener {
            val targetUrl = latestDownloadUrl ?: "https://github.com/${BuildConfig.GITHUB_REPO}/releases/latest"
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)))
            } catch (_: Exception) {}
        }

        btnCheckUpdate.setOnClickListener {
            val token = etGithubToken.text.toString().trim()
            prefsStore.saveGithubToken(token)
            btnCheckUpdate.isEnabled = false
            btnCheckUpdate.text = "检查中..."
            btnDownloadApk.visibility = View.GONE
            tvUpdateStatus.text = "正在连接 GitHub 查询最新版本..."
            tvUpdateStatus.setTextColor(ContextCompat.getColor(this, R.color.text_muted))

            uiScope.launch {
                val res = UpdateChecker.fetchLatestRelease(
                    repo = BuildConfig.GITHUB_REPO,
                    githubToken = token.ifBlank { null },
                )
                btnCheckUpdate.isEnabled = true
                btnCheckUpdate.text = "检查版本更新"
                res.onSuccess { rel ->
                    val newer = UpdateChecker.isNewerVersion(rel.version, BuildConfig.VERSION_NAME)
                    if (newer) {
                        latestDownloadUrl = rel.apkDownloadUrl ?: rel.htmlUrl
                        val summary = rel.notes.take(180).ifBlank { "包含最新优化与修复。" }
                        tvUpdateStatus.text = "发现新版本 ${rel.tagName}（当前 v${BuildConfig.VERSION_NAME}）\n$summary"
                        tvUpdateStatus.setTextColor(0xFF86EFAC.toInt())
                        btnDownloadApk.text = "下载新版本 ${rel.tagName} (APK)"
                        btnDownloadApk.visibility = View.VISIBLE
                    } else {
                        latestDownloadUrl = rel.apkDownloadUrl ?: rel.htmlUrl
                        tvUpdateStatus.text = "当前已是最新版本（v${BuildConfig.VERSION_NAME}，GitHub 最新：${rel.tagName}）。"
                        tvUpdateStatus.setTextColor(0xFF93C5FD.toInt())
                    }
                }.onFailure { err ->
                    tvUpdateStatus.text = err.message ?: "检查更新失败"
                    tvUpdateStatus.setTextColor(0xFFFCA5A5.toInt())
                }
            }
        }

        sbSens.progress = ((mousePrefs.sensitivity - 0.4f) * 100).toInt().coerceIn(0, 260)
        sbDamp.progress = ((mousePrefs.dragDamping - 0.25f) * 100).toInt().coerceIn(0, 75)
        sbDead.progress = ((mousePrefs.deadzoneDegPerSec - 0.3f) * 10).toInt().coerceIn(0, 55)
        sbTouch.progress = ((mousePrefs.touchSensitivity - 0.6f) * 100).toInt().coerceIn(0, 290)
        cbInvX.isChecked = mousePrefs.invertX
        cbInvY.isChecked = mousePrefs.invertY

        fun refreshLabels() {
            tvSens.text = "空鼠灵敏度：${"%.2f".format(mousePrefs.sensitivity)}x"
            tvDamp.text = "拖拽时防抖降速：${"%.2f".format(mousePrefs.dragDamping)}x"
            tvDead.text = "防抖死区：${"%.1f".format(mousePrefs.deadzoneDegPerSec)} deg/s"
            tvTouch.text = "触控板灵敏度：${"%.2f".format(mousePrefs.touchSensitivity)}x"
        }
        refreshLabels()

        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                when (sb.id) {
                    R.id.sbSens -> mousePrefs = mousePrefs.copy(sensitivity = 0.4f + p / 100f)
                    R.id.sbDamp -> mousePrefs = mousePrefs.copy(dragDamping = 0.25f + p / 100f)
                    R.id.sbDead -> mousePrefs = mousePrefs.copy(deadzoneDegPerSec = 0.3f + p / 10f)
                    R.id.sbTouch -> mousePrefs = mousePrefs.copy(touchSensitivity = 0.6f + p / 100f)
                }
                prefsStore.saveMousePrefs(mousePrefs)
                refreshLabels()
            }
            override fun onStartTrackingTouch(sb: SeekBar) = Unit
            override fun onStopTrackingTouch(sb: SeekBar) = Unit
        }
        sbSens.setOnSeekBarChangeListener(listener)
        sbDamp.setOnSeekBarChangeListener(listener)
        sbDead.setOnSeekBarChangeListener(listener)
        sbTouch.setOnSeekBarChangeListener(listener)

        cbInvX.setOnCheckedChangeListener { _, checked ->
            mousePrefs = mousePrefs.copy(invertX = checked)
            prefsStore.saveMousePrefs(mousePrefs)
        }
        cbInvY.setOnCheckedChangeListener { _, checked ->
            mousePrefs = mousePrefs.copy(invertY = checked)
            prefsStore.saveMousePrefs(mousePrefs)
        }

        val dialog = AlertDialog.Builder(this)
            .setView(view)
            .setPositiveButton("完成", null)
            .create()

        btnUnpair.setOnClickListener {
            dialog.dismiss()
            prefsStore.clearSavedHost()
            autoHealSavedHost = null
            remoteClient.disconnect()
            refreshSavedHostCard()
            switchToView(ViewMode.PAIR)
            setStatus(StatusTone.OFF, "已断开连接")
            startLanScan()
        }

        dialog.setOnDismissListener {
            prefsStore.saveGithubToken(etGithubToken.text.toString())
            settingsDialogOpen = false
        }
        dialog.show()
    }

    // RemoteClientListener callbacks (marshaled onto main UI thread)
    override fun onPairPending(
        requestId: String,
        verifyCode: String,
        hostName: String,
        expiresIn: Int,
        certFingerprint: String,
    ) {
        runOnUiThread {
            hidePairError()
            pendingApprovalCard.visibility = View.VISIBLE
            tvPendingHost.text = "等待「$hostName」确认（${expiresIn} 秒）..."
            tvVerifyCode.text = verifyCode
            setStatus(StatusTone.PAUSED, "请在电脑点【允许】")
        }
    }

    override fun onConnected(
        sessionId: String,
        hostId: String,
        hostName: String,
        ip: String,
        wsPort: Int,
        issuedToken: String?,
        certPem: String,
        certFingerprint: String,
        paused: Boolean,
        serverVersion: String,
        capabilities: Set<String>,
    ) {
        runOnUiThread {
            pendingApprovalCard.visibility = View.GONE
            hidePairError()
            // Never re-press buttons on reconnect
            dragMachine.forceReleaseAll()
            submitTimeoutJob?.cancel()
            resetClipboardPullUi()
            draftManager.onSessionConnected(sessionId)

            connectedHostName = hostName
            connectedServerVersion = serverVersion
            hostCapabilities = capabilities
            lastRttMs = -1L
            hostPaused = paused
            val tokenToSave = issuedToken ?: prefsStore.loadSavedHost()?.token
            if (!tokenToSave.isNullOrBlank() && certPem.isNotBlank() && certFingerprint.isNotBlank()) {
                val saved = SavedHost(
                    hostId = hostId,
                    name = hostName,
                    lastIp = ip,
                    wsPort = wsPort,
                    token = tokenToSave,
                    certPem = certPem,
                    certFingerprint = certFingerprint,
                    protocolVersion = ProtocolConstants.PROTOCOL_VERSION,
                )
                prefsStore.saveHost(saved)
                autoHealSavedHost = saved
            }
            refreshSavedHostCard()
            refreshConnectedStatusLine()
            updateCapabilityViews()
            if (currentView == ViewMode.PAIR) {
                switchToView(ViewMode.REMOTE)
            } else if (currentView == ViewMode.DRAFT) {
                // Reconnected while on draft screen: old target is invalid until newly locked
                updateDraftControls()
            } else {
                updateRemoteVisuals()
            }
        }
    }

    override fun onAuthError(code: String, message: String) {
        runOnUiThread {
            pendingApprovalCard.visibility = View.GONE
            if (code == "INVALID_TOKEN" || code == "INVALID_PINNED_CERT") {
                prefsStore.clearSavedHost()
                autoHealSavedHost = null
                refreshSavedHostCard()
            }
            if (currentView != ViewMode.PAIR) {
                switchToView(ViewMode.PAIR)
            }
            setStatus(StatusTone.OFF, "未连接")
            showPairError(message)
        }
    }

    override fun onHostPausedChanged(paused: Boolean) {
        runOnUiThread {
            if (hostPaused != paused) {
                hostPaused = paused
                if (paused) {
                    applyDragAction(dragMachine.forceReleaseAll())
                    draftManager.onHostPaused()
                }
                refreshConnectedStatusLine()
                updateCapabilityViews()
                if (currentView == ViewMode.DRAFT) {
                    updateDraftControls()
                }
            }
        }
    }

    override fun onHostCapabilitiesChanged(capabilities: Set<String>) {
        runOnUiThread {
            hostCapabilities = capabilities
            updateCapabilityViews()
        }
    }

    override fun onLatencyUpdated(rttMs: Long) {
        runOnUiThread {
            lastRttMs = rttMs
            refreshConnectedStatusLine()
        }
    }

    override fun onClipboardData(
        requestId: String,
        status: String,
        text: String,
        truncated: Boolean,
        message: String,
    ) {
        runOnUiThread {
            if (pendingClipboardPullId != null && requestId.isNotEmpty() && requestId != pendingClipboardPullId) {
                return@runOnUiThread
            }
            resetClipboardPullUi()
            if (currentView != ViewMode.DRAFT) return@runOnUiThread
            if (status == "ok") {
                val editable = etDraft.text
                if (editable != null) {
                    val start = etDraft.selectionStart.coerceAtLeast(0)
                    val end = etDraft.selectionEnd.coerceAtLeast(0)
                    val lo = minOf(start, end)
                    val hi = maxOf(start, end)
                    editable.replace(lo, hi, text)
                    etDraft.setSelection((lo + text.length).coerceAtMost(editable.length))
                } else {
                    etDraft.setText(text)
                }
                tvDraftFeedback.text = message.ifBlank { "已拉取电脑剪贴板内容。" }
                tvDraftFeedback.setTextColor(if (truncated) 0xFFFDE68A.toInt() else 0xFFBBF7D0.toInt())
                tvDraftFeedback.visibility = View.VISIBLE
            } else {
                showDraftFeedback(
                    message.ifBlank { "未能拉取电脑剪贴板。" },
                    isError = status != "empty" && status != "protected",
                )
            }
        }
    }

    override fun onHotkeyResult(action: String, status: String, message: String) {
        runOnUiThread {
            if (status != "ok" && currentView == ViewMode.REMOTE && message.isNotBlank()) {
                tvPadState.text = message
            }
        }
    }

    override fun onDraftTarget(target: DraftTarget) {
        runOnUiThread {
            if (currentView != ViewMode.DRAFT) return@runOnUiThread
            if (!draftManager.onDraftTarget(target)) return@runOnUiThread
            updateDraftControls()
        }
    }

    override fun onDraftBeginPaused(beginId: String, message: String) {
        runOnUiThread {
            draftManager.onDraftBeginPaused(beginId)
            if (currentView == ViewMode.DRAFT) {
                updateDraftControls()
                showDraftFeedback(message.ifBlank { "电脑端已暂停遥控，恢复后请刷新目标。" }, isError = true)
            }
        }
    }

    override fun onTextResult(requestId: String, status: String, message: String) {
        runOnUiThread {
            val decision = draftManager.onTextResult(
                requestId = requestId,
                status = status,
                message = message,
                currentDraftText = etDraft.text?.toString() ?: "",
            )
            if (decision.action == SubmitResultAction.IGNORED) {
                return@runOnUiThread
            }
            submitTimeoutJob?.cancel()
            updateDraftControls()

            when (decision.action) {
                SubmitResultAction.SENT_CLEAR_DRAFT -> {
                    suppressingDraftWatch = true
                    etDraft.setText("")
                    suppressingDraftWatch = false
                    tvDraftFeedback.text = decision.message
                    tvDraftFeedback.setTextColor(0xFFBBF7D0.toInt())
                    tvDraftFeedback.visibility = View.VISIBLE
                    uiScope.launch {
                        delay(600)
                        if (currentView == ViewMode.DRAFT && etDraft.text.isNullOrEmpty()) {
                            hideKeyboard()
                            switchToView(ViewMode.REMOTE)
                        }
                    }
                }
                SubmitResultAction.SENT_KEEP_EDITED_DRAFT -> {
                    showDraftFeedback(decision.message, isError = false)
                }
                SubmitResultAction.FAILED_KEEP_DRAFT -> {
                    showDraftFeedback(decision.message, isError = status != "window_changed")
                }
                SubmitResultAction.IGNORED -> {}
            }
        }
    }

    override fun onDisconnected(reason: String) {
        runOnUiThread {
            dragMachine.forceReleaseAll()
            hostCapabilities = emptySet()
            connectedServerVersion = ""
            lastRttMs = -1L
            resetClipboardPullUi()
            updateRemoteVisuals()
            submitTimeoutJob?.cancel()
            val hadInflight = draftManager.onDisconnected()
            if (currentView == ViewMode.DRAFT) {
                updateDraftControls()
            }
            if (hadInflight) {
                showDraftFeedback(
                    "连接中断，发送结果未确认。请先查看电脑再决定是否重发（不会自动补发）。",
                    isError = true,
                )
            }
            setStatus(StatusTone.OFF, "已断开（$reason）")
            if (currentView == ViewMode.REMOTE) {
                switchToView(ViewMode.PAIR)
            }
            refreshSavedHostCard()
        }
    }

    override fun onPause() {
        super.onPause()
        applyDragAction(dragMachine.forceReleaseAll())
        gyroController.stop()
    }

    override fun onResume() {
        super.onResume()
        if (currentView == ViewMode.REMOTE && remoteClient.isConnected) {
            gyroController.start()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            applyDragAction(dragMachine.forceReleaseAll())
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        probeJob?.cancel()
        submitTimeoutJob?.cancel()
        clipboardPullTimeoutJob?.cancel()
        gyroController.stop()
        remoteClient.destroy()
        uiScope.cancel()
    }

    companion object {
        private const val SUBMIT_ACK_TIMEOUT_MS = 8_000L
    }
}
