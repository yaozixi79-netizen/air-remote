package com.airremote.input

enum class LeftOwner {
    NONE,
    VOLUME_DOWN,
    SCREEN_LEFT,
    DRAG_LOCK,
}

enum class RightOwner {
    NONE,
    VOLUME_UP,
    SCREEN_RIGHT,
}

enum class VolumeUpAction {
    RIGHT_CLICK,
    HOLD_PAUSE_GYRO,
}

sealed class ButtonCommand {
    data class Button(val button: String, val action: String) : ButtonCommand()
    data object ReleaseAll : ButtonCommand()
}

/**
 * Single-owner mouse button & drag state machine.
 * Guarantees that simultaneous physical volume keys and touch buttons never corrupt drag state,
 * ignores OS key-repeat events, and always emits clean release commands on lifecycle exits.
 */
class DragStateMachine {
    var leftOwner: LeftOwner = LeftOwner.NONE
        private set

    var rightOwner: RightOwner = RightOwner.NONE
        private set

    var volumePauseActive: Boolean = false
        private set

    val isLeftHeld: Boolean
        get() = leftOwner != LeftOwner.NONE

    val isRightHeld: Boolean
        get() = rightOwner != RightOwner.NONE

    fun onVolumeDown(isDown: Boolean, repeatCount: Int = 0): List<ButtonCommand> {
        if (isDown) {
            if (repeatCount > 0) return emptyList()
            if (leftOwner == LeftOwner.DRAG_LOCK) {
                leftOwner = LeftOwner.NONE
                return listOf(ButtonCommand.Button("left", "up"))
            }
            if (leftOwner != LeftOwner.NONE) return emptyList()
            leftOwner = LeftOwner.VOLUME_DOWN
            return listOf(ButtonCommand.Button("left", "down"))
        } else {
            if (leftOwner != LeftOwner.VOLUME_DOWN) return emptyList()
            leftOwner = LeftOwner.NONE
            return listOf(ButtonCommand.Button("left", "up"))
        }
    }

    fun onScreenLeft(isDown: Boolean): List<ButtonCommand> {
        if (isDown) {
            if (leftOwner == LeftOwner.DRAG_LOCK) {
                leftOwner = LeftOwner.NONE
                return listOf(ButtonCommand.Button("left", "up"))
            }
            if (leftOwner != LeftOwner.NONE) return emptyList()
            leftOwner = LeftOwner.SCREEN_LEFT
            return listOf(ButtonCommand.Button("left", "down"))
        } else {
            if (leftOwner != LeftOwner.SCREEN_LEFT) return emptyList()
            leftOwner = LeftOwner.NONE
            return listOf(ButtonCommand.Button("left", "up"))
        }
    }

    fun onToggleDragLock(): List<ButtonCommand> {
        return when (leftOwner) {
            LeftOwner.DRAG_LOCK -> {
                leftOwner = LeftOwner.NONE
                listOf(ButtonCommand.Button("left", "up"))
            }
            LeftOwner.NONE -> {
                leftOwner = LeftOwner.DRAG_LOCK
                listOf(ButtonCommand.Button("left", "down"))
            }
            else -> emptyList()
        }
    }

    fun onVolumeUp(
        isDown: Boolean,
        repeatCount: Int = 0,
        mode: VolumeUpAction = VolumeUpAction.RIGHT_CLICK,
    ): List<ButtonCommand> {
        if (mode == VolumeUpAction.HOLD_PAUSE_GYRO) {
            if (isDown && repeatCount > 0) return emptyList()
            volumePauseActive = isDown
            return emptyList()
        }

        if (isDown) {
            if (repeatCount > 0) return emptyList()
            if (rightOwner != RightOwner.NONE) return emptyList()
            rightOwner = RightOwner.VOLUME_UP
            return listOf(ButtonCommand.Button("right", "down"))
        } else {
            if (rightOwner != RightOwner.VOLUME_UP) return emptyList()
            rightOwner = RightOwner.NONE
            return listOf(ButtonCommand.Button("right", "up"))
        }
    }

    fun onScreenRight(isDown: Boolean): List<ButtonCommand> {
        if (isDown) {
            if (rightOwner != RightOwner.NONE) return emptyList()
            rightOwner = RightOwner.SCREEN_RIGHT
            return listOf(ButtonCommand.Button("right", "down"))
        } else {
            if (rightOwner != RightOwner.SCREEN_RIGHT) return emptyList()
            rightOwner = RightOwner.NONE
            return listOf(ButtonCommand.Button("right", "up"))
        }
    }

    fun forceReleaseAll(): List<ButtonCommand> {
        val hadHeld = leftOwner != LeftOwner.NONE || rightOwner != RightOwner.NONE
        leftOwner = LeftOwner.NONE
        rightOwner = RightOwner.NONE
        volumePauseActive = false
        return if (hadHeld) listOf(ButtonCommand.ReleaseAll) else emptyList()
    }
}
