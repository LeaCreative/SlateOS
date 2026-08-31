package slate.script

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import slate.host.AppManifest
import slate.host.HostInbound
import slate.host.HostOutbound
import slate.host.PriorityClass
import slate.host.RefreshPolicy
import slate.host.SlateAppEndpoint

/**
 * [SlateAppEndpoint] backed by a JS [ScriptEngine].
 *
 * **Isolate lifecycle: one engine / isolate per running sub-app.**
 *
 * Justification:
 * - Independent 4 MB heap accounting (§6.5) without cross-app contamination
 * - Clean kill on governor overrun (close isolate = reclaim process heap slice)
 * - No shared V8/Rhino mutable state between untrusted scripts
 * Isolate create cost is amortized over a session; sharing couples failure domains.
 *
 * Process-boundary: JSON in / JSON out (+ base64 display lists). Android uses
 * androidx.javascriptengine IPC; desktop/tests use Rhino with the same surface.
 */
class JsSlateAppEndpoint(
    val scriptManifest: ScriptManifest,
    private val engine: ScriptEngine,
    private val governor: Governor = Governor(),
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    hostHeldPermissions: Set<ScriptPermission> = ScriptPermission.entries.toSet(),
    sourceCeiling: Set<ScriptPermission> = ScriptPermission.entries.toSet(),
    private val onTimerSet: (id: String, intervalMs: Long) -> Unit = { _, _ -> },
    private val onTimerClear: (id: String) -> Unit = { _ -> },
    /**
     * Values seeded into the script's store before it runs — how declared
     * settings reach a sub-app (docs/subapp-rules.md §5). Riding on the store
     * means no new binding: the script reads a setting exactly the way it reads
     * anything else it saved itself.
     */
    initialStore: Map<String, String> = emptyMap(),
    /**
     * Called when [BindingSurface] strips an adapter command for missing
     * permission. The host should emit a status event so UI is not stuck.
     */
    private val onAdapterDenied: (adapter: String, command: String) -> Unit = { _, _ -> },
) : SlateAppEndpoint, AutoCloseable {

    override val manifest: AppManifest = manifestFrom(scriptManifest)

    val gov: Governor get() = governor

    /** Permissions actually granted after host ∩ ceiling ∩ manifest. */
    val grantedPermissions: Set<ScriptPermission> =
        scriptManifest.permissions
            .intersect(hostHeldPermissions)
            .intersect(sourceCeiling)

    private val store = LinkedHashMap<String, String>().apply { putAll(initialStore) }

    /**
     * Overwrite declared settings in the running app's store.
     *
     * `docs/subapp-rules.md` §5.2 promises a script that a setting is read at
     * focus. That was only true the first time: the store was seeded in the
     * constructor and never again, so changing a value did nothing at all until
     * the link service happened to restart. Every sub-app that declares
     * settings was affected.
     *
     * Values the script wrote itself are left alone — only the declared keys
     * are replaced, so persistence (the timer's countdown, say) survives.
     */
    fun seedSettings(values: Map<String, String>) {
        for ((k, v) in values) store[k] = v
    }
    private val bindings = BindingSurface(
        script = scriptManifest.copy(permissions = grantedPermissions),
        governor = governor,
        hostHeld = hostHeldPermissions,
        sourceCeiling = sourceCeiling,
        store = store,
        nowMs = nowMs,
        onTimerSet = onTimerSet,
        onTimerClear = onTimerClear,
        appId = scriptManifest.id,
        onAdapterDenied = onAdapterDenied,
    )

    suspend fun installRuntime(
        uiJs: String = ScriptResources.read(ScriptResources.UI_JS),
        hostJs: String = ScriptResources.read(ScriptResources.HOST_JS),
        appJs: String,
    ) {
        withContext(Dispatchers.Default) {
            engine.evaluate(uiJs)
            engine.evaluate(hostJs)
            engine.evaluate(appJs)
        }
    }

    override suspend fun dispatch(msg: HostInbound): List<HostOutbound> {
        if (governor.isDisabled) {
            ScriptConsole.log(scriptManifest.id, "error", "disabled: ${governor.reason}")
            return listOf(HostOutbound.Log("error", "disabled: ${governor.reason}"))
        }
        val kind = when (msg) {
            HostInbound.Render, HostInbound.Focus -> Governor.Kind.RenderTimeout
            is HostInbound.Input, is HostInbound.SystemEvent -> Governor.Kind.EventTimeout
            else -> null
        }
        val json = HostJson.encodeInbound(msg)
        val raw = withContext(Dispatchers.Default) {
            try {
                engine.evaluate("var __slate_store = ${bindings.injectStoreJson()};")
                engine.evaluate("__slate_dispatch(" + JSONObjectQuote.quote(json) + ")")
            } catch (t: ScriptEngineException) {
                ScriptConsole.log(scriptManifest.id, "error", t.message ?: "eval")
                return@withContext "[]"
            }
        }
        val elapsed = engine.lastEvalMs
        ScriptConsole.timing(scriptManifest.id, msg::class.simpleName ?: "msg", elapsed, nowMs())
        if (kind != null && !governor.checkDuration(kind, elapsed, nowMs())) {
            val v = governor.violationLog.lastOrNull()
            if (v != null) {
                ScriptConsole.violation(
                    scriptManifest.id,
                    "${v.kind}: ${v.detail}" + if (governor.isDisabled) " (DISABLED)" else " (killed call)",
                )
            }
            return listOf(HostOutbound.Log("error", "killed: $kind ${elapsed}ms"))
        }
        val decoded = HostJson.decodeOutboundList(raw)
        decoded.filterIsInstance<HostOutbound.Log>().forEach {
            ScriptConsole.log(scriptManifest.id, it.level, it.message)
        }
        return bindings.filterOutbound(decoded)
    }

    /** Wall-clock probe of a no-op render round-trip (for Gate F / §6.4). */
    suspend fun measureRenderRoundTripMs(samples: Int = 5): Long {
        installEmptyRenderIfNeeded()
        var total = 0L
        repeat(samples) {
            dispatch(HostInbound.Render)
            total += engine.lastEvalMs
        }
        return total / samples
    }

    private var emptyInstalled = false
    private suspend fun installEmptyRenderIfNeeded() {
        if (emptyInstalled) return
        withContext(Dispatchers.Default) {
            engine.evaluate("function render(){ return []; }")
        }
        emptyInstalled = true
    }

    override fun close() {
        engine.close()
    }

    companion object {
        fun manifestFrom(script: ScriptManifest): AppManifest {
            val refresh = when {
                script.refreshPolicy.equals("periodic", true) &&
                    script.refreshIntervalMs >= 1000L ->
                    RefreshPolicy.Periodic(script.refreshIntervalMs)
                script.refreshPolicy.equals("manual", true) -> RefreshPolicy.Manual
                else -> RefreshPolicy.OnChange
            }
            return AppManifest(
                id = script.id,
                name = script.name,
                version = script.version,
                minProtocolVersion = script.minProtocolVersion,
                minHostVersion = script.minHostVersion,
                defaultPriority = PriorityClass.fromManifest(script.priority),
                refresh = refresh,
                swipeBack = script.swipeBack,
            )
        }

        fun loadTimer(
            engine: ScriptEngine,
            hostHeld: Set<ScriptPermission> = setOf(ScriptPermission.Storage),
            onTimerSet: (String, Long) -> Unit = { _, _ -> },
            onTimerClear: (String) -> Unit = {},
        ): JsSlateAppEndpoint {
            val script = ScriptResources.parseManifest(
                ScriptResources.read(ScriptResources.TIMER_MANIFEST),
            )
            return JsSlateAppEndpoint(
                scriptManifest = script,
                engine = engine,
                hostHeldPermissions = hostHeld,
                sourceCeiling = hostHeld,
                onTimerSet = onTimerSet,
                onTimerClear = onTimerClear,
            )
        }
    }
}

/** Minimal JSON string quoting. */
internal object JSONObjectQuote {
    fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (c in s) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 0x20) {
                    sb.append("\\u%04x".format(c.code))
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }
}
