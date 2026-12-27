package com.airremote

import com.airremote.input.DraftSessionManager
import com.airremote.input.DragAction
import com.airremote.input.DragOwner
import com.airremote.input.DragStateMachine
import com.airremote.input.SubmitResultAction
import com.airremote.input.TargetLockStatus
import com.airremote.model.DraftTarget
import com.airremote.net.OrderedCommandSender
import com.airremote.ui.TouchpadGestureProcessor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DraftAndInputSafetyTest {

    // -------------------------------------------------------------------------
    // Requirement 1 & 2: Dual-end draft target locking & safe draft clearing
    // -------------------------------------------------------------------------

    @Test
    fun draftManagerBlocksBeforeValidAckAndIgnoresStaleOrWrongSessionTargets() {
        val dm = DraftSessionManager()
        dm.onSessionConnected("sess_A")

        // Before draft_begin ack -> cannot submit
        assertFalse(dm.canSubmit(isConnected = true, hostPaused = false))

        // Start locking (refreshing) -> still cannot submit
        val bg1 = dm.beginLock()
        assertFalse(dm.canSubmit(isConnected = true, hostPaused = false))

        // Start a second refresh before first ack returns
        val bg2 = dm.beginLock()

        // Delayed ack for bg1 must be IGNORED
        val staleTarget = DraftTarget(
            targetId = "tgt_1",
            beginId = bg1,
            sessionId = "sess_A",
            hwnd = 101L,
            title = "Code",
            processName = "Code.exe",
            display = "Code (Code.exe)",
            isPassword = false,
            valid = true,
        )
        assertFalse(dm.onDraftTarget(staleTarget))
        assertFalse(dm.canSubmit(isConnected = true, hostPaused = false))

        // Delayed ack from old session must be IGNORED
        val wrongSessionTarget = staleTarget.copy(beginId = bg2, sessionId = "sess_OLD")
        assertFalse(dm.onDraftTarget(wrongSessionTarget))
        assertFalse(dm.canSubmit(isConnected = true, hostPaused = false))

        // Invalid hwnd <= 0 keeps submit disabled
        val zeroHwndTarget = staleTarget.copy(beginId = bg2, hwnd = 0L, targetId = "", valid = false)
        assertTrue(dm.onDraftTarget(zeroHwndTarget))
        assertEquals(TargetLockStatus.INVALID, dm.lockState.status)
        assertFalse(dm.canSubmit(isConnected = true, hostPaused = false))

        // Password field keeps submit disabled
        val bg3 = dm.beginLock()
        val pwTarget = staleTarget.copy(beginId = bg3, isPassword = true, targetId = "", valid = false)
        assertTrue(dm.onDraftTarget(pwTarget))
        assertEquals(TargetLockStatus.INVALID, dm.lockState.status)
        assertFalse(dm.canSubmit(isConnected = true, hostPaused = false))

        // Valid target unlocks submit
        val bg4 = dm.beginLock()
        val validTarget = staleTarget.copy(beginId = bg4, targetId = "tgt_4")
        assertTrue(dm.onDraftTarget(validTarget))
        assertEquals(TargetLockStatus.LOCKED, dm.lockState.status)
        assertTrue(dm.canSubmit(isConnected = true, hostPaused = false))

        // Cancel invalidates lock
        dm.onDraftCancel()
        assertFalse(dm.canSubmit(isConnected = true, hostPaused = false))

        // Disconnect invalidates lock
        val bg5 = dm.beginLock()
        assertTrue(dm.onDraftTarget(staleTarget.copy(beginId = bg5, targetId = "tgt_5")))
        assertTrue(dm.canSubmit(isConnected = true, hostPaused = false))
        dm.onDisconnected()
        assertFalse(dm.canSubmit(isConnected = true, hostPaused = false))
    }

    @Test
    fun draftManagerClearsOnlyOnMatchingUneditedSentAndHandlesFailureTimeoutMismatch() {
        val dm = DraftSessionManager()
        dm.onSessionConnected("sess_1")

        fun lockTarget(id: String) {
            val bg = dm.beginLock()
            val ok = dm.onDraftTarget(
                DraftTarget(
                    targetId = id,
                    beginId = bg,
                    sessionId = "sess_1",
                    hwnd = 555L,
                    title = "Codex",
                    processName = "Code.exe",
                    display = "Codex",
                    isPassword = false,
                    valid = true,
                )
            )
            assertTrue(ok)
        }

        // Case 1: Matching requestId, unedited draft -> SENT_CLEAR_DRAFT, and target invalidated after submit
        lockTarget("tgt_1")
        val sub1 = dm.startSubmit("req_1", "hello world", isConnected = true, hostPaused = false)
        assertNotNull(sub1)
        assertFalse(dm.canSubmit(isConnected = true, hostPaused = false))

        // Mismatched receipt is IGNORED (does not unlock inflight or clear draft)
        val ignored = dm.onTextResult("req_OTHER", "sent", "stale", "hello world")
        assertEquals(SubmitResultAction.IGNORED, ignored.action)
        assertNotNull(dm.inflight)

        val d1 = dm.onTextResult("req_1", "sent", "ok", "hello world")
        assertEquals(SubmitResultAction.SENT_CLEAR_DRAFT, d1.action)
        assertNull(dm.inflight)
        assertFalse(dm.canSubmit(isConnected = true, hostPaused = false)) // already submitted -> must re-lock

        // Case 2: User keeps editing draft while inflight -> SENT_KEEP_EDITED_DRAFT (do NOT clear!)
        lockTarget("tgt_2")
        assertNotNull(dm.startSubmit("req_2", "first sentence", isConnected = true, hostPaused = false))
        dm.onDraftTextChanged()
        val d2 = dm.onTextResult("req_2", "sent", "ok", "first sentence + more edits")
        assertEquals(SubmitResultAction.SENT_KEEP_EDITED_DRAFT, d2.action)

        // Case 3: Failure status (window_changed / input_failed / clipboard_protected) -> keeps draft
        lockTarget("tgt_3")
        assertNotNull(dm.startSubmit("req_3", "draft text", isConnected = true, hostPaused = false))
        val d3 = dm.onTextResult("req_3", "window_changed", "switched", "draft text")
        assertEquals(SubmitResultAction.FAILED_KEEP_DRAFT, d3.action)
        assertTrue(d3.targetInvalidated)
        assertFalse(dm.canSubmit(isConnected = true, hostPaused = false))

        // Case 4: send=false immediate failure -> clears inflight, keeps draft, no auto-retry
        lockTarget("tgt_4")
        assertNotNull(dm.startSubmit("req_4", "keep me", isConnected = true, hostPaused = false))
        assertTrue(dm.onSendImmediateFailure("req_4"))
        assertNull(dm.inflight)

        // Case 5: Timeout -> clears inflight, invalidates target, keeps draft
        lockTarget("tgt_5")
        assertNotNull(dm.startSubmit("req_5", "unknown outcome", isConnected = true, hostPaused = false))
        assertTrue(dm.onSubmitTimeout("req_5"))
        assertNull(dm.inflight)
        assertFalse(dm.canSubmit(isConnected = true, hostPaused = false))
    }

    // -------------------------------------------------------------------------
    // Requirement 2: Ordered sequence allocation, action sending & move flush
    // -------------------------------------------------------------------------

    @Test
    fun orderedCommandSenderMaintainsStrictSeqOrderUnderConcurrencyAndSendFalse() {
        val sender = OrderedCommandSender()
        val captured = Collections.synchronizedList(mutableListOf<JSONObject>())
        var failNext = false

        sender.activate { raw ->
            if (failNext) {
                failNext = false
                false
            } else {
                captured.add(JSONObject(raw))
                true
            }
        }

        // Move queued before button MUST flush before button with strictly increasing seq
        sender.queueMove(4, -3)
        sender.queueMove(6, 5)
        assertTrue(sender.sendOrdered(JSONObject().put("type", "btn").put("button", "left").put("action", "down"), flushMovesFirst = true))

        assertEquals(2, captured.size)
        assertEquals("move", captured[0].getString("type"))
        assertEquals(10, captured[0].getInt("dx"))
        assertEquals(2, captured[0].getInt("dy"))
        assertEquals(1L, captured[0].getLong("seq"))
        assertEquals("btn", captured[1].getString("type"))
        assertEquals(2L, captured[1].getLong("seq"))

        // send=false propagates false and does not skip sequence number
        failNext = true
        assertFalse(sender.sendOrdered(JSONObject().put("type", "text_submit").put("requestId", "r1")))
        assertTrue(sender.sendOrdered(JSONObject().put("type", "ping")))
        assertEquals(3L, captured.last().getLong("seq"))

        // Concurrent stress test across threads -> captured seqs must be strictly 1..N
        captured.clear()
        sender.activate { raw ->
            captured.add(JSONObject(raw))
            true
        }
        val pool = Executors.newFixedThreadPool(4)
        val latch = CountDownLatch(4)
        for (t in 0 until 4) {
            pool.submit {
                try {
                    for (i in 0 until 50) {
                        sender.queueMove(1, 1)
                        if (i % 5 == 0) {
                            sender.sendOrdered(JSONObject().put("type", "btn").put("button", "left").put("action", "down"), flushMovesFirst = true)
                        } else {
                            sender.flushPendingMoves()
                        }
                    }
                } finally {
                    latch.countDown()
                }
            }
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        pool.shutdownNow()

        assertTrue(captured.isNotEmpty())
        for (i in captured.indices) {
            assertEquals((i + 1).toLong(), captured[i].getLong("seq"))
        }
    }

    // -------------------------------------------------------------------------
    // Requirement 4: Touchpad slow move, return-to-origin, 2-finger scroll, taps
    // -------------------------------------------------------------------------

    @Test
    fun touchpadPreventsSpuriousClickOnSlow10x2pxMoveReturnToOriginAndTwoFingerScroll() {
        var leftTaps = 0
        var rightTaps = 0
        val moves = mutableListOf<Pair<Int, Int>>()
        val scrolls = mutableListOf<Int>()

        // Realistic xxhdpi touch slop (24px) - must still suppress tap after 10 * 2px = 20px in 175ms!
        val tp = TouchpadGestureProcessor(
            touchSlopPx = 24f,
            sensitivityProvider = { 1.5f },
            onMove = { dx, dy -> moves.add(dx to dy) },
            onScroll = { d -> scrolls.add(d) },
            onLeftTap = { leftTaps++ },
            onRightTap = { rightTaps++ },
        )

        // 1. 10 slow steps of 2px each in 175ms -> cursor moves, ZERO tap
        tp.onDown(100f, 100f, 1000L)
        for (step in 1..10) {
            tp.onMove(100f + step * 2f, 100f, pointerCount = 1)
        }
        tp.onUp(1175L)
        assertTrue(moves.isNotEmpty())
        assertEquals(0, leftTaps)
        assertEquals(0, rightTaps)

        // 2. Move out 10px then return 10px back to exact origin within 150ms -> ZERO tap
        tp.onDown(200f, 200f, 2000L)
        tp.onMove(210f, 200f, pointerCount = 1)
        tp.onMove(200f, 200f, pointerCount = 1)
        tp.onUp(2150L)
        assertEquals(0, leftTaps)

        // 3. Two-finger scroll (10 * 2px in 175ms) -> emits scroll, ZERO right/left tap
        tp.onDown(100f, 100f, 3000L)
        tp.onPointerDown(150f, 100f, pointerCount = 2)
        for (step in 1..10) {
            tp.onMove(150f, 100f + step * 2f, pointerCount = 2)
        }
        tp.onPointerUp(100f, 120f)
        tp.onUp(3175L)
        assertTrue(scrolls.isNotEmpty())
        assertEquals(0, leftTaps)
        assertEquals(0, rightTaps)

        // 4. Quick single-finger tap with slight 3px jitter -> fires left tap
        tp.onDown(300f, 300f, 4000L)
        tp.onMove(302f, 301f, pointerCount = 1)
        tp.onUp(4090L)
        assertEquals(1, leftTaps)
        assertEquals(0, rightTaps)

        // 5. Quick two-finger tap (second finger lands 200px away, tiny 2px jitter) -> fires right tap
        tp.onDown(100f, 100f, 5000L)
        tp.onPointerDown(200f, 100f, pointerCount = 2)
        tp.onMove(201f, 101f, pointerCount = 2)
        tp.onPointerUp(101f, 101f)
        tp.onUp(5110L)
        assertEquals(1, leftTaps)
        assertEquals(1, rightTaps)
    }

    // -------------------------------------------------------------------------
    // Requirement 5: Full button release even when ONLY right button is pressed
    // -------------------------------------------------------------------------

    @Test
    fun dragStateMachineReleasesRightOnlyButtonAndPreservesLeftSingleOwner() {
        val sm = DragStateMachine()

        // Volume Up (right-only) pressed -> forceReleaseAll must emit SEND_RELEASE_ALL
        assertEquals(DragAction.SEND_RIGHT_DOWN, sm.onVolumeUpPressed(repeatCount = 0))
        assertEquals(DragAction.NONE, sm.onVolumeUpPressed(repeatCount = 1))
        assertTrue(sm.isRightPressed)
        assertFalse(sm.isDragging)
        assertEquals(DragAction.SEND_RELEASE_ALL, sm.forceReleaseAll())
        assertFalse(sm.isRightPressed)
        assertFalse(sm.hasAnyPressedButton)
        // Releasing after forced release / reconnect must NOT emit stray events
        assertEquals(DragAction.NONE, sm.onVolumeUpReleased())

        // Screen right pressed alone -> forceReleaseAll emits SEND_RELEASE_ALL
        assertEquals(DragAction.SEND_RIGHT_DOWN, sm.onScreenRightDown())
        assertEquals(DragAction.SEND_RELEASE_ALL, sm.forceReleaseAll())
        assertEquals(DragAction.NONE, sm.onScreenRightUp())

        // Left single-owner remains isolated even when right is pressed & released simultaneously
        assertEquals(DragAction.SEND_LEFT_DOWN, sm.onVolumeDownPressed(repeatCount = 0))
        assertEquals(DragAction.SEND_RIGHT_DOWN, sm.onScreenRightDown())
        assertEquals(DragAction.NONE, sm.onScreenLeftDown())
        assertEquals(DragAction.NONE, sm.onScreenLeftUp())
        assertEquals(DragOwner.VOLUME_DOWN, sm.owner)
        assertEquals(DragAction.SEND_RIGHT_UP, sm.onScreenRightUp())
        assertEquals(DragOwner.VOLUME_DOWN, sm.owner)
        assertEquals(DragAction.SEND_LEFT_UP, sm.onVolumeDownReleased())
        assertFalse(sm.hasAnyPressedButton)
    }
}
