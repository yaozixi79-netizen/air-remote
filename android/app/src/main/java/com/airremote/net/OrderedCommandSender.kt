package com.airremote.net

import org.json.JSONObject

/**
 * Serializes sequence number allocation, move coalescing/flushing, and frame dispatch under a single
 * monitor so frames always enter the WebSocket outbound queue in strictly monotonic seq order.
 */
class OrderedCommandSender {
    private val lock = Any()
    private var seq: Long = 0L
    private var pendingDx: Int = 0
    private var pendingDy: Int = 0
    private var active: Boolean = false
    private var frameSink: ((String) -> Boolean)? = null

    val isActive: Boolean
        get() = synchronized(lock) { active && frameSink != null }

    fun activate(sink: (String) -> Boolean) {
        synchronized(lock) {
            seq = 0L
            pendingDx = 0
            pendingDy = 0
            frameSink = sink
            active = true
        }
    }

    fun reset() {
        synchronized(lock) {
            active = false
            frameSink = null
            pendingDx = 0
            pendingDy = 0
            seq = 0L
        }
    }

    fun queueMove(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        synchronized(lock) {
            if (!active || frameSink == null) return
            pendingDx += dx
            pendingDy += dy
        }
    }

    fun flushPendingMoves(): Boolean {
        synchronized(lock) {
            return flushPendingMovesLocked()
        }
    }

    fun sendOrdered(payload: JSONObject, flushMovesFirst: Boolean = false): Boolean {
        synchronized(lock) {
            if (!active) return false
            if (flushMovesFirst) {
                flushPendingMovesLocked()
            }
            return sendOrderedLocked(payload)
        }
    }

    fun clearPendingMovesAndSend(payload: JSONObject): Boolean {
        synchronized(lock) {
            pendingDx = 0
            pendingDy = 0
            if (!active) return false
            return sendOrderedLocked(payload)
        }
    }

    private fun flushPendingMovesLocked(): Boolean {
        if (!active) return false
        val dx = pendingDx
        val dy = pendingDy
        if (dx == 0 && dy == 0) return true
        pendingDx = 0
        pendingDy = 0
        return sendOrderedLocked(JSONObject().put("type", "move").put("dx", dx).put("dy", dy))
    }

    private fun sendOrderedLocked(payload: JSONObject): Boolean {
        val sink = frameSink ?: return false
        if (!active) return false
        val nextSeq = seq + 1L
        payload.put("seq", nextSeq)
        val ok = sink(payload.toString())
        if (ok) {
            seq = nextSeq
        }
        return ok
    }
}
