package com.airremote

import com.airremote.input.DragAction
import com.airremote.input.DragOwner
import com.airremote.input.DragStateMachine
import com.airremote.model.AirMousePrefs
import com.airremote.model.HostCapabilities
import com.airremote.model.HotkeyAction
import com.airremote.model.SubmitMode
import com.airremote.net.LanDiscovery
import com.airremote.net.RemoteClient
import com.airremote.net.UpdateChecker
import com.airremote.sensor.GyroMathProcessor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AirRemoteUnitTest {

    @Test
    fun gyroCalibrationEliminatesStaticDrift() {
        val proc = GyroMathProcessor()
        val prefs = AirMousePrefs(sensitivity = 1.5f, deadzoneDegPerSec = 1.5f)
        proc.updateGravity(0f, 0f, 9.81f)

        proc.startCalibration()
        for (i in 1..20) {
            proc.onGyroSample(0.05f, -0.04f, 0.06f, i * 10_000_000L, prefs, isDragging = false)
        }
        assertTrue(proc.finishCalibration())

        var totalDx = 0
        var totalDy = 0
        for (i in 21..120) {
            val d = proc.onGyroSample(0.05f, -0.04f, 0.06f, i * 10_000_000L, prefs, isDragging = false)
            totalDx += kotlin.math.abs(d.dx)
            totalDy += kotlin.math.abs(d.dy)
        }
        assertEquals(0, totalDx)
        assertEquals(0, totalDy)
    }

    @Test
    fun gyroGravityProjectionKeepsRightWristTurnPositiveAtFlatAndUpright() {
        val prefs = AirMousePrefs(sensitivity = 1.0f, deadzoneDegPerSec = 1.0f)

        // Flat face-up: g = (0, 0, +9.8), turning right = negative wz
        val flatProc = GyroMathProcessor()
        flatProc.updateGravity(0f, 0f, 9.81f)
        flatProc.onGyroSample(0f, 0f, -0.5f, 1_000_000_000L, prefs, false)
        val dFlat = flatProc.onGyroSample(0f, 0f, -0.5f, 1_020_000_000L, prefs, false)
        assertTrue("Expected dx > 0 when turning right flat, got ${dFlat.dx}", dFlat.dx > 0)

        // Upright portrait: g = (0, +9.8, 0), turning right = negative wy
        val uprightProc = GyroMathProcessor()
        uprightProc.updateGravity(0f, 9.81f, 0f)
        uprightProc.onGyroSample(0f, -0.5f, 0f, 1_000_000_000L, prefs, false)
        val dUp = uprightProc.onGyroSample(0f, -0.5f, 0f, 1_020_000_000L, prefs, false)
        assertTrue("Expected dx > 0 when turning right upright, got ${dUp.dx}", dUp.dx > 0)
    }

    @Test
    fun gyroDragDampingReducesMovementAndPauseResetsWithoutJump() {
        val proc = GyroMathProcessor()
        val prefs = AirMousePrefs(sensitivity = 1.0f, dragDamping = 0.5f, deadzoneDegPerSec = 1.0f)
        proc.updateGravity(0f, 0f, 9.81f)

        proc.onGyroSample(0f, 0f, -0.6f, 1_000_000_000L, prefs, isDragging = false)
        val normal = proc.onGyroSample(0f, 0f, -0.6f, 1_020_000_000L, prefs, isDragging = false)

        proc.resetMotionState()
        proc.onGyroSample(0f, 0f, -0.6f, 2_000_000_000L, prefs, isDragging = true)
        val damped = proc.onGyroSample(0f, 0f, -0.6f, 2_020_000_000L, prefs, isDragging = true)

        assertTrue(normal.dx > damped.dx)
        assertTrue(damped.dx > 0)

        // Pause -> resume with large timestamp gap must not jump on first resumed sample
        proc.paused = true
        proc.onGyroSample(0f, 0f, -1.0f, 5_000_000_000L, prefs, false)
        proc.paused = false
        val firstAfterResume = proc.onGyroSample(0f, 0f, -1.0f, 6_000_000_000L, prefs, false)
        assertEquals(0, firstAfterResume.dx)
        assertEquals(0, firstAfterResume.dy)
    }

    @Test
    fun dragStateMachineFiltersVolumeRepeatsAndProtectsSingleOwner() {
        val sm = DragStateMachine()
        assertEquals(DragAction.SEND_LEFT_DOWN, sm.onVolumeDownPressed(repeatCount = 0))
        assertEquals(DragOwner.VOLUME_DOWN, sm.owner)

        // Long-press key repeat ignored
        assertEquals(DragAction.NONE, sm.onVolumeDownPressed(repeatCount = 1))
        assertEquals(DragAction.NONE, sm.onVolumeDownPressed(repeatCount = 5))

        // Accidental touch & release of screen left must NOT break volume-key drag
        assertEquals(DragAction.NONE, sm.onScreenLeftDown())
        assertEquals(DragAction.NONE, sm.onScreenLeftUp())
        assertEquals(DragOwner.VOLUME_DOWN, sm.owner)

        // Releasing original volume key releases drag
        assertEquals(DragAction.SEND_LEFT_UP, sm.onVolumeDownReleased())
        assertEquals(DragOwner.NONE, sm.owner)

        // Drag lock toggle & force release on background
        assertEquals(DragAction.SEND_LEFT_DOWN, sm.onDragLockToggle())
        assertEquals(DragOwner.DRAG_LOCK, sm.owner)
        assertEquals(DragAction.SEND_RELEASE_ALL, sm.forceReleaseAll())
        assertEquals(DragOwner.NONE, sm.owner)
    }

    @Test
    fun discoveryParserExtractsHostIdPrimaryIpAndProtocolCompatibility() {
        val v3Json = """{"service":"air-remote","protocolVersion":3,"tls":true,"serverVersion":"1.1.1","hostId":"abc12345","name":"DESKTOP-WIN11","ips":["192.168.1.100","198.18.0.1"],"wsPort":27183}"""
        val host = LanDiscovery.parseDiscoveryResponse(v3Json, "192.168.1.100")
        assertNotNull(host)
        assertEquals("abc12345", host!!.hostId)
        assertEquals("DESKTOP-WIN11", host.name)
        assertEquals("192.168.1.100", host.primaryIp)
        assertEquals(27183, host.wsPort)
        assertEquals(3, host.protocolVersion)
        assertTrue(host.tls)
        assertTrue(host.isCompatibleProtocol)

        // Legacy v1.1.0 (protocolVersion 2, plaintext) is parsed for upgrade prompt but NOT compatible
        val v2Json = """{"service":"air-remote","protocolVersion":2,"hostId":"old123","name":"OLD-PC","ips":["192.168.1.101"],"wsPort":27183}"""
        val legacyHost = LanDiscovery.parseDiscoveryResponse(v2Json, "192.168.1.101")
        assertNotNull(legacyHost)
        assertEquals(2, legacyHost!!.protocolVersion)
        assertFalse(legacyHost.isCompatibleProtocol)

        assertNull(LanDiscovery.parseDiscoveryResponse("""{"service":"other"}""", "10.0.0.2"))
    }

    @Test
    fun updateCheckerComparesVersionsAndParsesApkAsset() {
        assertTrue(UpdateChecker.isNewerVersion("v1.2.0", "1.1.0"))
        assertTrue(UpdateChecker.isNewerVersion("v1.10.0", "1.2.9"))
        assertFalse(UpdateChecker.isNewerVersion("v1.1.0", "1.1.0"))
        assertFalse(UpdateChecker.isNewerVersion("v1.0.9", "1.1.0"))

        val json = """
            {
              "tag_name": "v1.2.0",
              "html_url": "https://github.com/yaozixi79-netizen/air-remote/releases/tag/v1.2.0",
              "body": "UI polish and update checker",
              "assets": [
                {"name": "AirRemote.exe", "browser_download_url": "https://example.com/AirRemote.exe"},
                {"name": "AirRemote-android.apk", "browser_download_url": "https://example.com/AirRemote-android.apk"}
              ]
            }
        """.trimIndent()
        val rel = UpdateChecker.parseLatestReleaseJson(json)
        assertNotNull(rel)
        assertEquals("1.2.0", rel!!.version)
        assertEquals("https://example.com/AirRemote-android.apk", rel.apkDownloadUrl)
    }

    @Test
    fun capabilitiesAndSubmitModeParsingAreBackwardCompatible() {
        val obj = JSONObject("""{"capabilities":["host_state_push","hotkey","clipboard_pull",""]}""")
        val caps = RemoteClient.parseCapabilities(obj)
        assertTrue(HostCapabilities.HOTKEY in caps)
        assertTrue(HostCapabilities.CLIPBOARD_PULL in caps)
        assertTrue(HostCapabilities.HOST_STATE_PUSH in caps)
        assertEquals(3, caps.size)

        // Legacy server without capabilities field returns empty set safely
        assertTrue(RemoteClient.parseCapabilities(JSONObject("""{"type":"auth_ok"}""")).isEmpty())

        assertEquals(SubmitMode.CTRL_ENTER, SubmitMode.fromWireValue("ctrl_enter"))
        assertEquals(SubmitMode.PASTE_ONLY, SubmitMode.fromWireValue("paste_only"))
        assertEquals(SubmitMode.ENTER, SubmitMode.fromWireValue("unknown_mode"))
        assertEquals(SubmitMode.ENTER, SubmitMode.fromWireValue(null))
        assertEquals("esc", HotkeyAction.ESC.wireValue)
        assertEquals("tab", HotkeyAction.TAB.wireValue)
        assertEquals("shift_tab", HotkeyAction.SHIFT_TAB.wireValue)
        assertEquals("enter", HotkeyAction.ENTER.wireValue)
        assertFalse(HotkeyAction.TAB in HotkeyAction.TOP_BAR_ACTIONS)
        assertFalse(HotkeyAction.SHIFT_TAB in HotkeyAction.TOP_BAR_ACTIONS)
        assertFalse(HotkeyAction.ENTER in HotkeyAction.TOP_BAR_ACTIONS)
        assertTrue(HotkeyAction.ESC in HotkeyAction.TOP_BAR_ACTIONS)
    }
}
