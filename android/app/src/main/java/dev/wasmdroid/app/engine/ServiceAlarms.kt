package dev.wasmdroid.app.engine

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.edit
import org.json.JSONObject
import java.util.UUID

/** An exact one-time action belongs to one boot and a reviewed supervisor
 * state, including durable authority and (for Stop) the actual generation.
 * Nothing from the guest spec goes into an intent or preference. */
internal data class ServiceAlarm(
    val id: String,
    val nonce: String,
    val action: String,
    val stateToken: String,
    val boot: ULong,
    val at: Long,
) {
    fun permits(now: Long, epoch: ULong?, token: String, actualNonce: String): Boolean =
        actualNonce == nonce && boot == epoch && token == stateToken &&
            now >= at && now - at <= MAX_LATENESS && action in setOf("start", "stop")

    fun encode(): String = JSONObject().put("id", id).put("nonce", nonce)
        .put("action", action).put("token", stateToken).put("boot", boot.toString()).put("at", at).toString()

    override fun toString() = "ServiceAlarm(private)"

    companion object {
        const val MAX_LATENESS = 15 * 60_000L

        fun parse(raw: String): ServiceAlarm {
            val value = JSONObject(raw)
            return ServiceAlarm(value.getString("id"), value.getString("nonce"), value.getString("action"),
                value.getString("token"), value.getString("boot").toULong(), value.getLong("at"))
        }
    }
}

/** All mutations happen on the common service actor. Never arm on app startup,
 * on reboot or on a permission change. The user must confirm a new time. */
internal class ServiceAlarms(private val context: Context) {
    private val controls = context.getSharedPreferences("service-alarms", Context.MODE_PRIVATE)
    private val manager get() = context.getSystemService(AlarmManager::class.java)

    companion object {
        const val ACTION = "dev.wasmdroid.app.SERVICE_ALARM"
        fun available(context: Context) = Build.VERSION.SDK_INT < 31 ||
            context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
    }

    private fun intent(alarm: ServiceAlarm): PendingIntent {
        val message = Intent(context, EngineService::class.java).setAction(ACTION)
            .setData(Uri.fromParts("wasmdroid-alarm", alarm.nonce, null)).putExtra("id", alarm.id)
        return PendingIntent.getForegroundService(context, 0, message, PendingIntent.FLAG_IMMUTABLE)
    }

    fun read(id: String): ServiceAlarm? = controls.getString(id, null)?.let(ServiceAlarm::parse)?.also {
        check(it.id == id)
    }

    fun arm(id: String, action: String, token: String, at: Long, boot: ULong): ServiceAlarm {
        check(available(context) && read(id) == null)
        check(action == "start" || action == "stop")
        check(at - System.currentTimeMillis() in 1..26 * 60 * 60_000L)
        val alarm = ServiceAlarm(id, UUID.randomUUID().toString(), action, token, boot, at)
        val operation = intent(alarm)
        // No callback can enter the actor until the durable write is complete.
        manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation)
        val writer = controls.edit()
        writer.putString(id, alarm.encode())
        if (!writer.commit()) {
            manager.cancel(operation)
            controls.edit { remove(id) }
            error("Could not save schedule")
        }
        return alarm
    }

    fun cancel(id: String, nonce: String? = null) {
        val value = read(id) ?: return
        check(nonce == null || value.nonce == nonce) { "Schedule changed" }
        // A fire-and-forget edit could replay a consumed alarm after a crash.
        val writer = controls.edit()
        writer.remove(id)
        check(writer.commit()) { "Could not cancel schedule" }
        // A queued stale alarm is inert even if the system no longer owns it.
        runCatching { manager.cancel(intent(value)) }
    }

    fun cancelAll() {
        controls.all.keys.toList().forEach { runCatching { cancel(it) } }
    }
}
