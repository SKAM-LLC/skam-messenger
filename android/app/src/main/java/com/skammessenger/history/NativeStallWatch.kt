package com.skammessenger.history

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** After a lock right after a send, the reopening once stood still for two minutes with nothing logged. The native lanes are single-thread executors; one task that runs longer than [STALL_NANOS] is logged once,
 * with the lane's name and the stacks of SKAM's own threads and main - class, method and line only, never data. Diagnostics
 * only: nothing is interrupted or decided here. */
internal object NativeStallWatch {
    private const val STALL_NANOS=20_000_000_000L
    /** A task holding a lane this long is named in the log, so a bridge call's «waited» shows whose
     * wait it was (S23: the chat list waited 2.5 s behind something unlogged after the sign-in). Class names only, never data. */
    private const val SLOW_MS=300L
    private class Running(val lane:String,val started:Long) { @Volatile var reported=false }
    private val running=ConcurrentHashMap<Thread,Running>()
    @Volatile private var watcher:Thread?=null

    /** The same lane as Executors.newSingleThreadExecutor (one thread, unbounded queue, refuses after shutdown), watched. */
    fun singleThread(lane:String,threadName:String):ExecutorService {
        start()
        return object:ThreadPoolExecutor(1,1,0L,TimeUnit.MILLISECONDS,LinkedBlockingDeque<Runnable>(),
            { task -> Thread(task,threadName).apply { isDaemon=true } }) {
            override fun beforeExecute(thread:Thread,task:Runnable) { running[thread]=Running(lane,System.nanoTime()) }
            override fun afterExecute(task:Runnable?,error:Throwable?) {
                val run=running.remove(Thread.currentThread()) ?: return
                val ms=(System.nanoTime()-run.started)/1_000_000L
                if(ms>=SLOW_MS)runCatching { android.util.Log.w("SKAM","timing: slow task on the "+run.lane+" lane "+ms+" ms: "+name(task)) }
            }
        }
    }
    /** A task with where it was handed in (QA builds: lambdas have only synthetic class names). */
    internal class Named(val task:Runnable,val where:String):Runnable { override fun run()=task.run() }
    /** The first frame outside the handing-in helpers [skip], as "method:line". */
    internal fun caller(vararg skip:String):String = Throwable().stackTrace.filter { f ->
        f.methodName !in skip && f.methodName!="caller" && !f.methodName.startsWith("access$") && !f.methodName.startsWith("caller") && !f.methodName.contains("onOps") && !f.methodName.contains("onOperations") &&
            f.className!=NativeStallWatch::class.java.name && f.methodName!="runFirst" &&
            !f.className.startsWith("java.") && !f.className.startsWith("android.") }.take(3)
        // With classes and three app frames.
        .joinToString(" < ") { it.className.removePrefix("com.skammessenger.")+"."+it.methodName+":"+it.lineNumber }.ifEmpty { "?" }
    private fun name(task:Runnable?):String=when(task) {
        null -> "?"
        is First -> name(task.task)
        // The task's own class too: in a minified build the frame is the handing-in helper, the class is the caller's lambda.
        is Named -> task.where+" "+task.task.javaClass.name.removePrefix("com.skammessenger.")
        is java.util.concurrent.FutureTask<*> -> "a waited-for task"
        else -> task.javaClass.name.substringAfterLast('.')
    }
    /** [task] ahead of the queued ones on a lane made by [singleThread]. It runs right after the task now running; tasks put
     * first run newest first, so only work whose order does not matter (reads) goes this way. */
    fun executeFirst(lane:ExecutorService,task:Runnable) {
        val pool=lane as ThreadPoolExecutor
        @Suppress("UNCHECKED_CAST") val queue=pool.queue as? LinkedBlockingDeque<Runnable>
        if(queue==null || pool.poolSize==0) { pool.execute(task);return }
        if(pool.isShutdown)throw RejectedExecutionException()
        val first=First(task)
        queue.offerFirst(first)
        // Shut down meanwhile: the task is taken back and refused, as execute would.
        if(pool.isShutdown && queue.remove(first))throw RejectedExecutionException()
        if(pool.poolSize==0)pool.prestartCoreThread()
    }
    /** A task put ahead by [executeFirst]: a long task of the lane may run it at one of its steps ([yieldFirst]). */
    private class First(val task:Runnable):Runnable { override fun run()=task.run() }
    /** A long
     * task of a lane made by [singleThread] calls this between its steps, holding nothing of the store - the tasks a tap put
     * first meanwhile run now, on this same thread, newest first as they would. Only from that lane's own thread. A task's
     * failure stays its own (a FutureTask keeps it for its waiter; anything else is logged). The milliseconds they took (the
     * long task's own budgets leave them out - review 2026-11-24). */
    fun yieldFirst(lane:ExecutorService):Long {
        val pool=lane as? ThreadPoolExecutor ?: return 0L
        @Suppress("UNCHECKED_CAST") val queue=pool.queue as? LinkedBlockingDeque<Runnable> ?: return 0L
        val from=System.nanoTime()
        for(i in 0 until 32) {
            val head=queue.peekFirst() as? First ?: break
            if(!queue.remove(head))break
            try { head.run() } catch(e:Throwable) { runCatching { android.util.Log.w("SKAM","a task run at a yield failed: "+e.javaClass.simpleName) } }
        }
        return (System.nanoTime()-from)/1_000_000L
    }
    @Synchronized private fun start() {
        if(watcher!=null)return
        watcher=Thread({
            while(true) {
                try { Thread.sleep(5_000) } catch(_:InterruptedException) { return@Thread }
                val now=System.nanoTime()
                for((thread,task) in running) if(!task.reported && now-task.started>STALL_NANOS) {
                    task.reported=true
                    runCatching { dump(thread,task,now) }
                }
            }
        },"SKAM stall watch").apply { isDaemon=true;start() }
    }
    private fun dump(stuck:Thread,task:Running,now:Long) {
        android.util.Log.w("SKAM","stall: the "+task.lane+" lane has run one task for "+(now-task.started)/1_000_000_000L+" s")
        for((thread,stack) in Thread.getAllStackTraces()) {
            val own=thread===stuck || thread.name.startsWith("SKAM",ignoreCase=true) || thread.name=="main"
            if(!own || thread.name=="SKAM stall watch")continue
            android.util.Log.w("SKAM","stall: "+thread.name+" "+thread.state+": "+stack.take(16).joinToString(" < ") {
                it.className.substringAfterLast('.')+"."+it.methodName+":"+it.lineNumber })
        }
    }
}
