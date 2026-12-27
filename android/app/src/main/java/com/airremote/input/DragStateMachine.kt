package com.airremote.input

enum class DragOwner {
    NONE,
    VOLUME_DOWN,
    SCREEN_LEFT,
    DRAG_LOCK,
}

enum class RightButtonSource {
    VOLUME_UP,
    SCREEN_RIGHT,
}

enum class DragAction {
    NONE,
    SEND_LEFT_DOWN,
    SEND_LEFT_UP,
    SEND_RIGHT_DOWN,
    SEND_RIGHT_UP,
    SEND_RELEASE_ALL,
}

/**
 * Single-owner left-drag + tracked right-button state machine coordinating physical Volume Down/Up,
 * Screen Left/Right buttons, and Drag Lock without duplicate down/up events or stuck buttons.
 */
class DragStateMachine {
    var owner: DragOwner = DragOwner.NONE
        private set

    private val rightHolders = mutableSetOf<RightButtonSource>()

    val isDragging: Boolean
        get() = owner != DragOwner.NONE

    val isRightPressed: Boolean
        get() = rightHolders.isNotEmpty()

    val hasAnyPressedButton: Boolean
        get() = owner != DragOwner.NONE || rightHolders.isNotEmpty()

    fun onVolumeDownPressed(repeatCount: Int): DragAction {
        if (repeatCount > 0) return DragAction.NONE
        if (owner == DragOwner.DRAG_LOCK) {
            owner = DragOwner.NONE
            return DragAction.SEND_LEFT_UP
        }
        if (owner != DragOwner.NONE) return DragAction.NONE
        owner = DragOwner.VOLUME_DOWN
        return DragAction.SEND_LEFT_DOWN
    }

    fun onVolumeDownReleased(): DragAction {
        if (owner != DragOwner.VOLUME_DOWN) return DragAction.NONE
        owner = DragOwner.NONE
        return DragAction.SEND_LEFT_UP
    }

    fun onScreenLeftDown(): DragAction {
        if (owner == DragOwner.DRAG_LOCK) {
            owner = DragOwner.NONE
            return DragAction.SEND_LEFT_UP
        }
        if (owner != DragOwner.NONE) return DragAction.NONE
        owner = DragOwner.SCREEN_LEFT
        return DragAction.SEND_LEFT_DOWN
    }

    fun onScreenLeftUp(): DragAction {
        if (owner != DragOwner.SCREEN_LEFT) return DragAction.NONE
        owner = DragOwner.NONE
        return DragAction.SEND_LEFT_UP
    }

    fun onDragLockToggle(): DragAction {
        return when (owner) {
            DragOwner.DRAG_LOCK -> {
                owner = DragOwner.NONE
                DragAction.SEND_LEFT_UP
            }
            DragOwner.NONE -> {
                owner = DragOwner.DRAG_LOCK
                DragAction.SEND_LEFT_DOWN
            }
            else -> DragAction.NONE
        }
    }

    fun onVolumeUpPressed(repeatCount: Int): DragAction {
        if (repeatCount > 0) return DragAction.NONE
        val wasPressed = isRightPressed
        rightHolders.add(RightButtonSource.VOLUME_UP)
        return if (!wasPressed) DragAction.SEND_RIGHT_DOWN else DragAction.NONE
    }

    fun onVolumeUpReleased(): DragAction {
        if (!rightHolders.remove(RightButtonSource.VOLUME_UP)) return DragAction.NONE
        return if (!isRightPressed) DragAction.SEND_RIGHT_UP else DragAction.NONE
    }

    fun onScreenRightDown(): DragAction {
        val wasPressed = isRightPressed
        rightHolders.add(RightButtonSource.SCREEN_RIGHT)
        return if (!wasPressed) DragAction.SEND_RIGHT_DOWN else DragAction.NONE
    }

    fun onScreenRightUp(): DragAction {
        if (!rightHolders.remove(RightButtonSource.SCREEN_RIGHT)) return DragAction.NONE
        return if (!isRightPressed) DragAction.SEND_RIGHT_UP else DragAction.NONE
    }

    fun forceReleaseAll(): DragAction {
        if (!hasAnyPressedButton) return DragAction.NONE
        owner = DragOwner.NONE
        rightHolders.clear()
        return DragAction.SEND_RELEASE_ALL
    }
}
