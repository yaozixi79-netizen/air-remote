package com.airremote.net

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {

    @Test
    fun encodesCommandsMatchingWindowsReceiverContract() {
        val pair = JSONObject(Protocol.encodePair("0482", "Huawei P50 Pro"))
        assertEquals("pair", pair.getString("type"))
        assertEquals("0482", pair.getString("pin"))
        assertEquals("Huawei P50 Pro", pair.getString("deviceName"))

        val submit = JSONObject(
            Protocol.encodeTextSubmit(
                seq = 12,
                requestId = "req_123",
                text = "第一行\n第二行",
                submitMode = "ctrl_enter",
            ),
        )
        assertEquals("text_submit", submit.getString("type"))
        assertEquals(12L, submit.getLong("seq"))
        assertEquals("req_123", submit.getString("requestId"))
        assertEquals("第一行\n第二行", submit.getString("text"))
        assertEquals("ctrl_enter", submit.getString("submitMode"))
    }

    @Test
    fun parsesDiscoveryAndServerEvents() {
        val discoveryJson =
            """{"service":"air-remote","name":"DESKTOP-WIN11","ips":["10.39.145.17","198.18.0.1"],"wsPort":27183,"httpsPort":27184}"""
        val host = Protocol.parseDiscoveryResponse(discoveryJson, "10.39.145.17")
        assertNotNull(host)
        assertEquals("DESKTOP-WIN11", host!!.name)
        assertEquals("10.39.145.17", host.primaryIp)
        assertEquals(27183, host.wsPort)

        val authOk = Protocol.parseServerEvent(
            """{"type":"auth_ok","sessionId":"abc","hostName":"WIN11","deviceName":"P50","paused":false,"token":"tok_123"}""",
        ) as ServerEvent.AuthOk
        assertEquals("tok_123", authOk.issuedToken)
        assertEquals("WIN11", authOk.hostName)

        val draftTarget = Protocol.parseServerEvent(
            """{"type":"draft_target","hwnd":42,"title":"Codex","processName":"Code.exe","display":"Code.exe - Codex","isPassword":true}""",
        ) as ServerEvent.DraftTarget
        assertTrue(draftTarget.isPassword)
        assertEquals("Code.exe - Codex", draftTarget.display)
    }
}
