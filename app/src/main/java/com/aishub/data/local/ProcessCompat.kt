package com.aishub.data.local

import android.os.Build
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.util.concurrent.TimeUnit

// Process.waitFor(timeout, unit), Process.isAlive() and Process.destroyForcibly() only exist from
// Android 8.0 (API 26). On Android 7.x (API 24/25) calling them throws NoSuchMethodError (an Error,
// so `catch (e: Exception)` does not catch it), and core library desugaring does not backport them.
// These helpers call the real methods on API 26+ and an equivalent fallback below that.

/** Same as [Process.waitFor] with a timeout: true if the process exited before the time ran out. */
fun Process.waitForCompat(timeout: Long, unit: TimeUnit): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) return waitFor(timeout, unit)
    // Same polling the JDK's default Process.waitFor(long, TimeUnit) does
    val total = unit.toNanos(timeout)
    val start = System.nanoTime()
    while (isAliveCompat) {
        val left = total - (System.nanoTime() - start)
        if (left <= 0) return false
        Thread.sleep(minOf(TimeUnit.NANOSECONDS.toMillis(left) + 1, 100L))
    }
    return true
}

/** Same as [Process.isAlive]. */
val Process.isAliveCompat: Boolean
    get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        isAlive
    } else {
        try {
            exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }

/** This process's pid: [Process.pid] from API 26, reflective below (the field is hidden-API blocked on
 *  newer Android, where pid() exists anyway). */
private fun Process.pidCompat(): Int {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) return pid()
    return runCatching {
        val f = Process::class.java.getDeclaredField("pid")
        f.isAccessible = true
        f.getInt(this)
    }.getOrDefault(-1)
}

/** Every descendant of [rootPid] (deepest first), by walking /proc parentage: Android's Process has no
 *  toHandle()/descendants(), and after the parent dies the children are reparented and unfindable. */
private fun descendantPids(rootPid: Int): List<Int> {
    if (rootPid <= 0) return emptyList()
    val parentOf = HashMap<Int, Int>()
    File("/proc").listFiles()?.forEach { dir ->
        val pid = dir.name.toIntOrNull() ?: return@forEach
        runCatching {
            val stat = File(dir, "stat").readText()
            // "<pid> (<comm>) <state> <ppid> …" — comm can contain spaces/parens, so parse after the last ')'
            val fields = stat.substringAfterLast(')').trim().split(Regex("\\s+"))
            val ppid = fields.getOrNull(1)?.toIntOrNull() ?: return@runCatching
            parentOf[pid] = ppid
        }
    }
    val out = mutableListOf<Int>()
    var frontier = listOf(rootPid)
    while (frontier.isNotEmpty()) {
        val next = mutableListOf<Int>()
        for (p in frontier) {
            parentOf.forEach { (pid, ppid) -> if (ppid == p && pid != rootPid) next += pid }
        }
        out += next
        frontier = next
    }
    return out.asReversed()
}

/** Kills this process and everything it spawned. apt's dpkg/http children inherit the output pipe and
 *  hold the dpkg lock; killing only the shell leaves them running, the pipe never closes, and the next
 *  command waits on them forever. */
fun Process.destroyTreeCompat() {
    descendantPids(pidCompat()).forEach { pid -> runCatching { Os.kill(pid, OsConstants.SIGKILL) } }
    destroyForciblyCompat()
}

/** Same as [Process.destroyForcibly]; below API 26 it falls back to [Process.destroy]. */
fun Process.destroyForciblyCompat() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) destroyForcibly() else destroy()
}
