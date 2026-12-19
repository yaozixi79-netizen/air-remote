package com.airremote.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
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
import com.airremote.input.DragAction
import com.airremote.input.DragOwner
import com.airremote.input.DragStateMachine
import com.airremote.model.AirMousePrefs
import com.airremote.model.DiscoveredHost
import com.airremote.model.DraftTarget
import com.airremote.model.SavedHost
import com.airremote.model.SubmitMode
import com.airremote.net.LanDiscovery
import com.airremote.net.RemoteClient
import com.airremote.net.RemoteClientListener
import com.airremote.net.UpdateChecker
import com.airremote.sensor.AndroidGyroController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

class MainActivity : AppCompatActivity(), RemoteClientListener {

    private enum class ViewMode { PAIR, REMOTE, DRAFT }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefsStore: PrefsStore
    private lateinit var mousePrefs: AirMousePrefs
    private lateinit var remoteClient: RemoteClient
    private lateinit var gyroController: AndroidGyroController
    private val dragMachine = DragStateMachine()

    private var currentView = ViewMode.PAIR
    private var settingsDialogOpen = false
    private var hostPaused = false
    private var connectedHostName = ""
    private var activePairIp = ""
    private var activePairPort = 27183
    private var submitMode = SubmitMode.ENTER
    private var inflightRequestId: String? = null
    private var scanJob: Job? = null
    private var autoHealSavedHost: SavedHost? = null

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
    private lateinit var touchpadView: TouchpadView
    private lateinit var tvPadState: TextView
    private lateinit var scrollStripView: ScrollStripView
    private lateinit var btnScreenLeft: View
    private lateinit var tvLeftSub: TextView
    private lateinit var btnDragLock: TextView
    private lateinit var btnScreenRight: TextView

    // Draft views
    private lateinit var targetBanner: View
    private lateinit var tvTargetWindow: TextView
    private lateinit var btnRefreshTarget: TextView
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
        refreshSavedHostCard()

