package dev.wasmdroid.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.wasmdroid.app.engine.*
import dev.wasmdroid.app.ui.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.time.ZonedDateTime
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ServiceToolsTest {
    @Test fun schedulesRequireTheSameBootRunAndSingleDeliveryToken() {
        val original = ServiceAlarm("a", "nonce", "start", "state", 12uL, 500L)
        val actual = ServiceAlarm.parse(original.encode())
        assertEquals(original, actual)
        assertTrue(actual.permits(500, 12uL, "state", "nonce"))
        assertTrue(actual.copy(action = "stop").permits(500, 12uL, "state", "nonce"))
        assertFalse(actual.permits(499, 12uL, "state", "nonce"))
        assertFalse(actual.permits(501 + ServiceAlarm.MAX_LATENESS, 12uL, "state", "nonce"))
        assertFalse(actual.permits(500, null, "state", "nonce"))
        assertFalse(actual.permits(500, 13uL, "state", "nonce"))
        assertFalse(actual.permits(500, 12uL, "changed", "nonce"))
        assertFalse(actual.permits(500, 12uL, "state", "old"))
        assertFalse(actual.copy(action = "other").permits(500, 12uL, "state", "nonce"))
    }

    @Test fun schedulePickerUsesTheNextLocalTimeAcrossMidnightAndSummerTime() {
        val now = ZonedDateTime.parse("2026-03-28T22:00:00+02:00[Europe/Bucharest]")
        val next = ZonedDateTime.parse("2026-03-29T08:30:00+03:00[Europe/Bucharest]")
        assertEquals(next.toInstant().toEpochMilli(), nextServiceTime(now, 8, 30))
        assertEquals(now.plusMinutes(5).toInstant().toEpochMilli(), nextServiceTime(now, 22, 5))
        assertEquals(now.plusDays(1).toInstant().toEpochMilli(), nextServiceTime(now, 22, 0))
    }

    @Test fun releaseReviewIncludesBothExactDigestsAndTheApprovedIdentity() {
        val source = ServiceRelease("wasmer.io/demo/web@1.2.0", "sha256:" + "1".repeat(64))
        val next = ServiceRelease("wasmer.io/demo/web@1.3.0", "sha256:" + "2".repeat(64))
        assertFalse(localMatch(source.json().put("reference", next.reference), next))
        assertFalse(localMatch(next.json().put("reference", source.reference), next))
        assertFalse(localMatch(null, next))
        assertTrue(localMatch(next.json(), next))
        val review = ServiceToolsReview("id", "expected", 72, "token", "null", null, false)
        val request = JSONObject(review.switchRequest(source, next, false))
        assertEquals("expected", request.getString("identity"))
        assertEquals(72L, request.getLong("version"))
        assertEquals(source, ServiceRelease.parse(request.getJSONObject("current")))
        assertEquals(next, ServiceRelease.parse(request.getJSONObject("target")))
        assertFalse(request.getBoolean("rollback"))
        assertTrue(JSONObject(review.switchRequest(next, source, true)).getBoolean("rollback"))
        assertNull(ServiceRelease.optional("null"))
    }

    @Test fun copyKeepsAppPortsAndTerminalButDiscardsPrivateInputsAndGrants() {
        val source = JSONObject("""{
            "artifact_ref":"wasmer.io/demo/web@1.0.0","command":"serve","network":"loopback",
            "tty":true,"stdin_open":true,"args":["PRIVATE_ARG"],"env":{"KEY":"PRIVATE_ENV"},
            "working_dir":"/PRIVATE_WORK","start_on_boot":true,"restart_policy":"always",
            "internet_access":true,"lan_access":true,"resources":{"timeout_seconds":30},
            "mounts":[{"source":{"type":"volume","source":"PRIVATE_VOLUME"},"target":"/data","read_only":false}],
            "ports":[{"host_port":9999,"instance_port":8080,"protocol":"tcp"}],
            "labels":{"dev.wasmdroid.ui.name":"PRIVATE_NAME","dev.wasmdroid.web.port":"8080","url":"PRIVATE_URL"}
        }""")
        val raw = duplicateServiceDraft(source)
        assertFalse(raw.contains("PRIVATE"))
        val result = JSONObject(ServiceConfigurationDraft.fromSpecification(raw).specification())
        assertFalse(result.getBoolean("internet_access"))
        assertFalse(result.getBoolean("lan_access"))
        assertFalse(result.getBoolean("start_on_boot"))
        assertEquals("no", result.getString("restart_policy"))
        assertEquals(0, result.getJSONArray("ports").getJSONObject(0).getInt("host_port"))
        assertEquals(9999, source.getJSONArray("ports").getJSONObject(0).getInt("host_port"))
        assertEquals("8080", result.getJSONObject("labels").getString("dev.wasmdroid.web.port"))
        assertEquals(30, result.getJSONObject("resources").getInt("timeout_seconds"))
        assertTrue(result.getBoolean("tty") && result.getBoolean("stdin_open"))
    }

    @Test fun chartHistoryIsBoundedAndNeverSpansWorkerLifetimes() {
        var series = WorkerHistory()
        repeat(90) { n -> series = series.append(WorkerSample("g", n * 1_048_576L, null, null), 125.0) }
        assertEquals(60, series.samples.size)
        assertEquals(30.0, series.samples.first().memory!!, 0.001)
        assertEquals(125.0, series.samples.last().cpu!!, 0.001)
        val fresh = series.append(WorkerSample("new", null, null, null), 50.0)
        assertEquals(1, fresh.samples.size)
        assertNull(fresh.samples.single().cpu)
        assertNull(fresh.samples.single().memory)
    }

    @Test fun localHealthRequestIsHeadOnlyWithBoundedResponsesAndNoRedirectFollow() {
        val loopback = InetAddress.getByName("127.0.0.1")
        fun status(line: String): Int = ServerSocket(0, 1, loopback).use { server ->
            server.soTimeout = 2_000
            val reply = CompletableFuture.runAsync {
                server.accept().use { peer ->
                    peer.soTimeout = 2_000
                    val input = peer.getInputStream().bufferedReader()
                    assertEquals("HEAD / HTTP/1.1", input.readLine())
                    assertEquals("Host: 127.0.0.1:${server.localPort}", input.readLine())
                    assertEquals("Connection: close", input.readLine())
                    assertEquals("", input.readLine())
                    peer.getOutputStream().write((line + "\r\nLocation: /next\r\n\r\n").toByteArray())
                }
            }
            try { Socket(loopback, server.localPort).use { readHealthStatus(it) { true } } }
            finally { reply.get(4, TimeUnit.SECONDS) }
        }
        assertEquals(302, status("HTTP/1.1 302 Found"))
        assertEquals(503, status("HTTP/1.0 503 Unavailable"))
        assertTrue(runCatching { status("HTTP/1.1 200 " + "x".repeat(520)) }.isFailure)
        assertTrue(runCatching { status("invalid") }.isFailure)
        assertTrue(runCatching { Socket().use { readHealthStatus(it) { false } } }.isFailure)
    }
}
