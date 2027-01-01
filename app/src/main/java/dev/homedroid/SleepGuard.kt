package dev.homedroid

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * On-demand sleep/wake guard for selected apps.
 *
 * Guarded apps are stopped after idle timeout and woken when a client connects.
 * For non-gated apps this owns the app port while sleeping and serves a wake page.
 * For gated apps the gate reports activity and the guard stops the backend when idle.
 */
class SleepGuard(private val ctx: Context, private val paths: Paths) {
    private data class Runtime(
        @Volatile var state: SleepGuardCore.State = SleepGuardCore.State.OFF,
        @Volatile var lastActivityMs: Long = System.currentTimeMillis(),
        @Volatile var wakeStartedMs: Long = 0L,
        @Volatile var listener: ServerSocket? = null,
    )

    private val scheduler = Executors.newSingleThreadScheduledExecutor { Thread(it, "sleep-guard").apply { isDaemon = true } }
    private val runtimes = ConcurrentHashMap<String, Runtime>()
    private val wakeLocks = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var started = false

    fun start() {
        if (started) return
        started = true
        scheduler.scheduleWithFixedDelay({ runCatching { tick() } }, 5, 10, TimeUnit.SECONDS)
    }

    fun stop() {
        scheduler.shutdownNow()
        runtimes.values.forEach { closeListener(it) }
        runtimes.clear()
        SleepingApps.clear()
    }

    fun noteActivity(appId: String) {
        runtime(appId).lastActivityMs = System.currentTimeMillis()
    }

    fun state(appId: String): SleepGuardCore.State {
        val cfg = Config(ctx)
        val app = Apps(ctx, paths).catalog.firstOrNull { it.id == appId } ?: return SleepGuardCore.State.OFF
        if (appId !in cfg.sleepGuardApps) return SleepGuardCore.State.OFF
        if (!apps().isInstalled(app) || cfg.isDisabled(appId)) return SleepGuardCore.State.OFF
        val rt = runtimes[appId] ?: return SleepGuardCore.State.AWAKE
        return rt.state
    }

    fun isSleeping(appId: String): Boolean = state(appId) == SleepGuardCore.State.SLEEPING
    fun isWaking(appId: String): Boolean = state(appId) == SleepGuardCore.State.WAKING

    fun wake(appId: String) {
        scheduler.execute { runCatching { wakeNow(appId, "request") } }
    }

    @Synchronized
    private fun tick() {
        val cfg = Config(ctx)
        val apps = apps()
        val guarded = cfg.sleepGuardApps
        val installed = apps.installed().associateBy { it.id }
        // Drop stale runtimes.
        for (id in runtimes.keys().toList()) {
            val app = installed[id]
            if (id !in guarded || app == null || cfg.isDisabled(id) || !SleepGuardCore.isGuardable(app)) {
                disable(id)
            }
        }
        for (id in guarded) {
            val app = installed[id] ?: continue
            if (cfg.isDisabled(id) || !SleepGuardCore.isGuardable(app)) continue
            if (Jobs.running) continue
            val rt = runtime(id)
            when (rt.state) {
                SleepGuardCore.State.OFF, SleepGuardCore.State.AWAKE -> checkIdle(app, rt, cfg)
                SleepGuardCore.State.SLEEPING -> ensureListener(app, rt)
                SleepGuardCore.State.WAKING -> checkWake(app, rt)
            }
        }
    }

    private fun checkIdle(app: AppDef, rt: Runtime, cfg: Config) {
        val minutes = cfg.sleepGuardMinutesFor(app.id)
        if (app.gate != null) {
            // Gate owns public port; only sleep when backend has no activity and not in use.
            val idleMs = System.currentTimeMillis() - rt.lastActivityMs
            if (SleepGuardCore.shouldSleep(idleMs, minutes, hasConnections(app.gate.internalPort))) {
                sleepNow(app, rt, "idle")
            } else if (hasConnections(app.gate.internalPort)) {
                rt.lastActivityMs = System.currentTimeMillis()
            }
            if (rt.state == SleepGuardCore.State.OFF) rt.state = SleepGuardCore.State.AWAKE
            return
        }
        val active = hasConnections(app.port)
        if (active) {
            rt.lastActivityMs = System.currentTimeMillis()
            rt.state = SleepGuardCore.State.AWAKE
            return
        }
        val idleMs = System.currentTimeMillis() - rt.lastActivityMs
        if (SleepGuardCore.shouldSleep(idleMs, minutes, false)) {
            sleepNow(app, rt, "idle")
        } else {
            rt.state = SleepGuardCore.State.AWAKE
        }
    }

    private fun checkWake(app: AppDef, rt: Runtime) {
        val targetPort = app.gate?.internalPort ?: app.port
        if (portOpen(targetPort)) {
            rt.state = SleepGuardCore.State.AWAKE
            rt.lastActivityMs = System.currentTimeMillis()
            SleepingApps.markAwake(app.id)
            if (app.gate == null) closeListener(rt)
            Jobs.line("${app.name}: woke up")
            return
        }
        if (System.currentTimeMillis() - rt.wakeStartedMs > SleepGuardCore.WAKE_TIMEOUT_MS) {
            Jobs.line("${app.name}: wake timed out, will retry on next request")
            rt.state = SleepGuardCore.State.SLEEPING
            SleepingApps.markSleeping(app.id)
            if (app.gate == null) ensureListener(app, rt)
        }
    }

