package com.airremote.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DragStateMachineTest {

    @Test
    fun volumeDownOwnsDragEvenWhenScreenLeftIsAccidentallyTappedAndKeyRepeats() {
        val sm = DragStateMachine()

        // Press physical volume down -> single left down
        assertEquals(
            listOf(ButtonCommand.Button("left", "down")),
            sm.onVolumeDown(isDown = true, repeatCount = 0),
        )
        assertEquals(LeftOwner.VOLUME_DOWN, sm.leftOwner)

        // OS key repeats ignored
        assertTrue(sm.onVolumeDown(isDown = true, repeatCount = 1).isEmpty())
        assertTrue(sm.onVolumeDown(isDown = true, repeatCount = 2).isEmpty())

        // Accidental touch on screen left button down + up must NOT drop volume drag
        assertTrue(sm.onScreenLeft(isDown = true).isEmpty())
        assertTrue(sm.onScreenLeft(isDown = false).isEmpty())
        assertEquals(LeftOwner.VOLUME_DOWN, sm.leftOwner)
        assertTrue(sm.isLeftHeld)

        // Releasing physical volume down emits exactly one left up
        assertEquals(
            listOf(ButtonCommand.Button("left", "up")),
            sm.onVolumeDown(isDown = false),
        )
        assertEquals(LeftOwner.NONE, sm.leftOwner)
        assertFalse(sm.isLeftHeld)
    }

    @Test
    fun dragLockAndForceReleaseAllBehaveSafely() {
        val sm = DragStateMachine()

        assertEquals(listOf(ButtonCommand.Button("left", "down")), sm.onToggleDragLock())
        assertEquals(LeftOwner.DRAG_LOCK, sm.leftOwner)

        // Tapping screen left while drag-locked unlocks it cleanly
        assertEquals(listOf(ButtonCommand.Button("left", "up")), sm.onScreenLeft(isDown = true))
        assertEquals(LeftOwner.NONE, sm.leftOwner)

        // Hold both left & right, then forceReleaseAll (e.g. entering draft / backgrounding)
        sm.onVolumeDown(isDown = true)
        sm.onVolumeUp(isDown = true, mode = VolumeUpAction.RIGHT_CLICK)
        assertTrue(sm.isLeftHeld && sm.isRightHeld)

        assertEquals(listOf(ButtonCommand.ReleaseAll), sm.forceReleaseAll())
        assertFalse(sm.isLeftHeld)
        assertFalse(sm.isRightHeld)
        // Second call when nothing held emits nothing
        assertTrue(sm.forceReleaseAll().isEmpty())
    }

    @Test
    fun volumeUpPauseModeTogglesPauseWithoutMouseClicks() {
        val sm = DragStateMachine()
        assertTrue(sm.onVolumeUp(isDown = true, mode = VolumeUpAction.HOLD_PAUSE_GYRO).isEmpty())
        assertTrue(sm.volumePauseActive)
        assertFalse(sm.isRightHeld)

        assertTrue(sm.onVolumeUp(isDown = false, mode = VolumeUpAction.HOLD_PAUSE_GYRO).isEmpty())
        assertFalse(sm.volumePauseActive)
    }
}
