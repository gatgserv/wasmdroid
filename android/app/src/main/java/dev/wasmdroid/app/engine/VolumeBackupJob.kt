package dev.wasmdroid.app.engine

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.*
import android.os.IBinder
import android.system.Os
import dev.wasmdroid.engine.DataTransferControl
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import dev.wasmdroid.app.ui.await
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Daily, best effort and local only. A volume name reused after removal does
 * not inherit the previous volume's schedule or replace its last backup. */
internal class BackupPlan(val uid: String, val name: String, val created: Long, val enabled: Boolean) {
    init { require(UUID.fromString(uid).toString() == uid && sqliteVolumeName.matches(name)) }
    fun file(context: Context) = File(context.noBackupFilesDir, "backup-$uid.tar.gz")
    fun encoded() = JSONObject().put("name", name).put("created", created).put("enabled", enabled).toString()
    fun matches(record: JSONObject) = record.optString("name") == name && record.optLong("created_at_ms", -1) == created
}

internal object VolumeBackups {
    private const val JOB = 732001
    private fun prefs(context: Context) = context.getSharedPreferences("volume-backups", Context.MODE_PRIVATE)
    fun plans(context: Context): List<BackupPlan> = prefs(context).all.mapNotNull { (uid, value) ->
        runCatching {
            val obj = JSONObject(value as String)
            BackupPlan(uid, obj.getString("name"), obj.getLong("created"), obj.getBoolean("enabled"))
        }.getOrNull()
    }

    @Synchronized fun schedule(context: Context, plan: BackupPlan) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        if (plan.enabled && scheduler.getPendingJob(JOB) == null) {
            val job = JobInfo.Builder(JOB, ComponentName(context, VolumeBackupJob::class.java))
                .setPeriodic(24L * 3600 * 1000).setRequiresCharging(true).setRequiresStorageNotLow(true)
                .setPersisted(true).build()
            check(scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS)
        }
        check(prefs(context).edit().putString(plan.uid, plan.encoded()).commit())
        if (!plans(context).any { it.enabled }) scheduler.cancel(JOB)
    }

    @Synchronized fun forget(context: Context, plan: BackupPlan) {
        schedule(context, BackupPlan(plan.uid, plan.name, plan.created, false))
        val file = plan.file(context)
        check(!file.exists() || file.delete())
        check(prefs(context).edit().remove(plan.uid).commit())
    }

    @Synchronized private fun publish(context: Context, plan: BackupPlan, staging: File) {
        check(prefs(context).getString(plan.uid, null) == plan.encoded())
        Os.rename(staging.absolutePath, plan.file(context).absolutePath)
    }

    // A rescheduled job can arrive before cancellation has drained the previous reader.
    // Keep ownership through publication and staging cleanup, even when the job is cancelled.
    private val snapshots = Mutex()

    suspend fun snapshot(context: Context, engine: ServiceSupervisor, plan: BackupPlan) = snapshots.withLock {
        require(plan.enabled)
        check(prefs(context).getString(plan.uid, null) == plan.encoded())
        val stage = File(context.noBackupFilesDir, "backup-${plan.uid}.pending")
        val budget = context.noBackupFilesDir.availableTransferBytes().coerceAtMost(1024L * 1024 * 1024)
        try {
            DataTransferControl().use { control ->
                engine.beginBackup(plan.name, control).await().use { reader ->
                    val records = JSONArray(engine.volumes().await())
                    check((0 until records.length()).any { plan.matches(records.getJSONObject(it)) })
                    var total = 0L
                    stage.outputStream().use { out ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val chunk = reader.read(65536u)
                            if (chunk.isEmpty()) break
                            total += chunk.size
                            check(total <= budget)
                            out.write(chunk)
                        }
                        out.fd.sync()
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            publish(context, plan, stage)
        } finally { if (stage.exists()) stage.delete() }
    }
}

class VolumeBackupJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val ready = CompletableDeferred<ServiceSupervisor>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                val engine = (binder as? EngineService.LocalBinder)?.engine
                if (engine == null) ready.cancel() else ready.complete(engine)
            }
            override fun onServiceDisconnected(name: ComponentName?) { ready.cancel() }
            override fun onNullBinding(name: ComponentName?) { ready.cancel() }
            override fun onBindingDied(name: ComponentName?) { ready.cancel() }
        }
        val intent = Intent(this, EngineService::class.java).setAction(EngineService.ACTION_SHORTCUT_BIND)
        if (!bindService(intent, connection, Context.BIND_AUTO_CREATE)) return false
        running = scope.launch {
            try {
                val engine = withTimeout(30_000) { ready.await() }
                withContext(Dispatchers.IO) {
                    for (plan in VolumeBackups.plans(this@VolumeBackupJob).filter { it.enabled }) {
                        ensureActive()
                        try {
                            VolumeBackups.snapshot(this@VolumeBackupJob, engine, plan)
                        } catch (failure: Exception) {
                            if (failure is CancellationException) throw failure
                            // Busy volume or low space. Keep the last complete backup.
                        }
                    }
                }
            } finally {
                unbindService(connection)
                if (isActive) jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        return false
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
