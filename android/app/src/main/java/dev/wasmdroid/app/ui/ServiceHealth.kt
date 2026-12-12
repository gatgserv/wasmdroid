package dev.wasmdroid.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.Locale

internal data class WorkerHistory(
    val generation: String? = null,
    val samples: List<Point> = emptyList(),
    val failed: Boolean = false,
) {
    data class Point(val memory: Double?, val cpu: Double?)

    fun append(next: WorkerSample, cpu: Double?): WorkerHistory {
        val retained = if (generation == next.generation) samples else emptyList()
        val point = Point(next.residentBytes?.div(1_048_576.0), cpu.takeIf { retained.isNotEmpty() })
        return WorkerHistory(next.generation, (retained + point).takeLast(60))
    }
}

@Composable
private fun SampleChart(title: String, units: String, samples: List<Double?>) {
    val ink = MaterialTheme.colorScheme.primary
    val peak = samples.filterNotNull().maxOrNull() ?: return
    fun label(value: Double?) = value?.let { String.format(Locale.ENGLISH, "%.1f$units", it) } ?: "unavailable"
    val summary = "$title · ${label(samples.last())} · peak ${label(peak)}"
    Text(summary, style = MaterialTheme.typography.bodySmall)
    Canvas(Modifier.fillMaxWidth().height(48.dp).semantics { contentDescription = "$title history, ${samples.size} readings" }) {
        var old: Offset? = null
        samples.forEachIndexed { index, value ->
            val next = value?.let {
                Offset(size.width * index / (samples.size - 1).coerceAtLeast(1),
                    (size.height - 4.dp.toPx()) * (1 - it / peak.coerceAtLeast(1.0)).toFloat() + 2.dp.toPx())
            }
            if (next != null) {
                val previous = old
                if (previous != null) drawLine(ink, previous, next, 2.dp.toPx())
                else drawCircle(ink, 2.dp.toPx(), next)
            }
            old = next
        }
    }
}

/** Fixed local request, no platform cookies, proxy, redirects or response body.
 * Read only the bounded status line for this ready generation. */
internal fun readHealthStatus(socket: Socket, valid: () -> Boolean): Int {
    check(valid())
    socket.getOutputStream().write(
        "HEAD / HTTP/1.1\r\nHost: 127.0.0.1:${socket.port}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
    val deadline = System.nanoTime() + 3_000_000_000L
    val input = socket.getInputStream()
    val line = StringBuilder()
    while (line.length < 512) {
        check(valid())
        val left = (deadline - System.nanoTime()) / 1_000_000L
        check(left > 0)
        socket.soTimeout = left.toInt()
        val byte = input.read()
        if (byte == 10) {
            val result = Regex("""HTTP/1\.[01] ([1-5]\d\d)(?: [^\r\n]*)?\r?""")
                .matchEntire(line)?.groupValues?.get(1)?.toInt()
            check(valid())
            return checkNotNull(result)
        }
        check(byte in 0..127)
        line.append(byte.toChar())
    }
    error("HTTP status exceeds the limit")
}

@Composable
internal fun ServiceHealth(id: String, target: WebTarget?, model: AppModel) {
    val history = model.workerHistory[id]
    Text(when {
        history == null -> "Waiting for a worker reading…"
        history.failed -> "Worker check failed"
        else -> "Worker responds · ${history.samples.size} readings"
    }, style = MaterialTheme.typography.titleSmall)
    if (history != null && !history.failed) {
        SampleChart("Memory", " MiB", history.samples.map { it.memory })
        SampleChart("CPU", "%%", history.samples.map { it.cpu })
        Text("Last 60 visible checks, about two seconds apart. CPU can exceed 100% on multiple cores.",
            style = MaterialTheme.typography.bodySmall)
    }
    if (target == null) return
    var monitoring by remember(target) { mutableStateOf(false) }
    var checkResult by remember(target) { mutableStateOf("") }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(target, monitoring, lifecycle) {
        if (!monitoring) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            checkResult = "Checking web response…"
            while (isActive) {
                checkResult = try {
                    val port = java.net.URI(target.url).port.also { require(it in 1..65535) }
                    model.browserSession(target).use { lease ->
                        check(lease.valid && lease.hostPort == port)
                        val code = withContext(Dispatchers.IO) {
                            Socket(Proxy.NO_PROXY).use { socket ->
                                check(lease.valid)
                                socket.connect(InetSocketAddress("127.0.0.1", port), 2_000)
                                readHealthStatus(socket) { lease.valid }
                            }
                        }
                        check(lease.valid)
                        if (code in 200..399) "Web server responded · HTTP $code" else "Check returned HTTP $code"
                    }
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    "No valid web response"
                }
                delay(15_000)
            }
        }
    }
    Text("Send HEAD / to this app every 15 seconds while this panel is visible.",
        style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = { monitoring = !monitoring }) {
        Text(if (monitoring) "Stop web checks" else "Start web checks")
    }
    if (monitoring) Text(checkResult)
}
