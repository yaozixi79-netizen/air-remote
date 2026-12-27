package com.airremote.input

import com.airremote.model.DraftTarget

enum class TargetLockStatus {
    IDLE,
    LOCKING,
    LOCKED,
    INVALID,
}

data class DraftLockState(
    val status: TargetLockStatus,
    val expectedBeginId: String?,
    val target: DraftTarget?,
    val reason: String,
)

data class InflightSubmit(
    val requestId: String,
    val targetId: String,
    val submittedText: String,
    val draftRevision: Long,
)

enum class SubmitResultAction {
    IGNORED,
    SENT_CLEAR_DRAFT,
    SENT_KEEP_EDITED_DRAFT,
    FAILED_KEEP_DRAFT,
}

data class SubmitResultDecision(
    val action: SubmitResultAction,
    val message: String,
    val targetInvalidated: Boolean,
)

/**
 * Pure-Kotlin state machine enforcing dual-end draft target locking, delayed message filtering,
 * and safe draft clearing only when a matching receipt succeeds on an unedited draft.
 */
class DraftSessionManager {
    var currentSessionId: String = ""
        private set

    var lockState: DraftLockState = DraftLockState(TargetLockStatus.IDLE, null, null, "")
        private set

    var inflight: InflightSubmit? = null
        private set

    var draftRevision: Long = 0L
        private set

    private var beginCounter: Long = 0L

    fun onSessionConnected(sessionId: String) {
        currentSessionId = sessionId
        inflight = null
        lockState = DraftLockState(TargetLockStatus.IDLE, null, null, "")
    }

    fun onDraftTextChanged() {
        draftRevision += 1L
    }

    fun beginLock(): String {
        val beginId = "bg_${++beginCounter}"
        lockState = DraftLockState(
            status = TargetLockStatus.LOCKING,
            expectedBeginId = beginId,
            target = null,
            reason = "正在锁定电脑目标窗口...",
        )
        return beginId
    }

    fun onDraftBeginSendFailed(beginId: String) {
        if (lockState.status == TargetLockStatus.LOCKING && lockState.expectedBeginId == beginId) {
            lockState = DraftLockState(
                status = TargetLockStatus.INVALID,
                expectedBeginId = null,
                target = null,
                reason = "发送目标锁定请求失败，请点击刷新重试",
            )
        }
    }

    fun onDraftBeginPaused(beginId: String) {
        if (lockState.status == TargetLockStatus.LOCKING &&
            (beginId.isEmpty() || lockState.expectedBeginId == beginId)
        ) {
            lockState = DraftLockState(
                status = TargetLockStatus.INVALID,
                expectedBeginId = null,
                target = null,
                reason = "电脑端已暂停遥控，恢复后请刷新目标",
            )
        }
    }

    /**
     * Accept a draft_target ack only if it matches the active session and the latest draft_begin.
     * Returns true if applied, false if ignored as stale/delayed.
     */
    fun onDraftTarget(target: DraftTarget): Boolean {
        if (lockState.status != TargetLockStatus.LOCKING) return false
        if (currentSessionId.isBlank() || target.sessionId != currentSessionId) return false
        if (lockState.expectedBeginId != null && target.beginId != lockState.expectedBeginId) {
            return false
        }

        if (target.isPassword) {
            lockState = DraftLockState(
                status = TargetLockStatus.INVALID,
                expectedBeginId = null,
                target = target,
                reason = "密码框（禁止发送）- ${target.display}",
            )
            return true
        }

        if (!target.valid || target.hwnd <= 0L || target.targetId.isBlank()) {
            lockState = DraftLockState(
                status = TargetLockStatus.INVALID,
                expectedBeginId = null,
                target = target,
                reason = "未检测到有效目标窗口（禁止发送）",
            )
            return true
        }

        lockState = DraftLockState(
            status = TargetLockStatus.LOCKED,
            expectedBeginId = null,
            target = target,
            reason = "",
        )
        return true
    }

