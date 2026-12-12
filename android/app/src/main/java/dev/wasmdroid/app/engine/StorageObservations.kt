package dev.wasmdroid.app.engine

import android.content.Context
import android.os.StatFs
import dev.wasmdroid.engine.EngineStorage
import org.json.JSONObject
import java.util.concurrent.CompletableFuture

internal class StorageObservations(
    private val context: Context,
    private val disk: ((EngineStorage) -> String) -> CompletableFuture<String>,
) {
    private val storageUsageLock = Any()
    private var storageUsageWork: CompletableFuture<String>? = null
    /** One actual bounded scan at a time. Each caller receives a separate
     * observer: cancellation/completion never acknowledges or releases IO. */
    fun storageUsage(): CompletableFuture<String> = synchronized(storageUsageLock) {
        val work = storageUsageWork ?: disk { db ->
            JSONObject(db.storageUsage()).apply {
                // Filesystem availability is sampled separately from native
                // logical-byte accounting; neither is a reservation or quota.
                try {
                    val available = StatFs(context.filesDir.absolutePath).availableBytes
                    check(available >= 0)
                    put("available_bytes", available)
                    put("available_status", "available")
                } catch (_: Exception) {
                    put("available_bytes", JSONObject.NULL)
                    put("available_status", "unavailable")
                }
            }.toString()
        }.also { captured ->
            storageUsageWork = captured
            captured.whenComplete { _, _ ->
                synchronized(storageUsageLock) {
                    if (storageUsageWork === captured) storageUsageWork = null
                }
            }
        }
        CompletableFuture<String>().also { observer ->
            work.whenComplete { value, failure ->
                if (failure == null) observer.complete(value)
                else observer.completeExceptionally(failure)
            }
        }
    }
}
