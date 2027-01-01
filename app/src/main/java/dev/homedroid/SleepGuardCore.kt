package dev.homedroid

/**
 * Pure decisions for the on-demand app sleep guard. Kept Android-free for JVM tests.
 *
 * A guarded app sleeps after [idleMs] with no observed connections. While sleeping the
 * guard owns the app's public port and wakes the app on the next connection attempt.
 */
object SleepGuardCore {
    const val DEFAULT_MINUTES = 15
    const val MIN_MINUTES = 1
    const val MAX_MINUTES = 240
    const val POLL_MS = 30_000L
    const val WAKE_TIMEOUT_MS = 180_000L

    enum class State { OFF, SLEEPING, WAKING, AWAKE }

    fun normalizeMinutes(value: Int): Int = when {
        value <= 0 -> DEFAULT_MINUTES
        value > MAX_MINUTES -> MAX_MINUTES
        else -> value
    }

    fun resolveMinutes(overrideMinutes: Int?, fallbackMinutes: Int): Int =
        normalizeMinutes(overrideMinutes ?: normalizeMinutes(fallbackMinutes))

    fun shouldSleep(idleMs: Long, timeoutMinutes: Int, hasConnections: Boolean): Boolean {
        if (hasConnections) return false
        val timeoutMs = normalizeMinutes(timeoutMinutes) * 60_000L
        return idleMs >= timeoutMs
    }

    fun isGuardable(app: AppDef): Boolean = app.port > 0

    /** Parses /proc/net/tcp(6) lines and reports whether any ESTABLISHED socket uses [localPort]. */
    fun hasEstablishedConnection(procNetTcp: String, localPort: Int): Boolean {
        val hexPort = ":%04X".format(localPort)
        return procNetTcp.lineSequence().drop(1).any { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 4) return@any false
            val local = parts[1]
            val state = parts[3]
            local.endsWith(hexPort, ignoreCase = true) && state == "01"
        }
    }

    fun hasEstablishedConnection(procNetTcp: String, procNetTcp6: String, localPort: Int): Boolean =
        hasEstablishedConnection(procNetTcp, localPort) || hasEstablishedConnection(procNetTcp6, localPort)

    fun wakeHtml(appName: String): String {
        val name = esc(appName)
        return """<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="Refresh" content="3">
<title>$name - starting</title>
<style>
body{font:16px/1.5 system-ui,sans-serif;margin:0;min-height:100vh;display:grid;place-items:center;background:#f6f7fb;color:#1a1d21}
.card{max-width:420px;padding:28px;border-radius:20px;background:#fff;box-shadow:0 8px 30px rgba(0,0,0,.08);text-align:center}
h1{font-size:20px;margin:0 0 8px}p{margin:0;color:#5a6170}.spin{width:28px;height:28px;margin:0 auto 14px;border:3px solid #d9deea;border-top-color:#4b7bff;border-radius:50%;animation:s 1s linear infinite}
@keyframes s{to{transform:rotate(360deg)}}@media(prefers-color-scheme:dark){body{background:#111318;color:#eceff4}.card{background:#1a1e25;box-shadow:none}p{color:#a8b0bf}.spin{border-color:#333945;border-top-color:#7aa2ff}}
</style></head><body><div class="card"><div class="spin" aria-hidden="true"></div><h1>$name is starting</h1><p>Homedroid is waking this app. This page will refresh automatically.</p></div></body></html>"""
    }

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