    fun canSubmit(isConnected: Boolean, hostPaused: Boolean): Boolean {
        if (!isConnected || hostPaused || inflight != null) return false
        if (lockState.status != TargetLockStatus.LOCKED) return false
        val t = lockState.target ?: return false
        return t.valid &&
            t.hwnd > 0L &&
            !t.isPassword &&
            t.targetId.isNotBlank() &&
            t.sessionId == currentSessionId
    }

    fun startSubmit(
        requestId: String,
        text: String,
        isConnected: Boolean,
        hostPaused: Boolean,
    ): InflightSubmit? {
        if (!canSubmit(isConnected, hostPaused)) return null
        if (requestId.isBlank() || text.isBlank()) return null
        val t = lockState.target ?: return null
        val sub = InflightSubmit(
            requestId = requestId,
            targetId = t.targetId,
            submittedText = text,
            draftRevision = draftRevision,
        )
        inflight = sub
        return sub
    }

    fun onSendImmediateFailure(requestId: String): Boolean {
        if (inflight?.requestId != requestId) return false
        inflight = null
        return true
    }

    fun onSubmitTimeout(requestId: String): Boolean {
        if (inflight?.requestId != requestId) return false
        inflight = null
        lockState = DraftLockState(
            status = TargetLockStatus.INVALID,
            expectedBeginId = null,
            target = null,
            reason = "等待电脑回执超时，结果未知，请查看电脑后刷新目标",
        )
        return true
    }

    fun onTextResult(
        requestId: String,
        status: String,
        message: String,
        currentDraftText: String,
    ): SubmitResultDecision {
        val active = inflight
        if (active == null || requestId.isBlank() || requestId != active.requestId) {
            return SubmitResultDecision(
                action = SubmitResultAction.IGNORED,
                message = "",
                targetInvalidated = false,
            )
        }

        inflight = null
        if (status == "sent") {
            lockState = DraftLockState(
                status = TargetLockStatus.INVALID,
                expectedBeginId = null,
                target = null,
                reason = "已提交，如需继续发送请刷新目标窗口",
            )
            val unchanged = draftRevision == active.draftRevision &&
                currentDraftText == active.submittedText
            return if (unchanged) {
                SubmitResultDecision(
                    action = SubmitResultAction.SENT_CLEAR_DRAFT,
                    message = message.ifBlank { "已发送，请查看电脑。" },
                    targetInvalidated = true,
                )
            } else {
                SubmitResultDecision(
                    action = SubmitResultAction.SENT_KEEP_EDITED_DRAFT,
                    message = "前一次内容已发送，因检测到你继续编辑了草稿，已保留当前正文。",
                    targetInvalidated = true,
                )
            }
        }

        val invalidatesTarget = status in TARGET_INVALIDATING_STATUSES
        if (invalidatesTarget) {
            lockState = DraftLockState(
                status = TargetLockStatus.INVALID,
                expectedBeginId = null,
                target = null,
                reason = "目标窗口已失效，请重新刷新目标后再发送",
            )
        }
        return SubmitResultDecision(
            action = SubmitResultAction.FAILED_KEEP_DRAFT,
            message = message.ifBlank { "未发送，草稿已保留。" },
            targetInvalidated = invalidatesTarget,
        )
    }

    fun onDraftCancel() {
        inflight = null
        lockState = DraftLockState(TargetLockStatus.IDLE, null, null, "")
    }

    fun onHostPaused() {
        lockState = DraftLockState(
            status = TargetLockStatus.INVALID,
            expectedBeginId = null,
            target = null,
            reason = "电脑端已暂停遥控，恢复后请刷新目标",
        )
    }

    fun onDisconnected(): Boolean {
        val hadInflight = inflight != null
        inflight = null
        currentSessionId = ""
        lockState = DraftLockState(
            status = TargetLockStatus.INVALID,
            expectedBeginId = null,
            target = null,
            reason = "连接已断开，重连后请刷新目标",
        )
        return hadInflight
    }

    companion object {
        private val TARGET_INVALIDATING_STATUSES = setOf(
            "window_changed",
            "window_changed_after_paste",
            "password_field",
            "no_target",
            "target_mismatch",
            "paused",
        )
    }
}
