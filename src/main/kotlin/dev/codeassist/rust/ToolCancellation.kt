package dev.codeassist.rust

import android.system.Os
import android.system.OsConstants
import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Lets a coroutine that is cancelled stop the process it is waiting on, instead of letting it run on.
 *
 * Stop on a run cancels the coroutine that drives it. Without this the coroutine was cancelled but the
 * compiler or the program it had launched kept going, with nothing left to read its output.
 *
 * Blocking code (a cargo or program run) [attach]es the process it starts; the coroutine side
 * [cancel]s it. Both orders are handled: a cancel that arrives before the process exists kills it as soon as
 * it is attached.
 */
class ToolCancellation {
    private var process: Process? = null
    private var cancelled = false
    private var finished = false

    /** True once the request was cancelled; its output is then incomplete and must not be used. */
    val isCancelled: Boolean
        @Synchronized get() = cancelled

    /** Record [process] as the one to kill. Kills it at once when the request was already cancelled. */
    @Synchronized
    fun attach(process: Process) {
        if (cancelled) ProcessTree.kill(process) else this.process = process
    }

    /** Kill the attached process, if any. A no-op once the request has [finish]ed. */
    @Synchronized
    fun cancel() {
        if (finished) return
        cancelled = true
        process?.let(ProcessTree::kill)
    }

    /** The request is over: nothing is attached any more, and a late cancel must not mark it cancelled. */
    @Synchronized
    fun finish() {
        finished = true
        process = null
    }
}

/**
 * Kills a process and everything it started, such as the compilers under a cargo.
 *
 * Not with [Process.destroyForcibly]: on Android that only sends SIGTERM, which the IDE's build process blocks, and what
 * a process blocks its children block too.
 */
internal object ProcessTree {
    private val PID = Regex("""pid=(\d+)""")

    fun kill(process: Process) {
        val root = PID.find(process.toString())?.groupValues?.get(1)?.toInt()
        // From the top down: what is dead starts nothing more.
        if (root != null && process.isAlive) for (pid in under(root, parents())) runCatching { Os.kill(pid, OsConstants.SIGKILL) }
        process.destroyForcibly()
    }

    /** Every process of this app with the one that started it. */
    private fun parents(): Map<Int, Int> = File("/proc").listFiles().orEmpty().mapNotNull { dir ->
        val pid = dir.name.toIntOrNull() ?: return@mapNotNull null
        val stat = runCatching { File(dir, "stat").readText() }.getOrNull() ?: return@mapNotNull null
        parentIn(stat)?.let { pid to it }
    }.toMap()

    /** The parent in a line of `/proc/<pid>/stat`: `pid (name) state parent ...`, where a name can hold anything. */
    internal fun parentIn(stat: String): Int? = stat.substringAfterLast(')').trim().split(' ').getOrNull(1)?.toIntOrNull()

    /** [root] and all below it, parents first. */
    internal fun under(root: Int, parents: Map<Int, Int>): List<Int> {
        val found = mutableListOf(root)
        var at = 0
        while (at < found.size) {
            val pid = found[at++]
            found += parents.filter { it.value == pid && it.key !in found }.keys
        }
        return found
    }
}

/**
 * Run the blocking [block] on the IO dispatcher, killing whatever process it [ToolCancellation.attach]es
 * when the calling coroutine is cancelled. Throws [kotlinx.coroutines.CancellationException] in that case,
 * like any other cancelled suspend call, so a cancelled result never reaches a cache.
 */
internal suspend fun <T> killableTool(block: (ToolCancellation) -> T): T = coroutineScope {
    val cancellation = ToolCancellation()
    // UNDISPATCHED so the watcher is registered before the block starts: a cancel that lands in between
    // must still reach the process.
    val watcher = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            cancellation.cancel()
        }
    }
    try {
        withContext(Dispatchers.IO) { block(cancellation) }
    } finally {
        cancellation.finish()
        watcher.cancel()
    }
}
