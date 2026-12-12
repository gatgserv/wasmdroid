package dev.wasmdroid.app.engine

import android.content.Context
import android.os.Handler
import dev.wasmdroid.engine.EngineStorage
import dev.wasmdroid.engine.InstallControl
import dev.wasmdroid.engine.ProbeObserver
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/** Actor-confined admission, receipts and retries. The owner retains its lifetime
 * until all native operations have released their controls. */
internal class PackageWork(
    private val context: Context,
    private val storage: CompletableFuture<EngineStorage>,
    private val io: Executor,
    private val actor: Handler,
    private val admitted: () -> Boolean,
    private val notifyActiveCount: () -> Unit,
    private val refreshApplicationSurfaces: () -> Unit,
    private val finishCloseIfIdle: () -> Unit,
) {
    private val packageOperations=ConcurrentHashMap<String,PackageOperation>()
    private val recentPackages=linkedMapOf<String,PackageReceipt>()
    val localPackages=LocalPackageImports(this.context,storage,io,{action->actor.post(action)},
        {operation->
            check(admitted()&&packageOperations.size<16){"Supervisor is closing or too many package operations"}
            packageOperations[operation.key]=operation;recentPackages.remove(operation.key);notifyActiveCount()
        },{operation,status,errorKind->
            val receipt=operation.snapshot(status).put("image_committed",status=="installed")
            errorKind?.let{receipt.put("error_kind",it).put("technical_error","Local package operation failed ($it)")}
            recentPackages[operation.key]=PackageReceipt(receipt.toString(),operation.retry)
            while(recentPackages.size>16)recentPackages.remove(recentPackages.keys.first())
            packageOperations.remove(operation.key,operation);operation.control.close();finishCloseIfIdle()
        })

    val idle get() = packageOperations.isEmpty()
    fun cancelAll() {
        packageOperations.values.forEach { runCatching { it.control.cancel() } }
        packageOperations.values.filter { it.kind == "local_import" }
            .forEach { localPackages.cancelled(it.key, it.generation) }
    }
    fun shutdown() {
        recentPackages.clear()
        localPackages.shutdown()
    }
    /** A stale UI cancellation cannot target a later installation with the same key. */
    fun cancelPackageOperation(key:String,generation:String):Boolean{
        val operation=packageOperations[key]?.takeIf{it.generation==generation}?:return false
        val accepted=runCatching{operation.control.cancel()}.getOrDefault(false)
        if(accepted&&operation.kind=="local_import")actor.post{localPackages.cancelled(key,generation)}
        return accepted
    }
    fun packageOperations():String=JSONObject().apply{
        packageOperations.forEach{(key,operation)->runCatching{operation.snapshot()}.getOrNull()?.let{put(key,it)}}
    }.toString()
    fun packageActivity(): String = run {
        JSONObject().put("active",JSONObject(packageOperations()))
            .put("recent",JSONArray(recentPackages.values.map{JSONObject(it.json)})).toString()
    }
    fun dismissPackage(key:String,generation:String) {
        if(recentPackages[key]?.let{JSONObject(it.json).getString("generation")==generation}==true)recentPackages.remove(key)
        localPackages.forget(key,generation)
        Unit
    }
    fun retryPackage(key:String,generation:String):CompletableFuture<String>{
        val result=CompletableFuture<String>()
        val posted=actor.post{
            try{
                check(admitted()&&!packageOperations.containsKey(key)){"Package operation is already active or supervisor is closing"}
                val receipt=recentPackages[key]?:error("Package outcome is no longer retained")
                val record=JSONObject(receipt.json)
                check(record.getString("generation")==generation&&record.getString("status") in listOf("failed","cancelled")){"Package outcome changed"}
                receipt.retry().whenComplete{value,failure->if(failure==null)result.complete(value)else result.completeExceptionally(failure)}
            }catch(failure:Exception){result.completeExceptionally(failure)}
        }
        if(!posted)result.completeExceptionally(IllegalStateException("Supervisor is closed"))
        return result
    }
    fun packageAction(key:String,kind:String,label:String,retry:()->CompletableFuture<String>,observer:ProbeObserver?,action:(EngineStorage,PackageOperation,ProbeObserver,ULong)->String):CompletableFuture<String>{
        val answer=CompletableFuture<String>()
        val posted=actor.post{
            if(!admitted()||packageOperations.containsKey(key)){answer.completeExceptionally(IllegalStateException("Package operation is already active or supervisor is closing"));return@post}
            if(packageOperations.size>=16){answer.completeExceptionally(IllegalStateException("Too many package operations"));return@post}
            val operation=PackageOperation(key,kind,label,InstallControl(),retry)
            packageOperations[key]=operation;recentPackages.remove(key);notifyActiveCount()
            val progress=object:ProbeObserver{override fun onPhase(phase:String){operation.progress(phase);observer?.onPhase(phase)}}
            try{
                CompletableFuture.supplyAsync({
                    val available=context.filesDir.availableTransferBytes().toULong()
                    action(storage.join(),operation,progress,available)
                },io).whenComplete{value,failure->actor.post{
                    val native=operation.control.status()
                    val status=when{failure==null->"installed";native==dev.wasmdroid.engine.InstallStatus.CANCELLED->"cancelled";else->"failed"}
                    val receipt=operation.snapshot(status).put("image_committed",native==dev.wasmdroid.engine.InstallStatus.COMMITTED)
                    failure?.let{val (errorKind,message)=packageFailure(it);receipt.put("error_kind",errorKind).put("technical_error",message)}
                    recentPackages[key]=PackageReceipt(receipt.toString(),retry)
                    while(recentPackages.size>16)recentPackages.remove(recentPackages.keys.first())
                    packageOperations.remove(key,operation);operation.control.close()
                    refreshApplicationSurfaces()
                    if(failure==null)answer.complete(value)else answer.completeExceptionally(PackageActionFailure(key,operation.generation,failure))
                    finishCloseIfIdle()
                }}
            }catch(failure:Exception){
                packageOperations.remove(key,operation);operation.control.close();answer.completeExceptionally(failure);finishCloseIfIdle()
            }
        }
        if(!posted)answer.completeExceptionally(IllegalStateException("Supervisor is closed"))
        return answer
    }
}