    private fun sleepNow(app: AppDef, rt: Runtime, reason: String) {
        if (!apps().isInstalled(app) || Config(ctx).isDisabled(app.id)) return
        if (Jobs.running) return
        if (app.gate == null && hasConnections(app.port)) return
        Jobs.line("${app.name}: sleeping ($reason)")
        SleepingApps.markSleeping(app.id)
        rt.state = SleepGuardCore.State.SLEEPING
        closeListener(rt)
        // Stop only this app's services.
        runCatching { ServerService.reconcile(ctx) }
        if (app.gate == null) ensureListener(app, rt)
    }

    private fun wakeNow(appId: String, reason: String) {
        if (!wakeLocks.add(appId)) return
        try {
            val cfg = Config(ctx)
            val app = apps().catalog.firstOrNull { it.id == appId } ?: return
            if (appId !in cfg.sleepGuardApps || !apps().isInstalled(app) || cfg.isDisabled(appId)) return
            val rt = runtime(appId)
            if (rt.state == SleepGuardCore.State.AWAKE) return
            if (rt.state == SleepGuardCore.State.WAKING) return
            Jobs.line("${app.name}: waking ($reason)")
            rt.state = SleepGuardCore.State.WAKING
            rt.wakeStartedMs = System.currentTimeMillis()
            SleepingApps.markAwake(appId)
            closeListener(rt)
            // Start this app's services; reconcile skips others correctly.
            ServerService.reconcile(ctx)
        } finally {
            wakeLocks.remove(appId)
        }
    }

    private fun ensureListener(app: AppDef, rt: Runtime) {
        if (app.gate != null) return // gate owns public port
        if (rt.listener?.isClosed == false) return
        if (portOpen(app.port)) return // app still owns it
        try {
            val server = ServerSocket()
            server.reuseAddress = true
            server.bind(InetSocketAddress("0.0.0.0", app.port))
            rt.listener = server
            rt.state = SleepGuardCore.State.SLEEPING
            Thread({ acceptLoop(app.id, app.name, server) }, "sleep-${app.id}").apply { isDaemon = true }.start()
        } catch (e: Exception) {
            // Port may still be busy; retry next tick.
        }
    }

    private fun acceptLoop(appId: String, appName: String, server: ServerSocket) {
        while (!server.isClosed) {
            val socket = try { server.accept() } catch (_: Exception) { break }
            Thread({
                try { handleWakeSocket(appId, appName, socket) } catch (_: Exception) {} finally { runCatching { socket.close() } }
            }, "sleep-wake-$appId").apply { isDaemon = true }.start()
        }
    }

    private fun handleWakeSocket(appId: String, appName: String, socket: Socket) {
        socket.soTimeout = 5000
        val input = BufferedInputStream(socket.getInputStream())
        input.mark(512)
        val buf = ByteArray(512)
        val n = try { input.read(buf) } catch (_: Exception) { 0 }
        val head = if (n > 0) String(buf, 0, n, Charsets.ISO_8859_1) else ""
        val isHttp = head.startsWith("GET ") || head.startsWith("POST ") || head.startsWith("HEAD ") || head.startsWith("PUT ") || head.startsWith("OPTIONS ")
        wake(appId)
        val out = socket.getOutputStream()
        if (isHttp) {
            val body = SleepGuardCore.wakeHtml(appName).toByteArray(Charsets.UTF_8)
            val resp = "HTTP/1.1 503 Service Unavailable\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\nRetry-After: 3\r\n\r\n"
            out.write(resp.toByteArray(Charsets.UTF_8))
            out.write(body)
        } else {
            out.write("$appName is starting. Please retry in a few seconds.\n".toByteArray(Charsets.UTF_8))
        }
        out.flush()
    }

    private fun disable(id: String) {
        val rt = runtimes.remove(id) ?: return
        closeListener(rt)
        SleepingApps.markAwake(id)
    }

    private fun closeListener(rt: Runtime) {
        val s = rt.listener
        rt.listener = null
        runCatching { s?.close() }
    }

    private fun runtime(id: String): Runtime = runtimes.getOrPut(id) { Runtime() }
    private fun apps() = Apps(ctx, paths)

    private fun portOpen(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 300); true }
    } catch (_: Exception) { false }

    private fun hasConnections(port: Int): Boolean {
        return try {
            val tcp = File("/proc/net/tcp").takeIf { it.exists() }?.readText().orEmpty()
            val tcp6 = File("/proc/net/tcp6").takeIf { it.exists() }?.readText().orEmpty()
            SleepGuardCore.hasEstablishedConnection(tcp, tcp6, port)
        } catch (_: Exception) { false }
    }

    companion object {
        @Volatile var instance: SleepGuard? = null
            private set

        fun start(ctx: Context, paths: Paths): SleepGuard {
            return (instance ?: synchronized(this) {
                instance ?: SleepGuard(ctx.applicationContext, paths).also { instance = it }
            }).also { it.start() }
        }

        fun stopInstance() {
            instance?.stop()
            instance = null
        }
    }
}
