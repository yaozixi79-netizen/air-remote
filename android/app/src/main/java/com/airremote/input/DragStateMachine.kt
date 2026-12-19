package com.airremote.input

enum class DragOwner {
    NONE,
    VOLUME_DOWN,
    SCREEN_LEFT,
    DRAG_LOCK,
}

enum class DragAction {
    NONE,
    SEND_LEFT_DOWN,
    SEND_LEFT_UP,
    SEND_RELEASE_ALL,
}

/**
 * Single-owner drag state machine coordinating physical Volume Down, Screen Left button,
 * and Drag Lock without duplicate down/up events or accidental interruption.
 */
class DragStateMachine {
    var owner: DragOwner = DragOwner.NONE
        private set

    val isDragging: Boolean
        get() = owner != DragOwner.NONE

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

    fun forceReleaseAll(): DragAction {
        if (owner == DragOwner.NONE) return DragAction.NONE
        owner = DragOwner.NONE
        return DragAction.SEND_RELEASE_ALL
    }
}
