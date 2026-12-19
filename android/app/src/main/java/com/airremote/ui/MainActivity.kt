package com.airremote.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import com.airremote.android.R
import com.airremote.input.ButtonCommand
import com.airremote.input.DragStateMachine
import com.airremote.input.LeftOwner
import com.airremote.input.VolumeUpAction
import com.airremote.net.DiscoveredHost
import com.airremote.net.LanDiscovery
import com.airremote.net.Protocol
import com.airremote.net.RemoteClient
import com.airremote.net.RemoteClientListener
import com.airremote.net.ServerEvent
import com.airremote.sensor.GyroAirMouse
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity(), SensorEventListener, RemoteClientListener {

    private enum class Screen { PAIR, REMOTE, DRAFT }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var prefsStore: PrefsStore
    private lateinit var prefs: AppPrefs
    private lateinit var sensorManager: SensorManager
    private var gyroSensor: Sensor? = null
    private var gravitySensor: Sensor? = null

    private val gyroAirMouse = GyroAirMouse()
    private val dragMachine = DragStateMachine()
    private lateinit var remoteClient: RemoteClient

    private var currentScreen = Screen.PAIR
    private var hostName = ""
    private var hostPaused = false
    private var gyroEnabled = true
    private var manualGyroPaused = false
    private var sensorsRegistered = false
    private var settingsDialogOpen = false

    // Top bar
    private lateinit var statusDot: View
    private lateinit var tvStatus: TextView
    private lateinit var btnSettings: TextView
    private lateinit var btnSwitchView: TextView

    // Screens
    private lateinit var pairView: View
    private lateinit var remoteView: View
    private lateinit var draftView: View

    // Pair UI
    private lateinit var btnScan: TextView
    private lateinit var tvScanHint: TextView
    private lateinit var discoveredContainer: LinearLayout
    private lateinit var etHostIp: EditText
    private lateinit var etPort: EditText
    private lateinit var etDeviceName: EditText
    private lateinit var etPin: EditText
    private lateinit var tvPairError: TextView
    private lateinit var btnConnect: Button
    private lateinit var btnUseUsbLocal: TextView

    // Remote UI
    private lateinit var btnGyroToggle: TextView
    private lateinit var btnPauseRecenter: TextView
    private lateinit var btnCalibrate: TextView
    private lateinit var touchpadView: TouchpadView
    private lateinit var tvPadStatus: TextView
    private lateinit var tvPadHint: TextView
    private lateinit var scrollStripView: ScrollStripView
    private lateinit var btnLeft: LinearLayout
    private lateinit var tvLeftSub: TextView
    private lateinit var btnDragLock: TextView
    private lateinit var btnRight: TextView

    // Draft UI
    private lateinit var targetBanner: LinearLayout
    private lateinit var tvTargetWindow: TextView
    private lateinit var btnRefreshTarget: TextView
    private lateinit var etDraft: EditText
    private lateinit var modeEnter: TextView
    private lateinit var modeCtrlEnter: TextView
    private lateinit var modePasteOnly: TextView
    private lateinit var tvDraftFeedback: TextView
    private lateinit var btnClearDraft: TextView
    private lateinit var btnBackRemote: TextView
    private lateinit var btnConfirmSend: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefsStore = PrefsStore(this)
        prefs = prefsStore.load()
        gyroAirMouse.config = prefs.toGyroConfig()

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        gyroSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        gravitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)

        remoteClient = RemoteClient(this)

        bindViews()
        setupListeners()
        applyPrefsToUi()

        if (prefs.token.isNotEmpty() && prefs.hostIp.isNotEmpty()) {
            showScreen(Screen.REMOTE)
            remoteClient.connectWithToken(prefs.hostIp, prefs.hostPort, prefs.token)
        } else {
            showScreen(Screen.PAIR)
            scanLanHosts()
        }
    }

    override fun onResume() {
        super.onResume()
        if (currentScreen == Screen.REMOTE) {
            setKeepScreenOn(true)
            registerSensors()
        }
    }

    override fun onPause() {
        super.onPause()
        safeReleaseInputs()
        unregisterSensors()
        setKeepScreenOn(false)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus && !settingsDialogOpen) {
            safeReleaseInputs()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        safeReleaseInputs()
        unregisterSensors()
        remoteClient.disconnect(clearReconnect = true)
        uiScope.cancel()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // Intercept physical volume keys ONLY on the active Remote screen (not on Pair, Draft, or Settings).
        if (currentScreen == Screen.REMOTE && !settingsDialogOpen) {
            val isDown = event.action == KeyEvent.ACTION_DOWN
            val isUp = event.action == KeyEvent.ACTION_UP
            if (isDown || isUp) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_VOLUME_DOWN -> {
                        val cmds = dragMachine.onVolumeDown(isDown, event.repeatCount)
                        remoteClient.sendButtonCommands(cmds)
                        updateRemoteVisuals()
                        return true
                    }
                    KeyEvent.KEYCODE_VOLUME_UP -> {
                        val cmds = dragMachine.onVolumeUp(isDown, event.repeatCount, prefs.volumeUpAction)
                        remoteClient.sendButtonCommands(cmds)
                        if (prefs.volumeUpAction == VolumeUpAction.HOLD_PAUSE_GYRO) {
                            gyroAirMouse.resetMotionState()
                        }
                        updateRemoteVisuals()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun bindViews() {
        statusDot = findViewById(R.id.statusDot)
        tvStatus = findViewById(R.id.tvStatus)
        btnSettings = findViewById(R.id.btnSettings)
        btnSwitchView = findViewById(R.id.btnSwitchView)

        pairView = findViewById(R.id.pairView)
        remoteView = findViewById(R.id.remoteView)
        draftView = findViewById(R.id.draftView)

        btnScan = findViewById(R.id.btnScan)
        tvScanHint = findViewById(R.id.tvScanHint)
        discoveredContainer = findViewById(R.id.discoveredContainer)
        etHostIp = findViewById(R.id.etHostIp)
        etPort = findViewById(R.id.etPort)
        etDeviceName = findViewById(R.id.etDeviceName)
        etPin = findViewById(R.id.etPin)
        tvPairError = findViewById(R.id.tvPairError)
        btnConnect = findViewById(R.id.btnConnect)
        btnUseUsbLocal = findViewById(R.id.btnUseUsbLocal)

        btnGyroToggle = findViewById(R.id.btnGyroToggle)
        btnPauseRecenter = findViewById(R.id.btnPauseRecenter)
        btnCalibrate = findViewById(R.id.btnCalibrate)
        touchpadView = findViewById(R.id.touchpadView)
        tvPadStatus = findViewById(R.id.tvPadStatus)
        tvPadHint = findViewById(R.id.tvPadHint)
        scrollStripView = findViewById(R.id.scrollStripView)
        btnLeft = findViewById(R.id.btnLeft)
        tvLeftSub = findViewById(R.id.tvLeftSub)
        btnDragLock = findViewById(R.id.btnDragLock)
        btnRight = findViewById(R.id.btnRight)

        targetBanner = findViewById(R.id.targetBanner)
        tvTargetWindow = findViewById(R.id.tvTargetWindow)
        btnRefreshTarget = findViewById(R.id.btnRefreshTarget)
        etDraft = findViewById(R.id.etDraft)
        modeEnter = findViewById(R.id.modeEnter)
        modeCtrlEnter = findViewById(R.id.modeCtrlEnter)
        modePasteOnly = findViewById(R.id.modePasteOnly)
        tvDraftFeedback = findViewById(R.id.tvDraftFeedback)
        btnClearDraft = findViewById(R.id.btnClearDraft)
        btnBackRemote = findViewById(R.id.btnBackRemote)
        btnConfirmSend = findViewById(R.id.btnConfirmSend)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupListeners() {
        btnSettings.setOnClickListener { openSettingsDialog() }
        btnSwitchView.setOnClickListener {
            when (currentScreen) {
                Screen.REMOTE -> showScreen(Screen.DRAFT)
                Screen.DRAFT -> {
                    remoteClient.sendDraftCancel()
                    showScreen(Screen.REMOTE)
                }
                Screen.PAIR -> Unit
            }
        }

        // Pair screen
        btnScan.setOnClickListener { scanLanHosts() }
        btnUseUsbLocal.setOnClickListener {
            etHostIp.setText("127.0.0.1")
            etPort.setText(Protocol.DEFAULT_WS_PORT.toString())
            tvPairError.visibility = View.GONE
        }
        btnConnect.setOnClickListener { attemptPairConnect() }
        etPin.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                attemptPairConnect()
                true
            } else {
                false
            }
        }

        // Remote top quick toggles
        btnGyroToggle.setOnClickListener {
            gyroEnabled = !gyroEnabled
            gyroAirMouse.resetMotionState()
            updateRemoteVisuals()
        }
        btnPauseRecenter.setOnClickListener {
            manualGyroPaused = !manualGyroPaused
            gyroAirMouse.resetMotionState()
            updateRemoteVisuals()
        }
        btnCalibrate.setOnClickListener { startCalibration() }

        // Touchpad & Scroll Strip
        touchpadView.onMoveDelta = { dx, dy ->
            remoteClient.queueMove(dx, dy)
        }
        touchpadView.onScrollDelta = { delta ->
            remoteClient.sendScroll(delta)
        }
        touchpadView.onSingleTap = {
            if (!dragMachine.isLeftHeld) {
                remoteClient.sendButtonCommands(
                    listOf(
                        ButtonCommand.Button("left", "down"),
                        ButtonCommand.Button("left", "up"),
                    ),
                )
            }
        }
        touchpadView.onTwoFingerTap = {
            if (!dragMachine.isRightHeld) {
                remoteClient.sendButtonCommands(
                    listOf(
                        ButtonCommand.Button("right", "down"),
                        ButtonCommand.Button("right", "up"),
                    ),
                )
            }
        }
        scrollStripView.onScrollDelta = { delta ->
            remoteClient.sendScroll(delta)
        }

        // Bottom mouse buttons
        btnLeft.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    remoteClient.sendButtonCommands(dragMachine.onScreenLeft(true))
                    updateRemoteVisuals()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    remoteClient.sendButtonCommands(dragMachine.onScreenLeft(false))
                    updateRemoteVisuals()
                    true
                }
                else -> true
            }
        }

        btnDragLock.setOnClickListener {
            remoteClient.sendButtonCommands(dragMachine.onToggleDragLock())
            updateRemoteVisuals()
        }

        btnRight.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    remoteClient.sendButtonCommands(dragMachine.onScreenRight(true))
                    updateRemoteVisuals()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    remoteClient.sendButtonCommands(dragMachine.onScreenRight(false))
                    updateRemoteVisuals()
                    true
                }
                else -> true
            }
        }

        // Draft screen
        btnRefreshTarget.setOnClickListener {
            tvTargetWindow.text = "刷新中..."
            remoteClient.sendDraftBegin()
        }
        // Prevent IME action keys from ever accidentally submitting
        etDraft.setOnEditorActionListener { _, actionId, _ ->
            actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_GO
        }
        modeEnter.setOnClickListener { setSubmitMode("enter") }
        modeCtrlEnter.setOnClickListener { setSubmitMode("ctrl_enter") }
        modePasteOnly.setOnClickListener { setSubmitMode("paste_only") }

        btnClearDraft.setOnClickListener {
            etDraft.setText("")
            hideDraftFeedback()
        }
        btnBackRemote.setOnClickListener {
            remoteClient.sendDraftCancel()
            showScreen(Screen.REMOTE)
        }
        btnConfirmSend.setOnClickListener { submitDraft() }
    }

    private fun applyPrefsToUi() {
        etHostIp.setText(prefs.hostIp)
        etPort.setText(prefs.hostPort.toString())
        etDeviceName.setText(prefs.deviceName)
        touchpadView.touchSensitivity = prefs.touchSensitivity
        updateSubmitModePills()
        updateRemoteVisuals()
    }

    private fun setSubmitMode(mode: String) {
        prefs = prefs.copy(submitMode = mode)
        prefsStore.save(prefs)
        updateSubmitModePills()
    }

    private fun updateSubmitModePills() {
        modeEnter.setBackgroundResource(
            if (prefs.submitMode == "enter") R.drawable.bg_pill_active else R.drawable.bg_pill,
        )
        modeCtrlEnter.setBackgroundResource(
            if (prefs.submitMode == "ctrl_enter") R.drawable.bg_pill_active else R.drawable.bg_pill,
        )
        modePasteOnly.setBackgroundResource(
            if (prefs.submitMode == "paste_only") R.drawable.bg_pill_active else R.drawable.bg_pill,
        )
    }

    private fun showScreen(screen: Screen) {
        currentScreen = screen
        pairView.visibility = if (screen == Screen.PAIR) View.VISIBLE else View.GONE
        remoteView.visibility = if (screen == Screen.REMOTE) View.VISIBLE else View.GONE
        draftView.visibility = if (screen == Screen.DRAFT) View.VISIBLE else View.GONE

        btnSwitchView.visibility = if (screen == Screen.PAIR) View.INVISIBLE else View.VISIBLE
        btnSwitchView.text = if (screen == Screen.DRAFT) "返回遥控" else "语音草稿"

        if (screen == Screen.REMOTE) {
            hideKeyboard()
            gyroAirMouse.resetMotionState()
            setKeepScreenOn(true)
            registerSensors()
            updateRemoteVisuals()
        } else {
            safeReleaseInputs()
            unregisterSensors()
            setKeepScreenOn(false)
            if (screen == Screen.DRAFT) {
                hideDraftFeedback()
                tvTargetWindow.text = "正在读取电脑前台窗口..."
                targetBanner.setBackgroundResource(R.drawable.bg_card)
                remoteClient.sendDraftBegin()
                etDraft.requestFocus()
            } else {
                hideKeyboard()
            }
        }
    }

    private fun setKeepScreenOn(on: Boolean) {
        if (on) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun registerSensors() {
        if (sensorsRegistered) return
        gyroSensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        gravitySensor?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        sensorsRegistered = true
        gyroAirMouse.resetMotionState()
    }

    private fun unregisterSensors() {
        if (!sensorsRegistered) return
        sensorManager.unregisterListener(this)
        sensorsRegistered = false
        gyroAirMouse.resetMotionState()
    }

    private fun safeReleaseInputs() {
        val cmds = dragMachine.forceReleaseAll()
        if (cmds.isNotEmpty()) {
            remoteClient.sendButtonCommands(cmds)
        }
        gyroAirMouse.resetMotionState()
        updateRemoteVisuals()
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GRAVITY -> {
                gyroAirMouse.updateGravity(event.values[0], event.values[1], event.values[2])
            }
            Sensor.TYPE_GYROSCOPE -> {
                val effectivePaused = manualGyroPaused || dragMachine.volumePauseActive || hostPaused
                val delta = gyroAirMouse.onGyroSample(
                    gxRad = event.values[0],
                    gyRad = event.values[1],
                    gzRad = event.values[2],
                    timestampNs = event.timestamp,
                    enabled = gyroEnabled && currentScreen == Screen.REMOTE && remoteClient.isConnectedAndAuth,
                    paused = effectivePaused,
                    isDragging = dragMachine.isLeftHeld,
                )
                if (delta.dx != 0 || delta.dy != 0) {
                    remoteClient.queueMove(delta.dx, delta.dy)
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun startCalibration() {
        if (gyroAirMouse.isCalibrating) return
        btnCalibrate.text = "请放稳..."
        btnCalibrate.setBackgroundResource(R.drawable.bg_pill_warn)
        gyroAirMouse.startCalibration {
            runOnUiThread {
                btnCalibrate.text = "已校准 ✓"
                btnCalibrate.setBackgroundResource(R.drawable.bg_pill_active)
                mainHandler.postDelayed({
                    btnCalibrate.text = "静止校准"
                    btnCalibrate.setBackgroundResource(R.drawable.bg_pill)
                }, 1200)
            }
        }
    }

    private fun scanLanHosts() {
        btnScan.text = "扫描中..."
        btnScan.isEnabled = false
        tvScanHint.text = "正在扫描局域网内的 AirRemote 电脑..."
        discoveredContainer.removeAllViews()

        uiScope.launch {
            val hosts = LanDiscovery.discover()
            btnScan.text = "重新扫描"
            btnScan.isEnabled = true
            renderDiscoveredHosts(hosts)
        }
    }

    private fun renderDiscoveredHosts(hosts: List<DiscoveredHost>) {
        discoveredContainer.removeAllViews()
        if (hosts.isEmpty()) {
            tvScanHint.text = "暂未发现局域网电脑。请确认电脑已启动 start.ps1 且在同一 Wi-Fi，或手动填写 IP。"
            return
        }
        tvScanHint.text = "发现 ${hosts.size} 台电脑，点击自动填充 IP："
        for (host in hosts) {
            val item = TextView(this).apply {
                text = "${host.name}   (${host.primaryIp}:${host.wsPort})"
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                textSize = 14f
                setPadding(32, 26, 32, 26)
                setBackgroundResource(R.drawable.bg_pill_active)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = 12 }
                layoutParams = lp
                setOnClickListener {
                    etHostIp.setText(host.primaryIp)
                    etPort.setText(host.wsPort.toString())
                    etPin.requestFocus()
                }
            }
            discoveredContainer.addView(item)
        }
        if (etHostIp.text.isNullOrBlank()) {
            etHostIp.setText(hosts.first().primaryIp)
            etPort.setText(hosts.first().wsPort.toString())
        }
    }

    private fun attemptPairConnect() {
        val host = etHostIp.text.toString().trim()
        val port = etPort.text.toString().trim().toIntOrNull() ?: Protocol.DEFAULT_WS_PORT
        val name = etDeviceName.text.toString().trim().ifEmpty { AppPrefs.defaultDeviceName() }
        val pin = etPin.text.toString().trim()

        if (host.isEmpty()) {
            showPairError("请先点击上方发现的电脑，或手动输入电脑局域网 IP。")
            return
        }
        if (!pin.matches(Regex("^\\d{4}$"))) {
            showPairError("请输入电脑端显示的 4 位数字配对码。")
            return
        }

        tvPairError.visibility = View.GONE
        prefs = prefs.copy(hostIp = host, hostPort = port, deviceName = name)
        prefsStore.save(prefs)
        remoteClient.connectWithPin(host, port, pin, name)
    }

    private fun showPairError(msg: String) {
        tvPairError.text = msg
        tvPairError.visibility = View.VISIBLE
    }

    private fun submitDraft() {
        if (remoteClient.inflightRequestId != null) return
        // Commit any pending IME composing text before reading the final text.
        etDraft.clearComposingText()
        val text = etDraft.text?.toString().orEmpty()
        if (text.isBlank()) {
            showDraftFeedback(isWarn = true, message = "草稿为空，请先语音听写或输入内容。")
            return
        }
        if (!remoteClient.isConnectedAndAuth) {
            showDraftFeedback(isWarn = true, message = "当前未连接电脑，草稿已安全保留。")
            return
        }
        hideDraftFeedback()
        val reqId = remoteClient.submitDraftText(text, prefs.submitMode)
        if (reqId == null) {
            showDraftFeedback(isWarn = true, message = "发送失败，请检查网络连接（草稿已保留）。")
            return
        }
        btnConfirmSend.isEnabled = false
        btnConfirmSend.text = "发送中..."
    }

    private fun showDraftFeedback(isWarn: Boolean, message: String) {
        tvDraftFeedback.text = message
        tvDraftFeedback.setBackgroundResource(
            if (isWarn) R.drawable.bg_pill_warn else R.drawable.bg_pill_active,
        )
        tvDraftFeedback.visibility = View.VISIBLE
    }

    private fun hideDraftFeedback() {
        tvDraftFeedback.visibility = View.GONE
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        currentFocus?.windowToken?.let { imm?.hideSoftInputFromWindow(it, 0) }
    }

    private fun updateStatusHeader(dotColorRes: Int, text: String) {
        val bg = statusDot.background as? GradientDrawable
        bg?.setColor(ContextCompat.getColor(this, dotColorRes))
        tvStatus.text = text
    }

    private fun updateRemoteVisuals() {
        btnGyroToggle.text = if (gyroEnabled) "体感：开" else "体感：关"
        btnGyroToggle.setBackgroundResource(
            if (gyroEnabled) R.drawable.bg_pill_active else R.drawable.bg_pill,
        )

        val pausedNow = manualGyroPaused || dragMachine.volumePauseActive
        btnPauseRecenter.text = if (manualGyroPaused) "恢复体感" else "暂停 / 回正"
        btnPauseRecenter.setBackgroundResource(
            if (pausedNow) R.drawable.bg_pill_warn else R.drawable.bg_pill,
        )

        btnLeft.setBackgroundResource(
            if (dragMachine.leftOwner == LeftOwner.SCREEN_LEFT || dragMachine.leftOwner == LeftOwner.VOLUME_DOWN) {
                R.drawable.bg_pill_active
            } else {
                R.drawable.bg_pill
            },
        )
        btnDragLock.setBackgroundResource(
            if (dragMachine.leftOwner == LeftOwner.DRAG_LOCK) R.drawable.bg_pill_warn else R.drawable.bg_pill,
        )
        btnDragLock.text = if (dragMachine.leftOwner == LeftOwner.DRAG_LOCK) "松开\n拖拽" else "锁定\n拖拽"
        btnRight.setBackgroundResource(
            if (dragMachine.isRightHeld) R.drawable.bg_pill_active else R.drawable.bg_pill,
        )

        val volUpDesc = if (prefs.volumeUpAction == VolumeUpAction.RIGHT_CLICK) {
            "物理音量加：右键（可在调参改为回正）"
        } else {
            "物理音量加：按住暂停体感回正"
        }
        tvPadHint.text = "物理音量减：左键 / 长按拖拽\n$volUpDesc\n轻点触控板：左键 · 双指轻点：右键"

        when {
            dragMachine.isLeftHeld -> {
                touchpadView.setBackgroundResource(R.drawable.bg_pill_active)
                val ownerTag = when (dragMachine.leftOwner) {
                    LeftOwner.VOLUME_DOWN -> "音量减"
                    LeftOwner.DRAG_LOCK -> "拖拽锁定"
                    else -> "屏幕左键"
                }
                tvPadStatus.text = "拖拽中（$ownerTag · 自动降速防抖）"
                tvLeftSub.text = "松开即放下目标"
            }
            !gyroEnabled -> {
                touchpadView.setBackgroundResource(R.drawable.bg_card)
                tvPadStatus.text = "纯触控板模式 · 单指滑动控鼠"
                tvLeftSub.text = "按住期间自动降速防抖"
            }
            pausedNow -> {
                touchpadView.setBackgroundResource(R.drawable.bg_pill_warn)
                tvPadStatus.text = "体感已暂停 · 可自由回正手腕"
                tvLeftSub.text = "恢复后从当前位置平滑续接"
            }
            else -> {
                touchpadView.setBackgroundResource(R.drawable.bg_card)
                tvPadStatus.text = "空鼠就绪 · 单指滑屏可微调"
                tvLeftSub.text = "按住期间自动降速防抖"
            }
        }
    }

    private fun openSettingsDialog() {
        settingsDialogOpen = true
        val dialog = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.dialog_settings, null)
        dialog.setContentView(view)

        val tvSensLabel = view.findViewById<TextView>(R.id.tvSensLabel)
        val sbSensitivity = view.findViewById<SeekBar>(R.id.sbSensitivity)
        val tvDampingLabel = view.findViewById<TextView>(R.id.tvDampingLabel)
        val sbDamping = view.findViewById<SeekBar>(R.id.sbDamping)
        val tvDeadzoneLabel = view.findViewById<TextView>(R.id.tvDeadzoneLabel)
        val sbDeadzone = view.findViewById<SeekBar>(R.id.sbDeadzone)
        val tvTouchLabel = view.findViewById<TextView>(R.id.tvTouchLabel)
        val sbTouchSens = view.findViewById<SeekBar>(R.id.sbTouchSens)
        val swGravityProj = view.findViewById<SwitchCompat>(R.id.swGravityProj)
        val swInvertX = view.findViewById<SwitchCompat>(R.id.swInvertX)
        val swInvertY = view.findViewById<SwitchCompat>(R.id.swInvertY)
        val swVolUpPause = view.findViewById<SwitchCompat>(R.id.swVolUpPause)
        val tvTelemetry = view.findViewById<TextView>(R.id.tvTelemetry)
        val btnForgetToken = view.findViewById<Button>(R.id.btnForgetToken)

        fun refreshLabels() {
            tvSensLabel.text = String.format(Locale.US, "空鼠灵敏度：%.2fx", prefs.sensitivity)
            tvDampingLabel.text = String.format(Locale.US, "拖拽降速防抖：%.2fx", prefs.dragDamping)
            tvDeadzoneLabel.text = String.format(Locale.US, "死区过滤：%.1f deg/s", prefs.deadzoneDegPerSec)
            tvTouchLabel.text = String.format(Locale.US, "触控板灵敏度：%.2fx", prefs.touchSensitivity)
        }

        sbSensitivity.progress = ((prefs.sensitivity - 0.4f) * 100).toInt().coerceIn(0, 260)
        sbDamping.progress = ((prefs.dragDamping - 0.2f) * 100).toInt().coerceIn(0, 80)
        sbDeadzone.progress = (prefs.deadzoneDegPerSec * 10).toInt().coerceIn(0, 50)
        sbTouchSens.progress = ((prefs.touchSensitivity - 0.6f) * 100).toInt().coerceIn(0, 290)
        swGravityProj.isChecked = prefs.useGravityProjection
        swInvertX.isChecked = prefs.invertX
        swInvertY.isChecked = prefs.invertY
        swVolUpPause.isChecked = prefs.volumeUpAction == VolumeUpAction.HOLD_PAUSE_GYRO
        refreshLabels()

        fun persistConfig() {
            prefsStore.save(prefs)
            gyroAirMouse.config = prefs.toGyroConfig()
            touchpadView.touchSensitivity = prefs.touchSensitivity
            updateRemoteVisuals()
        }

        sbSensitivity.setOnSeekBarChangeListener(SimpleSeekListener { p ->
            prefs = prefs.copy(sensitivity = 0.4f + p / 100f)
            refreshLabels()
            persistConfig()
        })
        sbDamping.setOnSeekBarChangeListener(SimpleSeekListener { p ->
            prefs = prefs.copy(dragDamping = 0.2f + p / 100f)
            refreshLabels()
            persistConfig()
        })
        sbDeadzone.setOnSeekBarChangeListener(SimpleSeekListener { p ->
            prefs = prefs.copy(deadzoneDegPerSec = p / 10f)
            refreshLabels()
            persistConfig()
        })
        sbTouchSens.setOnSeekBarChangeListener(SimpleSeekListener { p ->
            prefs = prefs.copy(touchSensitivity = 0.6f + p / 100f)
            refreshLabels()
            persistConfig()
        })
        swGravityProj.setOnCheckedChangeListener { _, checked ->
            prefs = prefs.copy(useGravityProjection = checked)
            persistConfig()
        }
        swInvertX.setOnCheckedChangeListener { _, checked ->
            prefs = prefs.copy(invertX = checked)
            persistConfig()
        }
        swInvertY.setOnCheckedChangeListener { _, checked ->
            prefs = prefs.copy(invertY = checked)
            persistConfig()
        }
        swVolUpPause.setOnCheckedChangeListener { _, checked ->
            prefs = prefs.copy(
                volumeUpAction = if (checked) VolumeUpAction.HOLD_PAUSE_GYRO else VolumeUpAction.RIGHT_CLICK,
            )
            persistConfig()
        }

        btnForgetToken.setOnClickListener {
            prefs = prefs.copy(token = "")
            prefsStore.save(prefs)
            remoteClient.disconnect(clearReconnect = true)
            dialog.dismiss()
            showScreen(Screen.PAIR)
            updateStatusHeader(R.color.text_secondary, "已清除配对")
            scanLanHosts()
        }

        val telemetryTask = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                val t = gyroAirMouse.latestTelemetry
                val gravTag = if (t.hasGravity) "重力正常" else "无重力传感器"
                tvTelemetry.text = String.format(
                    Locale.US,
                    "角速度: X=%.1f  Y=%.1f  Z=%.1f deg/s (%s)",
                    t.gxDeg,
                    t.gyDeg,
                    t.gzDeg,
                    gravTag,
                )
                mainHandler.postDelayed(this, 150)
            }
        }
        dialog.setOnDismissListener {
            settingsDialogOpen = false
            mainHandler.removeCallbacks(telemetryTask)
        }
        dialog.show()
        mainHandler.post(telemetryTask)
    }

    // --- RemoteClientListener callbacks (called on IO thread -> dispatch to UI thread) ---

    override fun onConnecting(host: String, port: Int) = runOnUiThread {
        updateStatusHeader(R.color.accent_amber, "正在连接 $host:$port ...")
    }

    override fun onAuthenticated(event: ServerEvent.AuthOk) = runOnUiThread {
        hostName = event.hostName
        hostPaused = event.paused
        if (event.issuedToken != null) {
            prefs = prefs.copy(token = event.issuedToken)
            prefsStore.save(prefs)
        }
        updateStatusHeader(
            if (hostPaused) R.color.accent_amber else R.color.accent_green,
            if (hostPaused) "$hostName（电脑端已暂停）" else "已连接 $hostName",
        )
        if (currentScreen == Screen.PAIR) {
            etPin.setText("")
            showScreen(Screen.REMOTE)
        } else if (currentScreen == Screen.DRAFT) {
            remoteClient.sendDraftBegin()
        }
    }

    override fun onAuthError(event: ServerEvent.AuthError) = runOnUiThread {
        if (event.code == "INVALID_TOKEN") {
            prefs = prefs.copy(token = "")
            prefsStore.save(prefs)
        }
        showScreen(Screen.PAIR)
        showPairError(event.message)
        updateStatusHeader(R.color.accent_red, "认证失败")
    }

    override fun onHostPausedChanged(paused: Boolean) = runOnUiThread {
        hostPaused = paused
        updateStatusHeader(
            if (paused) R.color.accent_amber else R.color.accent_green,
            if (paused) "$hostName（电脑端已暂停）" else "已连接 $hostName",
        )
        if (paused) {
            dragMachine.forceReleaseAll()
            updateRemoteVisuals()
        }
    }

    override fun onDraftTarget(event: ServerEvent.DraftTarget) = runOnUiThread {
        if (event.isPassword) {
            targetBanner.setBackgroundResource(R.drawable.bg_pill_warn)
            tvTargetWindow.text = "⚠ 检测到密码框（已禁止发送）- ${event.display}"
        } else {
            targetBanner.setBackgroundResource(R.drawable.bg_card)
            tvTargetWindow.text = event.display
        }
    }

    override fun onTextResult(event: ServerEvent.TextResult) = runOnUiThread {
        btnConfirmSend.isEnabled = true
        btnConfirmSend.text = "确认发送"
        when (event.status) {
            "sent" -> {
                etDraft.setText("")
                showDraftFeedback(isWarn = false, message = event.message.ifEmpty { "已发送至电脑。" })
                mainHandler.postDelayed({
                    if (currentScreen == Screen.DRAFT && etDraft.text.isNullOrEmpty()) {
                        showScreen(Screen.REMOTE)
                    }
                }, 650)
            }
            "window_changed", "password_field" -> {
                showDraftFeedback(isWarn = true, message = event.message.ifEmpty { "目标窗口变化，已保留草稿。" })
            }
            else -> {
                showDraftFeedback(isWarn = true, message = event.message.ifEmpty { "发送未完成，请查看电脑。" })
            }
        }
    }

    override fun onServerError(event: ServerEvent.Error) = runOnUiThread {
        btnConfirmSend.isEnabled = true
        btnConfirmSend.text = "确认发送"
        if (currentScreen == Screen.DRAFT) {
            showDraftFeedback(isWarn = true, message = event.message)
        }
    }

    override fun onDisconnected(hadUnconfirmedSubmit: Boolean, reason: String) = runOnUiThread {
        dragMachine.forceReleaseAll()
        updateRemoteVisuals()
        btnConfirmSend.isEnabled = true
        btnConfirmSend.text = "确认发送"
        if (hadUnconfirmedSubmit) {
            showDraftFeedback(
                isWarn = true,
                message = "连接中断，发送结果未确认。请先查看电脑再决定是否重试（绝不自动重发）。",
            )
        }
        if (currentScreen == Screen.PAIR) {
            showPairError("连接失败：$reason")
            updateStatusHeader(R.color.text_secondary, "未连接")
        } else {
            updateStatusHeader(R.color.accent_amber, "已断开，尝试重连中...")
        }
    }

    private class SimpleSeekListener(
        private val onChange: (Int) -> Unit,
    ) : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
            if (fromUser) onChange(progress)
        }
        override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
        override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
    }
}