        val saved = prefsStore.loadSavedHost()
        if (saved != null) {
            autoHealSavedHost = saved
            setStatus(StatusTone.OFF, "正在重连 ${saved.name}...")
            remoteClient.connectWithToken(saved.lastIp, saved.wsPort, saved.token)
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
        touchpadView = findViewById(R.id.touchpadView)
        tvPadState = findViewById(R.id.tvPadState)
        scrollStripView = findViewById(R.id.scrollStripView)
        btnScreenLeft = findViewById(R.id.btnScreenLeft)
        tvLeftSub = findViewById(R.id.tvLeftSub)
        btnDragLock = findViewById(R.id.btnDragLock)
        btnScreenRight = findViewById(R.id.btnScreenRight)

        targetBanner = findViewById(R.id.targetBanner)
        tvTargetWindow = findViewById(R.id.tvTargetWindow)
        btnRefreshTarget = findViewById(R.id.btnRefreshTarget)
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
                hideKeyboard()
                remoteClient.sendDraftCancel()
                switchToView(ViewMode.REMOTE)
            } else if (currentView == ViewMode.REMOTE) {
                switchToView(ViewMode.DRAFT)
            }
        }

        btnScanNow.setOnClickListener { startLanScan() }

        btnReconnectSaved.setOnClickListener {
            val saved = prefsStore.loadSavedHost() ?: return@setOnClickListener
            hidePairError()
            autoHealSavedHost = saved
            setStatus(StatusTone.OFF, "正在重连 ${saved.name}...")
            remoteClient.connectWithToken(saved.lastIp, saved.wsPort, saved.token)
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
            remoteClient.disconnect()
            pendingApprovalCard.visibility = View.GONE
            setStatus(StatusTone.OFF, "已取消配对")
        }

        btnSwitchToPin.setOnClickListener {
            remoteClient.disconnect()
            pendingApprovalCard.visibility = View.GONE
            etManualIp.setText(activePairIp)
            etBackupPin.requestFocus()
            showPairError("已填入电脑 IP，请输入电脑窗口的 4 位配对码后点“连接此电脑”。")
        }

        btnManualConnect.setOnClickListener {
            val ip = etManualIp.text.toString().trim()
            if (ip.isEmpty()) {
                showPairError("请先填写电脑的局域网 IP 地址。")
                return@setOnClickListener
            }
            hidePairError()
            val pin = etBackupPin.text.toString().trim()
            activePairIp = ip
            activePairPort = 27183
            if (pin.isEmpty()) {
                setStatus(StatusTone.OFF, "正在请求 $ip 确认...")
                remoteClient.requestInteractivePair(
                    ip = ip,
                    port = 27183,
                    deviceName = prefsStore.getDeviceName(),
                    deviceModel = prefsStore.getDeviceModel(),
                )
            } else if (pin.length == 4) {
                setStatus(StatusTone.OFF, "正在验证配对码...")
                remoteClient.pairWithPin(ip, 27183, pin, prefsStore.getDeviceName())
            } else {
                showPairError("配对码为 4 位数字（或留空直接发电脑弹窗确认）。")
            }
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
            if (!hostPaused) {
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

        // Bottom thumb deck buttons
        btnScreenLeft.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    applyDragAction(dragMachine.onScreenLeftDown())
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
            applyDragAction(dragMachine.onDragLockToggle())
        }

        btnScreenRight.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    if (!hostPaused) remoteClient.sendButton("right", true)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    if (!hostPaused) remoteClient.sendButton("right", false)
                    true
                }
                else -> true
            }
        }

        // Draft screen controls
        btnRefreshTarget.setOnClickListener {
            tvTargetWindow.text = "刷新中..."
            remoteClient.sendDraftBegin()
        }

        btnModeEnter.setOnClickListener { setSubmitMode(SubmitMode.ENTER) }
        btnModeCtrlEnter.setOnClickListener { setSubmitMode(SubmitMode.CTRL_ENTER) }
        btnModePasteOnly.setOnClickListener { setSubmitMode(SubmitMode.PASTE_ONLY) }

        btnClearDraft.setOnClickListener {
            etDraft.setText("")
            tvDraftFeedback.visibility = View.GONE
        }

        btnBackRemote.setOnClickListener {
            hideKeyboard()
            remoteClient.sendDraftCancel()
            switchToView(ViewMode.REMOTE)
        }

        btnConfirmSend.setOnClickListener {
            if (inflightRequestId != null) return@setOnClickListener
            // Commit any active IME composition before reading text
            etDraft.clearComposingText()
            val text = etDraft.text?.toString() ?: ""
            if (text.isBlank()) {
                showDraftFeedback("草稿为空，请先语音听写或输入内容。", isError = false)
                return@setOnClickListener
            }
            if (!remoteClient.isConnected) {
                showDraftFeedback("当前未连接电脑，草稿已保留。", isError = true)
                return@setOnClickListener
            }
            val reqId = "req_${UUID.randomUUID().toString().take(12)}"
            inflightRequestId = reqId
            btnConfirmSend.isEnabled = false
            btnConfirmSend.alpha = 0.55f
            tvDraftFeedback.visibility = View.GONE
            remoteClient.sendTextSubmit(reqId, text, submitMode)
        }
    }

    // Intercept physical Volume Down/Up ONLY on Remote control screen
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (currentView == ViewMode.REMOTE && !settingsDialogOpen && remoteClient.isConnected) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    when (event.action) {
                        KeyEvent.ACTION_DOWN -> applyDragAction(dragMachine.onVolumeDownPressed(event.repeatCount))
                        KeyEvent.ACTION_UP -> applyDragAction(dragMachine.onVolumeDownReleased())
                    }
                    return true
                }
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    if (!hostPaused) {
                        when (event.action) {
                            KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) remoteClient.sendButton("right", true)
                            KeyEvent.ACTION_UP -> remoteClient.sendButton("right", false)
                        }
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun applyDragAction(action: DragAction) {
        if (!hostPaused) {
            when (action) {
                DragAction.SEND_LEFT_DOWN -> remoteClient.sendButton("left", true)
                DragAction.SEND_LEFT_UP -> remoteClient.sendButton("left", false)
                DragAction.SEND_RELEASE_ALL -> remoteClient.sendReleaseAll()
                DragAction.NONE -> {}
            }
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
                tvTargetWindow.text = "读取电脑窗口..."
                remoteClient.sendDraftBegin()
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

        tvPadState.text = when {
            owner == DragOwner.VOLUME_DOWN -> "音量键拖拽中（已自动降速防抖）"
            owner == DragOwner.SCREEN_LEFT || owner == DragOwner.DRAG_LOCK -> "拖拽中（已自动降速防抖）"
            !hasGyro -> "本机无陀螺仪 · 纯触控板模式"
            !mousePrefs.gyroEnabled -> "纯触控板模式 · 单指滑动控鼠"
            paused -> "体感已暂停 · 可回正手腕"
            else -> "空鼠就绪 · 单指滑屏微调"
        }
        tvLeftSub.text = if (owner != DragOwner.NONE) "松手即放下目标" else "拖拽自动降速防抖"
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

            // Dynamic IP self-healing for saved host
            val saved = autoHealSavedHost
            if (saved != null && !remoteClient.isConnected && saved.hostId.isNotBlank()) {
                val match = hosts.firstOrNull { it.hostId == saved.hostId }
                if (match != null && match.primaryIp.isNotBlank() && match.primaryIp != saved.lastIp) {
                    val healed = saved.copy(lastIp = match.primaryIp, wsPort = match.wsPort, name = match.name)
                    prefsStore.saveHost(healed)
                    autoHealSavedHost = healed
                    setStatus(StatusTone.OFF, "已发现新 IP ${healed.lastIp}，重连中...")
                    remoteClient.connectWithToken(healed.lastIp, healed.wsPort, healed.token)
                }
            }
        }
    }

    private fun renderDiscoveredHosts(hosts: List<DiscoveredHost>) {
        hostListContainer.removeAllViews()
        if (hosts.isEmpty()) {
            tvScanHint.text = "未自动搜到电脑：请确认电脑已运行 AirRemote.exe、在同一 Wi-Fi 下，或在电脑端点击「一键放行防火墙」；也可在下方手填 IP。"
            return
        }
        tvScanHint.text = "已发现 ${hosts.size} 台电脑，点一下即可免密发起配对："
        val inflater = LayoutInflater.from(this)
        for (host in hosts) {
            val item = inflater.inflate(R.layout.item_host_card, hostListContainer, false)
            item.findViewById<TextView>(R.id.tvHostName).text = host.name
            item.findViewById<TextView>(R.id.tvHostIp).text = "${host.primaryIp} : ${host.wsPort}"
            item.setOnClickListener {
                hidePairError()
                activePairIp = host.primaryIp
                activePairPort = host.wsPort
                setStatus(StatusTone.OFF, "正在呼叫 ${host.name}...")
                remoteClient.requestInteractivePair(
                    ip = host.primaryIp,
                    port = host.wsPort,
                    deviceName = prefsStore.getDeviceName(),
                    deviceModel = prefsStore.getDeviceModel(),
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
            tvSavedHostTitle.text = "已配对电脑：${saved.name}"
            tvSavedHostSub.text = "上次地址：${saved.lastIp}:${saved.wsPort}（换 IP 也能自动找回）"
        }
    }

    private fun setSubmitMode(mode: SubmitMode) {
        submitMode = mode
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
        val tvUpdateStatus = view.findViewById<TextView>(R.id.tvUpdateStatus)
        val btnCheckUpdate = view.findViewById<TextView>(R.id.btnCheckUpdate)
        val btnOpenGithub = view.findViewById<TextView>(R.id.btnOpenGithub)
        val btnDownloadApk = view.findViewById<TextView>(R.id.btnDownloadApk)
        val etGithubToken = view.findViewById<EditText>(R.id.etGithubToken)
        val btnUnpair = view.findViewById<TextView>(R.id.btnUnpairDialog)

        tvAppVersion.text = "当前版本：v${BuildConfig.VERSION_NAME} · ${BuildConfig.GITHUB_REPO}"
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
    override fun onPairPending(requestId: String, verifyCode: String, hostName: String, expiresIn: Int) {
        runOnUiThread {
            hidePairError()
            pendingApprovalCard.visibility = View.VISIBLE
            tvPendingHost.text = "等待「$hostName」确认（${expiresIn} 秒）..."
            tvVerifyCode.text = verifyCode
            setStatus(StatusTone.PAUSED, "请在电脑点【允许】")
        }
    }

    override fun onConnected(
        hostId: String,
        hostName: String,
        ip: String,
        wsPort: Int,
        issuedToken: String?,
        paused: Boolean,
    ) {
        runOnUiThread {
            pendingApprovalCard.visibility = View.GONE
            hidePairError()
            connectedHostName = hostName
            hostPaused = paused
            val tokenToSave = issuedToken ?: prefsStore.loadSavedHost()?.token
            if (!tokenToSave.isNullOrBlank()) {
                val saved = SavedHost(hostId = hostId, name = hostName, lastIp = ip, wsPort = wsPort, token = tokenToSave)
                prefsStore.saveHost(saved)
                autoHealSavedHost = saved
            }
            refreshSavedHostCard()
            setStatus(
                if (paused) StatusTone.PAUSED else StatusTone.ON,
                if (paused) "$hostName (已暂停)" else "已连 $hostName",
            )
            if (currentView == ViewMode.PAIR) {
                switchToView(ViewMode.REMOTE)
            }
        }
    }

    override fun onAuthError(code: String, message: String) {
        runOnUiThread {
            pendingApprovalCard.visibility = View.GONE
            if (code == "INVALID_TOKEN") {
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
                if (paused) applyDragAction(dragMachine.forceReleaseAll())
                setStatus(
                    if (paused) StatusTone.PAUSED else StatusTone.ON,
                    if (paused) "$connectedHostName (已暂停)" else "已连 $connectedHostName",
                )
            }
        }
    }

    override fun onDraftTarget(target: DraftTarget) {
        runOnUiThread {
            if (target.isPassword) {
                tvTargetWindow.text = "密码框（禁止发送）- ${target.display}"
                tvTargetWindow.setTextColor(0xFFFCA5A5.toInt())
            } else {
                tvTargetWindow.text = target.display
                tvTargetWindow.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
            }
        }
    }

    override fun onTextResult(requestId: String, status: String, message: String) {
        runOnUiThread {
            if (inflightRequestId != null && (requestId.isEmpty() || requestId == inflightRequestId)) {
                inflightRequestId = null
                btnConfirmSend.isEnabled = true
                btnConfirmSend.alpha = 1f
            }
            if (status == "sent") {
                etDraft.setText("")
                tvDraftFeedback.text = message.ifBlank { "已发送，请查看电脑。" }
                tvDraftFeedback.setTextColor(0xFFBBF7D0.toInt())
                tvDraftFeedback.visibility = View.VISIBLE
                uiScope.launch {
                    delay(600)
                    if (currentView == ViewMode.DRAFT && etDraft.text.isNullOrEmpty()) {
                        hideKeyboard()
                        switchToView(ViewMode.REMOTE)
                    }
                }
            } else {
                showDraftFeedback(message.ifBlank { "未发送，草稿已保留。" }, isError = status != "window_changed")
            }
        }
    }

    override fun onDisconnected(reason: String) {
        runOnUiThread {
            dragMachine.forceReleaseAll()
            updateRemoteVisuals()
            if (inflightRequestId != null) {
                inflightRequestId = null
                btnConfirmSend.isEnabled = true
                btnConfirmSend.alpha = 1f
                showDraftFeedback("连接中断，发送结果未确认。请先查看电脑再决定是否重发（不会自动补发）。", isError = true)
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
        gyroController.stop()
        remoteClient.destroy()
        uiScope.cancel()
    }
}
