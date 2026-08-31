package slate.app.host

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import slate.app.apps.ClockApp
import slate.app.apps.LauncherApp
import slate.app.apps.NotificationsApp
import slate.app.apps.TestApp
import slate.app.camera.CameraPreviewSession
import slate.app.link.LinkContention
import slate.app.link.LinkForegroundService
import slate.app.link.LinkLog
import slate.app.link.PackageUpdateGate
import slate.app.link.PhoneId
import slate.app.link.SharedLink
import slate.app.link.SlateGattClient
import slate.app.location.LocationAdapter
import slate.app.map.MapAdapter
import slate.app.news.NewsAdapter
import slate.app.nav.NavAdapter
import slate.app.repo.InstalledStore
import slate.app.repo.RepoPrefs
import slate.app.settings.WatchSettingsStore
import slate.app.notif.NotifChange
import slate.app.notif.NotifStore
import slate.app.notif.toJsonArray
import slate.app.script.AndroidJsEngine
import slate.app.script.ScriptRuntimeHost
import slate.script.ScriptConsole
import slate.compositor.Compositor
import slate.compositor.FocusReason
import slate.compositor.StackOp
import slate.dsl.displayList
import slate.frame.SdpFrame
import slate.host.HostInbound
import slate.host.HostOutbound
import slate.host.PriorityClass
import slate.input.InputEventDecoder
import slate.notif.SystemNotifCodec
import slate.session.ConfirmStatus
import slate.session.SessionClient
import slate.generated.SdpWire
import slate.session.TimeSync
import slate.session.WatchSettings
import java.util.TimeZone
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Binds [Compositor] to the GATT link and notification / nav / camera bridges.
 */
class CompositorHost(
    private val context: Context,
    private val gatt: SlateGattClient,
    private val scope: CoroutineScope,
) {
    private val hostVersion = run {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.1.0"
        } catch (_: Throwable) {
            "0.1.0"
        }
    }

    val session = SessionClient(
        phoneId = PhoneId.load(context),
        hostVersion = hostVersion,
    )

    private val controlListener: (ByteArray) -> Unit = { msg ->
        // GATT callbacks arrive on a binder thread; keep session/compositor
        // on the link scope so they never race Main or each other.
        val copy = msg.copyOf()
        scope.launch { onControlMessage(copy) }
    }
    private val inputListener: (ByteArray) -> Unit = { msg ->
        val copy = msg.copyOf()
        scope.launch { onInputMessage(copy) }
    }

    val compositor = Compositor(
        nowMs = { System.currentTimeMillis() },
        pushToWatch = { bytes ->
            if (SharedLink.benchmarkPaused) {
                LinkLog.w("pushToWatch dropped: benchmark paused")
                return@Compositor false
            }
            if (session.state != SessionClient.State.Ready) {
                LinkLog.w("pushToWatch dropped: session=${session.state}")
                return@Compositor false
            }
            // Drop an identical re-push arriving within the coalesce window.
            // Focusing an app emitted the same list three times in ~33 ms
            // (onFocus, onRender and the scheduler flush), which is six
            // messages against the watch's 20 ms drain — most were discarded
            // by the single-slot inbox, and whether the screen appeared came
            // down to which one survived.
            val now = System.currentTimeMillis()
            val digest = bytes.contentHashCode()
            if (digest == lastPushDigest && now - lastPushAtMs < PUSH_COALESCE_MS) {
                LinkLog.i("pushToWatch: skipped duplicate ${bytes.size} B list")
                return@Compositor true
            }
            lastPushDigest = digest
            lastPushAtMs = now

            // No credit gate here. One was tried (P-8) and removed: it never
            // once delivered a held list, because presses are always further
            // apart than its timeout — but it did swallow the press that
            // happened to land inside the window, so a screen opened only on
            // the *second* attempt. What actually made pushes reliable is the
            // 250 ms inter-message gap in SlateGattClient, which stops the
            // pre-display CONTROL from holding the watch's single-slot inbox
            // when the list arrives behind it.
            sendListNow(bytes)
        },
        onAdapterCommand = { appId, cmd -> handleAdapter(appId, cmd) },
        onPushDropped = { appId, reason, bytes ->
            LinkLog.w("pushToWatch DROPPED: $appId, $bytes B — $reason")
        },
        onScreenStackOp = { op ->
            session.scheduleDisplay(
                when (op) {
                    StackOp.Push -> SessionClient.PendingDisplay.Push
                    StackOp.Replace -> SessionClient.PendingDisplay.Replace
                },
            )
        },
        onScreenPop = {
            // Phone SessionClient stays Ready after HELLO (no Active state).
            // Still guard only on a live session — a pop after link-down is noise.
            if (session.state != SessionClient.State.Disconnected) {
                gatt.sendMessage(SdpFrame.CHAN_CONTROL, session.encodeScreenPop())
            }
        },
        onFocusChanged = { syncLinkRadioToFocus() },
    )

    private var tickJob: Job? = null
    private var notifJob: Job? = null
    private var confirmPollJob: Job? = null
    private var helloWatchdogJob: Job? = null
    private var helloBounceAttempts = 0
    /** Keys the wearer already read on the watch — skip on bulk re-sync. */
    private val watchClearedKeys = mutableSetOf<String>()
    private var callMonitor: slate.app.call.CallMonitor? = null
    private val clock = ClockApp()
    private val test = TestApp()
    private val notifications = NotificationsApp()

    /**
     * The app drawer. Its list is rebuilt on every focus from the installed
     * store, so a package installed mid-session shows up without a restart.
     * Only JS sub-apps live in that store — Kotlin apps are registered in code
     * and are deliberately not launchable from the watch.
     */
    // Sub-apps are reached from the watch launcher and managed in the
    // repository screen — there are deliberately no per-sub-app open helpers
    // here any more. One method per sub-app meant a code change was needed
    // before a newly installed one could be opened at all, which is backwards
    // for downloaded apps.
    private val launcher = LauncherApp {
        val prefs = RepoPrefs(context)
        val visible = InstalledStore.create(context).list()
            .filter { prefs.showsInLauncher(it.id) }
        prefs.sortByLauncherOrder(visible) { it.id }
            .map { LauncherApp.Entry(id = it.id, name = it.manifest().name) }
    }
    private val scripts = ScriptRuntimeHost(context, scope, compositor)

    private val serviceLifecycle = ServiceLifecycleOwner()
    private var navAdapter: NavAdapter? = null
    private var cameraSession: CameraPreviewSession? = null
    private var navSubscribed = false

    // Location serves any sub-app, so unlike nav/camera the subscriber has to
    // be remembered rather than assumed. Null means nothing is listening and
    // the GPS is not being held on by us.
    private var locationAdapter: LocationAdapter? = null
    private var locationSubscriberId: String? = null

    // The map holds its own location subscription rather than sharing the one
    // above: the two are independent features and only one sub-app holds focus
    // at a time, so entangling their lifecycles would buy nothing.
    private var mapAdapter: MapAdapter? = null
    private var mapSubscriberId: String? = null

    private var newsAdapter: NewsAdapter? = null
    private var newsSubscriberId: String? = null
    /** news.page JSON — delivered after input dispatch so it cannot race a push. */
    private var pendingInlineNewsEvent: Pair<String, String>? = null

    private var mediaAdapter: slate.app.media.MediaAdapter? = null
    private var mediaSubscriberId: String? = null

    private var httpAdapter: slate.app.http.HttpAdapter? = null
    private var httpSubscriberId: String? = null

    private var weatherAdapter: slate.app.weather.WeatherAdapter? = null
    private var weatherSubscriberId: String? = null
    private var calendarAdapter: slate.app.calendar.CalendarAdapter? = null
    private var calendarSubscriberId: String? = null
    private var alarmsAdapter: slate.app.alarms.AlarmsAdapter? = null
    private var alarmsSubscriberId: String? = null
    private var homeAdapter: slate.app.home.HomeAdapter? = null
    private var homeSubscriberId: String? = null
    private var healthAdapter: slate.app.health.HealthAdapter? = null
    private var healthSubscriberId: String? = null
    private val vitalsIngest by lazy { slate.app.health.VitalsIngest(context, scope) }

    /** Last SCROLL_POS offset from the watch (firmware scroll steal on old builds). */
    private var lastScrollOffset: Int = -1
    private var scrollPosDebounceJob: Job? = null
    private var scrollPosNetDelta: Int = 0

    /** Last display list pushed, for duplicate coalescing. */
    private var lastPushDigest: Int = 0
    private var lastPushAtMs: Long = 0L
    /** Last forced TX CCCD bounce for Connected-without-HELLO recovery. */
    private var lastHelloDesyncBounceMs: Long = 0L
    /** Last full GATT reconnect for HELLO recovery (rate-limited). */
    private var lastHelloReconnectMs: Long = 0L
    /**
     * Swipe-to-launcher while GATT is up but HELLO has not finished (Connected).
     * [pushToWatch] drops until Ready, so without this the gesture is a silent
     * no-op until the user disconnects — classic post-OTA symptom.
     */
    @Volatile
    private var pendingLauncherOpen = false

    /**
     * Write the pre-display CONTROL and then the display list.
     *
     * The pair shares the watch's single-slot inbox, which is why the write
     * pump spaces messages by 250 ms — see [SlateGattClient].
     */
    private fun sendListNow(bytes: ByteArray): Boolean {
        LinkLog.i("pushToWatch: ${bytes.size} B display list")
        val pre = session.takePreDisplayControl()
        val op = pre[0].toInt() and 0xFF
        val depth = compositor.stackSnapshot.size
        // The watch AppInbox is one slot. A pre-display CONTROL that sits there
        // through a face/diag paint (~230–900 ms) causes the following DISPLAY
        // to be dropped — companion logs a successful write, watch never paints.
        // Firmware already treats the first DISPLAY at remote_depth==0 as Push,
        // and defaults pending_ to Replace after every apply, so most CONTROL
        // prefixes are redundant. Only send SCREEN_PUSH when stacking on an
        // existing remote screen (depth > 1).
        val sendPre = op == SdpWire.ControlOp.SCREEN_PUSH && depth > 1
        if (sendPre) {
            gatt.sendMessage(SdpFrame.CHAN_CONTROL, pre)
        } else {
            LinkLog.i(
                "pushToWatch: skip pre-display CONTROL op=0x${op.toString(16)} " +
                    "stackDepth=$depth",
            )
        }
        return gatt.pushDisplayList(bytes)
    }

    /** Wall-clock of the last TIME_SYNC sent, for the periodic resend. */
    private var lastTimeSyncMs = 0L

    /** Phone's copy of the watch settings; see [slate.session.WatchSettings]. */
    val watchSettings = WatchSettingsStore.get(context)

    private val _confirmUi = MutableStateFlow<ConfirmUi>(ConfirmUi.Idle)
    val confirmUi: StateFlow<ConfirmUi> = _confirmUi.asStateFlow()

    /** Phone-visible trial / IMAGE_OK state (mirrors CONTROL 0xE1). */
    sealed class ConfirmUi {
        data object Idle : ConfirmUi()
        data class OnTrial(val secondsRemaining: Int) : ConfirmUi()
        data object Confirmed : ConfirmUi()
        data object StuckWarning : ConfirmUi()
    }

    fun start() {
        gatt.addControlListener(controlListener)
        gatt.addInputListener(inputListener)
        compositor.register(clock)
        compositor.register(test)
        compositor.register(notifications)
        compositor.register(launcher)
        scope.launch {
            try {
                if (PackageUpdateGate.replacedThisProcess) {
                    // After APK replace the isolated V8 process can still be
                    // dying. Binding immediately, then waiting for close on
                    // Main in onDestroy, is the post-update freeze.
                    LinkLog.i("JS seed deferred after package replace")
                    delay(400)
                    runCatching { AndroidJsEngine.forceReset() }
                    delay(200)
                }
                scripts.ensureSeeded()
                scripts.ensureTimerRegistered()
                LinkLog.i("JS packages seeded; timer ready; render IPC≈${scripts.lastRenderIpcMs}ms")
            } catch (t: Throwable) {
                ScriptConsole.log("slate.runtime", "error", "JS sandbox: ${t.message}")
                LinkLog.e("JS sandbox failed", t)
                val brick = t.message.orEmpty().contains("sandbox", ignoreCase = true) ||
                    t.message.orEmpty().contains("already bound", ignoreCase = true)
                if (brick) {
                    LinkLog.w("JS sandbox seed brick — forceReset + retry")
                    runCatching { scripts.resetRuntime() }
                    try {
                        scripts.ensureSeeded()
                        scripts.ensureTimerRegistered()
                        LinkLog.i(
                            "JS packages seeded after reset; " +
                                "render IPC≈${scripts.lastRenderIpcMs}ms",
                        )
                    } catch (t2: Throwable) {
                        ScriptConsole.log(
                            "slate.runtime",
                            "error",
                            "JS sandbox still down: ${t2.message}",
                        )
                        LinkLog.e("JS sandbox failed after reset", t2)
                    }
                }
            }
        }
        // A settings edit made anywhere in the process — the phone's settings
        // screen is a separate Activity — goes out as soon as there is a session
        // to carry it. Applying an inbound change also moves this flow, but
        // takePending() is empty in that case, so the watch is not answered back.
        scope.launch {
            watchSettings.settings.collect { sendSettingsSync() }
        }
        scope.launch {
            gatt.metrics.collect { m ->
                val wasConnected = compositor.linkConnected
                compositor.linkConnected = m.connected
                if (m.connected) {
                    if (!wasConnected) {
                        session.onLinkUp()
                        helloBounceAttempts = 0
                    }
                    if (m.notifyReady) armHelloWatchdog()
                    // No ambient base. ClockApp used to sit at the bottom of
                    // the stack, so relinquishing the last sub-app focused it
                    // and pushed its small-digit clock over the watch's own
                    // face (N-34) — visible as soon as exiting a sub-app
                    // started working reliably.
                    //
                    // It was reinstated on a correlation nobody could explain:
                    // pushes stopped landing when it was removed. Those causes
                    // are now known and fixed — the TWIM SHORTS constants
                    // (N-31), the sandbox crash (N-38) and the stale stack
                    // (N-39) — so the correlation no longer justifies it.
                    //
                    // With an empty stack the watch falls back to its own local
                    // face, which is the big-digit one and is what should be
                    // underneath a sub-app anyway (N-27 local_back).
                    //
                    // If display pushes stop landing again — dl_ok flat on diag
                    // line 3 when a sub-app is opened — the ambient base did
                    // matter and this is the change to revert.
                    startTicker()
                    startNotifBridge()
                } else {
                    cancelHelloWatchdog()
                    stopTicker()
                    stopConfirmPoll()
                    _confirmUi.value = ConfirmUi.Idle
                    SharedLink.publishConfirmUi(ConfirmUi.Idle)
                    if (wasConnected) {
                        pendingLauncherOpen = false
                        session.onLinkDown()
                        onLinkLost()
                    }
                }
            }
        }
    }

    fun stop() {
        gatt.removeControlListener(controlListener)
        gatt.removeInputListener(inputListener)
        stopTicker()
        stopConfirmPoll()
        notifJob?.cancel()
        notifJob = null
        stopCallMonitor()
        stopNav()
        stopCamera()
        // Leaving a location listener registered past the service outlives the
        // sub-app that asked for it and keeps the GPS warm for nobody.
        stopLocation()
        stopMap()
        stopNews()
        serviceLifecycle.destroy()
        scripts.close()
        // Close the shared V8 host off-thread. onDestroy runs on Main;
        // runBlocking here deadlocks if the sandbox bind still needs the
        // looper (post-update freeze until force-stop).
        AndroidJsEngine.forceResetAsync()
        _confirmUi.value = ConfirmUi.Idle
        SharedLink.publishConfirmUi(ConfirmUi.Idle)
    }




    fun setWatchProtocolVersion(version: Int) {
        compositor.watchProtocolVersion = version
    }

    fun setCredit(freeBytes: Int) {
        compositor.setCredit(freeBytes)
    }

    /** HEARTBEAT control payload while session is Ready (2 s interval). */
    fun sessionHeartbeat(): ByteArray? =
        if (session.state == SessionClient.State.Ready) session.encodeHeartbeat() else null

    /** Best-effort GOODBYE before tearing down GATT (intentional disconnect). */
    fun sendGoodbye() {
        if (session.state == SessionClient.State.Disconnected) return
        gatt.sendMessage(SdpFrame.CHAN_CONTROL, session.encodeGoodbye())
        session.onLinkDown()
    }

    private fun onControlMessage(msg: ByteArray) {
        val wasReady = session.state == SessionClient.State.Ready
        onSettingsSync(msg)
        onVitals(msg)
        val result = session.onControlMessage(msg)
        if (msg.isNotEmpty() &&
            (msg[0].toInt() and 0xFF) == SdpWire.ControlOp.HELLO_OFFER
        ) {
            val offer = session.helloOffer
            if (offer != null) {
                LinkLog.i(
                    "HELLO_OFFER fw=${offer.fwMajor}.${offer.fwMinor}.${offer.fwPatch} " +
                        "proto=${offer.protocolVersion} — ACCEPT queued",
                )
            } else {
                LinkLog.w("HELLO_OFFER received but parse failed (len=${msg.size})")
            }
        }
        for (out in result.outbound) {
            gatt.sendMessage(SdpFrame.CHAN_CONTROL, out)
        }
        // Watch Ready + phone Connected with no offer: CCCD bounce / HELLO lost.
        // CREDITS keep arriving; do not bounce on every one.
        if (session.state == SessionClient.State.Connected &&
            session.helloOffer == null &&
            msg.isNotEmpty() &&
            (msg[0].toInt() and 0xFF) == SdpWire.ControlOp.CREDIT
        ) {
            val now = System.currentTimeMillis()
            if (now - lastHelloDesyncBounceMs >= HELLO_DESYNC_BOUNCE_MIN_MS) {
                lastHelloDesyncBounceMs = now
                LinkLog.w("CREDIT while Connected without HELLO_OFFER — forcing TX CCCD bounce")
                gatt.forceResubscribeTx()
            }
        }
        session.helloOffer?.let { offer ->
            compositor.watchProtocolVersion = offer.protocolVersion
        }
        // Only a positive advertisement refreshes the window. The watch sends
        // its full buffer at depth 0 and zero while a screen is up, and zeroing
        // here would stall every push until the user went back to the face.
        // The zero case is handled by releasing credit when a screen goes away
        // (Compositor.releaseCredit) rather than by trusting this number.
        if (session.freeCreditBytes > 0) {
            compositor.setCredit(session.freeCreditBytes)
        }
        // Keep the watch clock set. The watch has no RTC battery and boots at
        // 1970, so an unsynced watch shows 00:00 forever — this is the only
        // thing that sets it until GATT CTS lands (I-12). Sending only on the
        // Ready edge meant one missed edge left the clock wrong for the whole
        // session, so also resend periodically; CONTROL traffic (heartbeats)
        // drives this often enough that no timer is needed.
        val nowMs = System.currentTimeMillis()
        if (session.state == SessionClient.State.Ready &&
            (!wasReady || nowMs - lastTimeSyncMs >= TIME_RESYNC_INTERVAL_MS)
        ) {
            lastTimeSyncMs = nowMs
            if (!wasReady) {
                // N-25: do NOT send on the Ready edge. HELLO_ACCEPT has just
                // gone out, and the watch's AppInbox holds exactly one message
                // (N-8) — anything arriving before the app task drains (20 ms)
                // is dropped with no retransmit, because these are writes
                // without response. The clock then stayed at 1970 for the whole
                // session. Send after the handshake has been consumed, and
                // repeat: the cost of a redundant 5-byte write is nothing next
                // to another 15-minute wait for the periodic resync.
                scope.launch {
                    for (delayMs in TIME_SYNC_RETRY_DELAYS_MS) {
                        delay(delayMs)
                        if (session.state != SessionClient.State.Ready) return@launch
                        if (SharedLink.benchmarkPaused) continue
                        sendTimeSync()
                    }
                }
            } else {
                sendTimeSync()
            }
        }
        if (!wasReady && session.state == SessionClient.State.Ready) {
            cancelHelloWatchdog()
            // Recover a watch left transfer_active after a cancel that never
            // sent ABORT (banner stuck, clock frozen). Harmless if idle.
            if (!SharedLink.otaTransferActive) {
                gatt.sendMessage(SdpFrame.CHAN_OTA, slate.ota.encodeAbort())
                LinkLog.i("OTA ABORT on Ready (clear stale transfer if any)")
            }
            // HELLO accepted Ambient by default; pin Android priority to match
            // and re-sync if a focused app somehow already sits on the stack.
            syncLinkRadioToFocus()
            openSettingsExchange()
            if (pendingLauncherOpen) {
                pendingLauncherOpen = false
                LinkLog.i("openLauncher: flushing deferred open (session now Ready)")
                scope.launch { openLauncher() }
            }
            val addr = SharedLink.associatedAddress
                ?: gatt.metrics.value.deviceAddress.takeIf { it.isNotBlank() }
            if (addr != null) {
                val v = LinkContention.checkInstant(
                    context,
                    addr,
                    weAreConnected = gatt.metrics.value.connected,
                )
                if (v.blocked) {
                    _confirmUi.value = ConfirmUi.StuckWarning
                    SharedLink.publishConfirmUi(ConfirmUi.StuckWarning)
                    return
                }
            }
            requestConfirmStatus()
            startConfirmPoll()
        }
        session.confirmStatus?.let { snap ->
            applyConfirmSnapshot(snap)
        }
    }

    /**
     * Stretch or tighten the BLE link to match compositor focus.
     *
     * Idle / local face / Ambient-priority → Ambient (LOW_POWER + profile 0).
     * Focused Normal/Critical apps (nav, map, launcher, …) → Active.
     * Camera preview → Streaming (HIGH).
     */
    private fun syncLinkRadioToFocus() {
        if (SharedLink.otaTransferActive) {
            gatt.setRadioDemand(SlateGattClient.RadioDemand.Streaming)
            if (session.state == SessionClient.State.Ready ||
                session.state == SessionClient.State.Connected
            ) {
                session.selectProfile(SessionClient.PROFILE_ID_STREAMING)?.let { msg ->
                    if (session.state == SessionClient.State.Ready) {
                        LinkLog.i("SET_PROFILE id=Streaming demand=Streaming (OTA)")
                        gatt.sendMessage(SdpFrame.CHAN_CONTROL, msg)
                    }
                }
            }
            return
        }
        val focused = compositor.focusedAppId
        val prio = compositor.focusedPriority
        val demand = when {
            focused == null || prio == PriorityClass.AMBIENT ->
                SlateGattClient.RadioDemand.Ambient
            focused == ScriptRuntimeHost.CAMERA_ID ->
                SlateGattClient.RadioDemand.Streaming
            else -> SlateGattClient.RadioDemand.Active
        }
        val profileId = when (demand) {
            SlateGattClient.RadioDemand.Ambient -> SessionClient.PROFILE_ID_AMBIENT
            SlateGattClient.RadioDemand.Active -> SessionClient.PROFILE_ID_ACTIVE
            SlateGattClient.RadioDemand.Streaming -> SessionClient.PROFILE_ID_STREAMING
        }
        gatt.setRadioDemand(demand)
        if (session.state == SessionClient.State.Ready ||
            session.state == SessionClient.State.Connected
        ) {
            session.selectProfile(profileId)?.let { msg ->
                if (session.state == SessionClient.State.Ready) {
                    LinkLog.i(
                        "SET_PROFILE id=$profileId demand=$demand " +
                            "focused=${focused ?: "—"}",
                    )
                    gatt.sendMessage(SdpFrame.CHAN_CONTROL, msg)
                }
            }
        }
    }

    /**
     * CONTROL 0x20 — firmware wall_clock path (pre-CTS).
     *
     * Carries **local** wall-clock, not UTC. The watch has no timezone
     * database and renders the value it is given straight, so sending a UTC
     * epoch put the face four hours behind in UTC+4. This matches CTS, which
     * is also local time — hence `apply_cts_sync` on the firmware side.
     * Recomputed on every send, so DST and travel are picked up by the
     * periodic resync.
     */
    fun sendTimeSync(nowMillis: Long = System.currentTimeMillis()) {
        if (session.state != SessionClient.State.Ready) return
        if (SharedLink.benchmarkPaused) return
        val offsetMs = TimeZone.getDefault().getOffset(nowMillis)
        val localEpoch = (nowMillis + offsetMs) / 1000L
        LinkLog.i(
            "time sync → watch: local epoch=$localEpoch " +
                "(utc=${nowMillis / 1000L}, offset=${offsetMs / 60000}min, " +
                "${TimeZone.getDefault().id})",
        )
        gatt.sendMessage(SdpFrame.CHAN_CONTROL, TimeSync.encodeUnix(localEpoch))
    }

    /**
     * CONTROL 0x21 in — the watch reporting its settings.
     *
     * Runs before [SessionClient.onControlMessage] rather than inside it: this
     * is app state, not session state, and the session client is shared with the
     * host tests where no settings store exists.
     */
    private fun onSettingsSync(msg: ByteArray) {
        if (msg.isEmpty() || (msg[0].toInt() and 0xFF) != WatchSettings.OP) return
        val incoming = WatchSettings.decode(msg) ?: run {
            LinkLog.w("settings sync: undecodable ${msg.size} B message from watch")
            return
        }
        if (watchSettings.onRemote(incoming)) {
            LinkLog.i(
                "settings ← watch (rev ${incoming.revision}): " +
                    "raise=${incoming.tiltEnabled} raiseSens=${incoming.raiseSensitivity} " +
                        "shake=${incoming.shakeEnabled} shakeSens=${incoming.shakeSensitivity} " +
                        "timeout=${incoming.wakeSeconds}s " +
                        "steps=${incoming.showSteps} diag=${incoming.showDiag} " +
                        "hr=${incoming.hrEnabled}",
            )
        } else {
            // Ours is newer or identical. Either way the watch has now told us
            // where it stands; if we are genuinely ahead, push so it converges.
            sendSettingsSync()
        }
    }

    private fun onVitals(msg: ByteArray) {
        val snap = slate.session.Vitals.parse(msg) ?: return
        LinkLog.i("vitals ← watch steps=${snap.steps} bpm=${snap.bpm}")
        vitalsIngest.onVitals(snap)
    }

    /**
     * Hand our copy to the watch.
     *
     * Fire and forget: with no session the edit stays on the phone and
     * [WatchSettingsStore.pendingSend] keeps it queued for the next connection,
     * mirroring the firmware's `take_settings_dirty()`.
     */
    fun sendSettingsSync(force: Boolean = false) {
        if (session.state != SessionClient.State.Ready) return
        if (SharedLink.benchmarkPaused) return
        val pending = watchSettings.takePending()
        if (pending == null && !force) return
        val p = pending ?: watchSettings.current()
        LinkLog.i(
            "settings → watch (rev ${p.revision}): raise=${p.tiltEnabled} " +
                "raiseSens=${p.raiseSensitivity} shake=${p.shakeEnabled} " +
                "shakeSens=${p.shakeSensitivity} " +
                "timeout=${p.wakeSeconds}s steps=${p.showSteps} diag=${p.showDiag} " +
                "hr=${p.hrEnabled} haptic=${p.hapticEnabled} " +
                "calPopup=${p.calendarPopup} notifPopup=${p.notifFullscreen} " +
                "hb=${p.heartbeatPeriodS}s popupHold=${p.popupTimeoutS}s",
        )
        gatt.sendMessage(SdpFrame.CHAN_CONTROL, WatchSettings.encode(p))
    }

    /**
     * Open the settings exchange on a fresh session.
     *
     * The watch only speaks first when it has an unsent edit, so if the phone
     * stayed quiet two sides that had both changed would sit on different values
     * indefinitely. The phone opens; the merge rule decides whose copy wins and
     * the watch answers with its own if ours is not newer.
     *
     * Delayed for the same reason as the time sync (N-25): HELLO_ACCEPT has just
     * gone out and the watch's AppInbox holds exactly one message, so anything
     * arriving before the app task drains is dropped with no retransmit.
     */
    private fun openSettingsExchange() {
        scope.launch {
            delay(SETTINGS_OPEN_DELAY_MS)
            if (session.state != SessionClient.State.Ready) return@launch
            if (SharedLink.benchmarkPaused) return@launch
            sendSettingsSync(force = true)
        }
    }

    fun requestConfirmStatus() {
        if (session.state != SessionClient.State.Ready) return
        gatt.sendMessage(SdpFrame.CHAN_CONTROL, session.encodeConfirmStatusRequest())
    }

    private fun startConfirmPoll() {
        if (confirmPollJob?.isActive == true) return
        val readyAt = System.currentTimeMillis()
        confirmPollJob = scope.launch {
            while (isActive) {
                delay(1_000)
                if (session.state != SessionClient.State.Ready) break
                requestConfirmStatus()
                val snap = session.confirmStatus
                if (snap == null) {
                    // HELLO Ready but no CONFIRM_STATUS yet (old FW) — keep Quiet.
                    if (System.currentTimeMillis() - readyAt > 15_000L &&
                        _confirmUi.value !is ConfirmUi.Confirmed
                    ) {
                        // Only warn if we already saw trial, or never got a reply
                        // after long Ready while still expecting confirm UX.
                        if (_confirmUi.value is ConfirmUi.OnTrial) {
                            _confirmUi.value = ConfirmUi.StuckWarning
                            SharedLink.publishConfirmUi(ConfirmUi.StuckWarning)
                        }
                    }
                    continue
                }
                applyConfirmSnapshot(snap)
                if (!snap.needsConfirm) {
                    // Leave Confirmed visible briefly; stop polling.
                    delay(3_000)
                    break
                }
                if (System.currentTimeMillis() - readyAt > 15_000L &&
                    snap.needsConfirm
                ) {
                    // HELLO Ready but trial never cleared — often another
                    // central stole the slot mid-dwell.
                    _confirmUi.value = ConfirmUi.StuckWarning
                    SharedLink.publishConfirmUi(ConfirmUi.StuckWarning)
                }
            }
        }
    }

    private fun stopConfirmPoll() {
        confirmPollJob?.cancel()
        confirmPollJob = null
    }

    private fun applyConfirmSnapshot(snap: ConfirmStatus.Snapshot) {
        // Log the edge: previously the only trace of a confirmed image was the
        // confirm poll going quiet, which reads exactly like the watch having
        // stopped answering.
        val prev = SharedLink.lastConfirmStatus
        if (prev == null || prev.needsConfirm != snap.needsConfirm) {
            if (snap.needsConfirm) {
                LinkLog.i("watch image ON TRIAL — ${snap.dwellMsRemaining}ms dwell remaining")
            } else {
                LinkLog.i("watch image CONFIRMED (IMAGE_OK written)")
            }
        }
        SharedLink.lastConfirmStatus = snap
        if (_confirmUi.value is ConfirmUi.StuckWarning && snap.needsConfirm) {
            SharedLink.publishConfirmUi(ConfirmUi.StuckWarning)
            return
        }
        val ui = when {
            !snap.needsConfirm -> ConfirmUi.Confirmed
            else -> ConfirmUi.OnTrial(
                secondsRemaining = ((snap.dwellMsRemaining + 999L) / 1000L)
                    .toInt()
                    .coerceAtLeast(0),
            )
        }
        _confirmUi.value = ui
        SharedLink.publishConfirmUi(ui)
    }

    private fun onInputMessage(msg: ByteArray) {
        // Watch → phone notification body request (INPUT extension 0xE2).
        SystemNotifCodec.decodeNotifReq(msg)?.let { key ->
            scope.launch { handleNotifBodyRequest(key) }
            return
        }
        val input = InputEventDecoder.decode(msg) ?: return
        scope.launch {
            // Current firmware with have_scroll steals UP/DOWN only when the
            // list declared SCROLL_REGION, emitting SCROLL_POS instead of SWIPE.
            // Empty paging sentinels were removed from launcher/news/calendar
            // so those apps get real SWIPE; this path remains for true scroll
            // content. Coalesce multi-step offset bursts into one page turn.
            if (input.op == SdpWire.InputOp.SCROLL_POS) {
                val offset = input.distance
                val prev = lastScrollOffset
                lastScrollOffset = offset
                if (prev >= 0 && offset != prev) {
                    scrollPosNetDelta += offset - prev
                    scrollPosDebounceJob?.cancel()
                    scrollPosDebounceJob = scope.launch {
                        delay(SCROLL_POS_DEBOUNCE_MS)
                        val delta = scrollPosNetDelta
                        scrollPosNetDelta = 0
                        if (delta == 0) return@launch
                        val dir = if (delta > 0) {
                            SdpWire.SwipeDir.UP
                        } else {
                            SdpWire.SwipeDir.DOWN
                        }
                        LinkLog.i("SCROLL_POS net=$delta — synthetic swipe dir=$dir")
                        compositor.dispatchInput(
                            HostInbound.Input(op = SdpWire.InputOp.SWIPE, dir = dir),
                        )
                        flushPendingInlineNewsEvent()
                        launcher.takePendingLaunch()?.let { launchFromLauncher(it) }
                    }
                }
                return@launch
            }
            lastScrollOffset = -1
            scrollPosNetDelta = 0
            scrollPosDebounceJob?.cancel()
            scrollPosDebounceJob = null
            // Swipe right-to-left:
            //   • Face (no focused app) / launcher → open or re-focus launcher
            //   • Focused app with swipeBack (default) → BACK (detail→list→relinquish)
            //   • Focused app with swipeBack=false → pass LEFT through (e.g. Slide Puzzle)
            // Face→Settings→Launcher keep their dedicated gestures on the watch;
            // this host intercept must not steal BACK from notification detail.
            if (input.op == SdpWire.InputOp.SWIPE &&
                input.dir == SdpWire.SwipeDir.LEFT
            ) {
                val focused = compositor.focusedAppId
                when {
                    focused == null || focused == LauncherApp.APP_ID -> {
                        LinkLog.i("swipe LEFT — opening launcher " +
                            "(focused=$focused)")
                        openLauncher()
                        return@launch
                    }
                    compositor.focusedSwipeBackEnabled() -> {
                        LinkLog.i("swipe LEFT — BACK for focused=$focused")
                        compositor.dispatchInput(
                            HostInbound.Input(op = SdpWire.InputOp.BACK),
                        )
                        return@launch
                    }
                    else -> {
                        LinkLog.i(
                            "swipe LEFT — passed to focused=$focused " +
                                "(manifest swipeBack=false)",
                        )
                        // Fall through to dispatchInput(input) as LEFT.
                    }
                }
            }
            if (input.op == SdpWire.InputOp.SWIPE) {
                // Every swipe that is not the launcher gesture, so a direction
                // that never arrives is visible in the log rather than silent.
                LinkLog.i("swipe dir=${input.dir} — passed to focused app")
            }
            compositor.dispatchInput(input)
            flushPendingInlineNewsEvent()
            // A tapped row cannot focus another app itself — sub-apps have no
            // such authority — so it parks the id and the host acts on it.
            launcher.takePendingLaunch()?.let { launchFromLauncher(it) }
        }
    }

    private fun handleNotifBodyRequest(key: String) {
        val item = NotifStore.getByWireKey(key)
        if (item == null) {
            LinkLog.w("NOTIF_REQ unknown key=$key")
            // Still reply so the watch leaves the "..." waiting state.
            gatt.sendMessage(
                SdpFrame.CHAN_SYSTEM,
                SystemNotifCodec.encodeBody(key, ""),
            )
            return
        }
        val body = listOf(item.title, item.text)
            .filter { it.isNotBlank() }
            .joinToString("\n")
            .ifBlank { item.appLabel }
        gatt.sendMessage(
            SdpFrame.CHAN_SYSTEM,
            SystemNotifCodec.encodeBody(key, body),
        )
        // Treat body fetch as read-on-watch: do not re-UPSERT on reconnect.
        watchClearedKeys.add(item.key)
        watchClearedKeys.add(key)
        LinkLog.i("NOTIF_REQ body sent key=$key (${body.length} chars)")
    }

    /**
     * Tell the user on the watch that a sub-app did not start.
     *
     * Without this the tap does nothing at all: the launcher closes, no screen
     * arrives, and the watch is left on whatever was underneath. "Nothing
     * happened" is indistinguishable from a dropped push, and it is the exact
     * ambiguity N-47 was filed about on the display path.
     */
    private suspend fun showLaunchFailure(appId: String, cause: Throwable) {
        val name = try {
            InstalledStore.create(context).get(appId)?.manifest()?.name ?: appId
        } catch (_: Throwable) {
            appId
        }
        val bytes = displayList {
            palette(0, slate.wire.Colors.BLACK)
            palette(1, slate.wire.Colors.WHITE)
            palette(2, slate.wire.rgb(0xFD20))
            clear(slate.wire.pal(0))
            textScaled(
                font = 1, x = 120, y = 78, align = SdpWire.Align.CENTER,
                color = slate.wire.pal(2), scale = 2, text = "Did not start",
            )
            textScaled(
                font = 1, x = 120, y = 110, align = SdpWire.Align.CENTER,
                color = slate.wire.pal(1), scale = 2, text = name.take(16),
            )
            textScaled(
                font = 1, x = 120, y = 140, align = SdpWire.Align.CENTER,
                color = slate.wire.pal(1), scale = 1, text = "See the phone log",
            )
            commit()
        }
        compositor.pushSystemScreen(bytes)
    }

    /** Swipe-left, or the phone-side button. */
    suspend fun openLauncher() {
        // metrics and the compositor flag can briefly disagree after a reconnect
        // race; prefer the live GATT reading so a Ready session is not denied.
        if (!compositor.linkConnected && gatt.metrics.value.connected) {
            LinkLog.w("openLauncher: repairing linkConnected from GATT metrics")
            compositor.linkConnected = true
        }
        if (!compositor.linkConnected) {
            LinkLog.w(
                "openLauncher: linkConnected=false " +
                    "(session=${session.state}) — watch may have shown Not connected",
            )
        }
        // Display lists only go out in Ready. Remember the gesture so the
        // Ready edge can open the drawer instead of requiring a reconnect.
        if (session.state != SessionClient.State.Ready) {
            pendingLauncherOpen = true
            LinkLog.i(
                "openLauncher: deferred until Ready " +
                    "(session=${session.state}, linkConnected=${compositor.linkConnected})",
            )
            // CREDIT without HELLO_OFFER means the watch is Ready and the phone
            // is not — a wedged CCCD bounce leaves this state permanent. Force
            // a fresh TX subscribe edge rather than no-op "already in flight".
            gatt.forceResubscribeTx()
            // If the bounce reports success but HELLO never arrives (bonded
            // CCCD restore / stack desync), escalate to a full GATT reconnect
            // so the launcher is not stuck deferred forever.
            scope.launch {
                delay(HELLO_BOUNCE_VERIFY_MS)
                if (session.state == SessionClient.State.Ready) return@launch
                if (session.state != SessionClient.State.Connected) return@launch
                recoverHelloByReconnect(
                    "post-bounce still Connected helloOffer=" +
                        (session.helloOffer != null),
                )
            }
            return
        }
        pendingLauncherOpen = false
        val already = compositor.focusedAppId == LauncherApp.APP_ID
        val deny = compositor.requestFocus(
            LauncherApp.APP_ID,
            PriorityClass.NORMAL,
            FocusReason.UserNavigation,
            if (already) StackOp.Replace else StackOp.Push,
        )
        if (deny != null) {
            LinkLog.i("openLauncher: DENIED — $deny (session=${session.state})")
        }
    }

    /**
     * Replace the launcher with the chosen sub-app rather than stacking on it,
     * so BACK from the sub-app returns to the watch face, not to the drawer.
     *
     * Registration is allowed to fail. A sub-app is downloaded JavaScript and
     * its runtime is a bindable system service that can be reclaimed; neither
     * is reliable enough to put the BLE link behind. This used to be unguarded,
     * so a failure inside `ensureRegistered` propagated out of the coroutine in
     * [onInputMessage] and killed the companion — the watch then sat on the
     * sub-app's retained screen while the phone came back knowing nothing about
     * it, which is the state the operator hit needing a reconnect.
     */
    private suspend fun launchFromLauncher(appId: String) {
        try {
            scripts.ensureRegistered(appId)
        } catch (t: Throwable) {
            val msg = t.message.orEmpty()
            val sandboxBrick =
                msg.contains("sandbox", ignoreCase = true) ||
                    msg.contains("already bound", ignoreCase = true)
            if (sandboxBrick) {
                LinkLog.w("launcher: $appId sandbox fault — reset + retry (${t.message})")
                scripts.evict(appId)
                runCatching { scripts.resetRuntime() }
                try {
                    scripts.ensureRegistered(appId)
                } catch (t2: Throwable) {
                    LinkLog.e("launcher: $appId failed to start after sandbox reset", t2)
                    ScriptConsole.log(appId, "error", "failed to start: ${t2.message}")
                    showLaunchFailure(appId, t2)
                    return
                }
            } else {
                LinkLog.e("launcher: $appId failed to start", t)
                ScriptConsole.log(appId, "error", "failed to start: ${t.message}")
                showLaunchFailure(appId, t)
                return
            }
        }
        val deny = compositor.requestFocus(
            appId,
            PriorityClass.NORMAL,
            FocusReason.UserNavigation,
            StackOp.Replace,
        )
        LinkLog.i("launcher -> $appId" + if (deny != null) " DENIED: $deny" else "")
        // Focus can succeed while the app yields nothing to draw — a script
        // that threw, or one whose list never got past maybePush. Without this
        // the log shows a successful launch and the watch shows the old screen.
        if (deny == null && compositor.focusedAppId == appId &&
            !compositor.lastPushSucceededFor(appId)
        ) {
            LinkLog.w("launcher -> $appId focused but produced NO display list")
        }
    }

    suspend fun openTestApp() {
        // Timestamped either side of requestFocus: the press itself was never
        // logged, so "nothing is happening" could not be distinguished from
        // "the push has not been issued yet".
        val t0 = System.currentTimeMillis()
        LinkLog.i(
            "openTestApp: requesting focus " +
                "(session=${session.state}, linkConnected=${compositor.linkConnected})",
        )
        val deny = compositor.requestFocus(
            test.manifest.id,
            PriorityClass.NORMAL,
            FocusReason.UserNavigation,
            StackOp.Push,
        )
        LinkLog.i(
            "openTestApp: focus returned after ${System.currentTimeMillis() - t0}ms" +
                if (deny != null) " — DENIED: $deny" else "",
        )
    }

    suspend fun openNotifications() {
        pushNotifSnapshotToApp()
        compositor.requestFocus(
            notifications.manifest.id,
            PriorityClass.NORMAL,
            FocusReason.UserNavigation,
            StackOp.Push,
        )
    }

    private fun onLinkLost() {
        navAdapter?.notifyDisconnected()
        stopCamera()
        stopCallMonitor()
        // resetStack() below drops every sub-app's screen, so the app that
        // subscribed can no longer draw a fix and has no way to unsubscribe.
        // Holding the GPS on for it would be a battery leak triggered by a
        // dropped connection (N-39 was the same class of bug: host state
        // surviving a link the watch had already forgotten).
        stopLocation()
        // The watch reverts to its local face on disconnect, so anything left
        // on the host's stack is stale the moment the link drops.
        scope.launch { compositor.resetStack() }
    }

    private fun startNotifBridge() {
        if (notifJob?.isActive == true) return
        notifJob = scope.launch {
            // Wait for session Ready (post-accept CREDIT), not merely GATT up.
            // A 3 s timer from connect still overlapped HELLO and dumped ~30
            // SYSTEM upserts ahead of any DISPLAY in the FIFO write queue.
            while (compositor.linkConnected &&
                session.state != SessionClient.State.Ready
            ) {
                delay(100L)
            }
            if (!compositor.linkConnected ||
                session.state != SessionClient.State.Ready
            ) {
                return@launch
            }
            delay(NOTIF_SYNC_DEFER_MS)
            if (!compositor.linkConnected ||
                session.state != SessionClient.State.Ready
            ) {
                return@launch
            }
            if (!SharedLink.benchmarkPaused) {
                syncAllToSystemChannel()
            } else {
                LinkLog.i("notif bulk-sync skipped — OTA/benchmark paused")
            }
            pushNotifSnapshotToApp()
            startCallMonitor()
            NotifStore.changes.collect { change ->
                when (change) {
                    is NotifChange.Upserted -> {
                        val n = change.item
                        if (n.key in watchClearedKeys) {
                            return@collect
                        }
                        if (SharedLink.benchmarkPaused) {
                            return@collect
                        }
                        // Call-category ongoing posts: CallMonitor owns the
                        // CALL_ALERT path when telephony is available; still
                        // mirror a stub so the shade lists it, but never
                        // auto-INTERRUPT. NLS resync must stay silent.
                        // Full-screen notif ALERT popup was rolled back —
                        // stubs only wake + DOUBLE + shade.
                        gatt.sendMessage(
                            SdpFrame.CHAN_SYSTEM,
                            encodeStub(n, silent = change.silent),
                        )
                        pushNotifSnapshotToApp()
                        if (!change.silent) {
                            maybeCallFallback(n)
                        }
                    }
                    is NotifChange.Removed -> {
                        watchClearedKeys.remove(change.key)
                        gatt.sendMessage(
                            SdpFrame.CHAN_SYSTEM,
                            SystemNotifCodec.encodeRemove(change.key),
                        )
                        pushNotifSnapshotToApp()
                    }
                    NotifChange.Cleared -> {
                        watchClearedKeys.clear()
                        gatt.sendMessage(SdpFrame.CHAN_SYSTEM, SystemNotifCodec.encodeClearAll())
                        pushNotifSnapshotToApp()
                    }
                }
            }
        }
    }

    private fun encodeStub(
        n: slate.app.notif.NotifItem,
        silent: Boolean = false,
    ): ByteArray {
        return SystemNotifCodec.encodeUpsert(
            key = n.key,
            category = n.icon.category.atlasId,
            monogram = n.icon.monogram,
            title = n.title.take(32),
            text = "",
            whenEpochSec = n.whenMs / 1000L,
            ongoing = n.ongoing,
            clearable = n.clearable,
            silent = silent,
        )
    }

    /** When Telephony is unavailable, raise CALL_ALERT from call-category notifs. */
    private fun maybeCallFallback(n: slate.app.notif.NotifItem) {
        if (callMonitor?.telephonyActive == true) return
        if (n.category != slate.notif.NotifIconCategory.CALL) return
        if (!n.ongoing) return
        val who = n.title.ifBlank { n.appLabel }.ifBlank { "Call" }
        gatt.sendMessage(SdpFrame.CHAN_SYSTEM, SystemNotifCodec.encodeCallAlert(who))
    }

    @Suppress("UNUSED_PARAMETER")
    private suspend fun maybeInterrupt(packageName: String, importance: Int) {
        // Local shade + vibes replaced INTERRUPT focus for notifications.
    }

    private suspend fun pushNotifSnapshotToApp() {
        val json = JSONObject()
            .put("items", NotifStore.snapshot.value.toJsonArray())
            .toString()
        compositor.dispatchSystemEvent(NotificationsApp.ID, NotificationsApp.SOURCE, json)
    }

    private fun syncAllToSystemChannel() {
        // Reconnect / Ready shade restore — silent so the watch does not treat
        // every retained stub as a brand-new alert (wake + DOUBLE haptic).
        for (n in NotifStore.snapshot.value) {
            if (n.key in watchClearedKeys) continue
            gatt.sendMessage(SdpFrame.CHAN_SYSTEM, encodeStub(n, silent = true))
        }
    }

    private fun startCallMonitor() {
        if (callMonitor != null) return
        callMonitor = slate.app.call.CallMonitor(context) { event ->
            scope.launch {
                when (event) {
                    is slate.app.call.CallMonitor.Event.Ringing -> {
                        gatt.sendMessage(
                            SdpFrame.CHAN_SYSTEM,
                            SystemNotifCodec.encodeCallAlert(event.caller),
                        )
                    }
                    slate.app.call.CallMonitor.Event.Idle -> {
                        gatt.sendMessage(
                            SdpFrame.CHAN_SYSTEM,
                            SystemNotifCodec.encodeCallEnd(),
                        )
                    }
                }
            }
        }
        callMonitor?.start()
    }

    private fun stopCallMonitor() {
        callMonitor?.stop()
        callMonitor = null
    }

    private fun handleAdapter(appId: String, cmd: HostOutbound.AdapterCommand) {
        when (cmd.adapter) {
            "notifications" -> handleNotifAdapter(cmd)
            "nav" -> handleNavAdapter(cmd)
            "camera" -> handleCameraAdapter(cmd)
            "haptic" -> handleHaptic(cmd)
            "phone" -> handlePhoneAdapter(cmd)
            "location" -> handleLocationAdapter(appId, cmd)
            "map" -> handleMapAdapter(appId, cmd)
            "news" -> handleNewsAdapter(appId, cmd)
            "media" -> handleMediaAdapter(appId, cmd)
            "http" -> handleHttpAdapter(appId, cmd)
            "weather" -> handleWeatherAdapter(appId, cmd)
            "calendar" -> handleCalendarAdapter(appId, cmd)
            "alarms" -> handleAlarmsAdapter(appId, cmd)
            "home" -> handleHomeAdapter(appId, cmd)
            "health" -> handleHealthAdapter(appId, cmd)
            else -> Unit
        }
    }

    /**
     * Official news reader: host fetches RSS/Atom; JS draws titles and pages.
     */
    private fun handleNewsAdapter(appId: String, cmd: HostOutbound.AdapterCommand) {
        when (cmd.command) {
            "list" -> {
                val feedUrl = try {
                    JSONObject(cmd.payloadJson).optString("feedUrl", "")
                } catch (_: Throwable) {
                    ""
                }
                if (newsAdapter == null || newsSubscriberId != appId) {
                    stopNews()
                    newsSubscriberId = appId
                    newsAdapter = NewsAdapter(
                        scope = scope,
                        onEvent = { json ->
                            val target = newsSubscriberId ?: return@NewsAdapter
                            scope.launch { compositor.dispatchSystemEvent(target, "news", json) }
                        },
                    )
                }
                newsAdapter?.list(feedUrl)
                LinkLog.i("news.list for $appId")
            }
            "page" -> {
                val o = try {
                    JSONObject(cmd.payloadJson)
                } catch (_: Throwable) {
                    return
                }
                val id = o.optString("id", "")
                val page = o.optInt("page", 0)
                if (id.isBlank()) return
                if (newsAdapter == null || newsSubscriberId != appId) {
                    LinkLog.w("news.page with no active list for $appId")
                    return
                }
                val json = newsAdapter?.page(id, page) ?: return
                pendingInlineNewsEvent = appId to json
                LinkLog.i("news.page for $appId id=${id.take(40)} p=$page")
            }
            "stop" -> {
                if (newsSubscriberId == appId || newsSubscriberId == null) {
                    stopNews()
                    LinkLog.i("news.stop for $appId")
                }
            }
        }
    }

    private fun stopNews() {
        newsAdapter?.stop()
        newsAdapter = null
        newsSubscriberId = null
        pendingInlineNewsEvent = null
    }

    private suspend fun flushPendingInlineNewsEvent() {
        val pending = pendingInlineNewsEvent
        if (pending == null) return
        pendingInlineNewsEvent = null
        compositor.dispatchSystemEvent(pending.first, "news", pending.second)
    }

    private fun handleMediaAdapter(appId: String, cmd: HostOutbound.AdapterCommand) {
        when (cmd.command) {
            "subscribe" -> {
                if (mediaAdapter == null || mediaSubscriberId != appId) {
                    stopMedia()
                    mediaSubscriberId = appId
                    mediaAdapter = slate.app.media.MediaAdapter(context) { json ->
                        val target = mediaSubscriberId ?: return@MediaAdapter
                        scope.launch { compositor.dispatchSystemEvent(target, "media", json) }
                    }
                }
                mediaAdapter?.subscribe()
                LinkLog.i("media.subscribe for $appId")
            }
            "unsubscribe" -> {
                if (mediaSubscriberId == appId || mediaSubscriberId == null) {
                    stopMedia()
                    LinkLog.i("media.unsubscribe for $appId")
                }
            }
            "play" -> mediaAdapter?.play()
            "pause" -> mediaAdapter?.pause()
            "next" -> mediaAdapter?.next()
            "previous" -> mediaAdapter?.previous()
        }
    }

    private fun stopMedia() {
        mediaAdapter?.unsubscribe()
        mediaAdapter = null
        mediaSubscriberId = null
    }

    private fun handleHttpAdapter(appId: String, cmd: HostOutbound.AdapterCommand) {
        val o = try {
            JSONObject(cmd.payloadJson)
        } catch (_: Throwable) {
            return
        }
        if (httpAdapter == null || httpSubscriberId != appId) {
            httpAdapter?.stop()
            httpSubscriberId = appId
            httpAdapter = slate.app.http.HttpAdapter(scope) { json ->
                val target = httpSubscriberId ?: return@HttpAdapter
                scope.launch { compositor.dispatchSystemEvent(target, "http", json) }
            }
        }
        val id = o.optString("id", "")
        val url = o.optString("url", "")
        when (cmd.command) {
            "get" -> {
                httpAdapter?.get(id, url)
                LinkLog.i("http.get for $appId ${url.take(60)}")
            }
            "post" -> {
                val body = if (o.has("body") && !o.isNull("body")) o.getString("body") else null
                httpAdapter?.post(id, url, body)
                LinkLog.i("http.post for $appId ${url.take(60)}")
            }
            "cancel" -> httpAdapter?.cancel(id)
            "stop" -> {
                if (httpSubscriberId == appId || httpSubscriberId == null) {
                    httpAdapter?.stop()
                    httpAdapter = null
                    httpSubscriberId = null
                }
            }
        }
    }

    private fun handleWeatherAdapter(appId: String, cmd: HostOutbound.AdapterCommand) {
        when (cmd.command) {
            "fetch" -> {
                val o = try {
                    JSONObject(cmd.payloadJson)
                } catch (_: Throwable) {
                    JSONObject()
                }
                val lat = if (o.has("lat") && !o.isNull("lat")) o.optDouble("lat") else null
                val lon = if (o.has("lon") && !o.isNull("lon")) o.optDouble("lon") else null
                if (weatherAdapter == null || weatherSubscriberId != appId) {
                    stopWeather()
                    weatherSubscriberId = appId
                    weatherAdapter = slate.app.weather.WeatherAdapter(context, scope) { json ->
                        val target = weatherSubscriberId ?: return@WeatherAdapter
                        scope.launch { compositor.dispatchSystemEvent(target, "weather", json) }
                    }
                }
                weatherAdapter?.fetch(lat, lon)
                LinkLog.i("weather.fetch for $appId")
            }
            "stop" -> {
                if (weatherSubscriberId == appId || weatherSubscriberId == null) {
                    stopWeather()
                    LinkLog.i("weather.stop for $appId")
                }
            }
        }
    }

    private fun stopWeather() {
        weatherAdapter?.stop()
        weatherAdapter = null
        weatherSubscriberId = null
    }

    private fun handleCalendarAdapter(appId: String, cmd: HostOutbound.AdapterCommand) {
        when (cmd.command) {
            "fetch" -> {
                val limit = try {
                    JSONObject(cmd.payloadJson).optInt("limit", 12)
                } catch (_: Throwable) {
                    5
                }
                if (calendarAdapter == null || calendarSubscriberId != appId) {
                    stopCalendar()
                    calendarSubscriberId = appId
                    calendarAdapter = slate.app.calendar.CalendarAdapter(context, scope) { json ->
                        val target = calendarSubscriberId ?: return@CalendarAdapter
                        scope.launch { compositor.dispatchSystemEvent(target, "calendar", json) }
                    }
                }
                calendarAdapter?.fetch(limit)
                LinkLog.i("calendar.fetch for $appId")
            }
            "stop" -> {
                if (calendarSubscriberId == appId || calendarSubscriberId == null) {
                    stopCalendar()
                }
            }
        }
    }

    private fun stopCalendar() {
        calendarAdapter?.stop()
        calendarAdapter = null
        calendarSubscriberId = null
    }

    private fun handleAlarmsAdapter(appId: String, cmd: HostOutbound.AdapterCommand) {
        if (alarmsAdapter == null || alarmsSubscriberId != appId) {
            alarmsSubscriberId = appId
            alarmsAdapter = slate.app.alarms.AlarmsAdapter(context) { json ->
                val target = alarmsSubscriberId ?: return@AlarmsAdapter
                scope.launch { compositor.dispatchSystemEvent(target, "alarms", json) }
            }
        }
        val o = try {
            JSONObject(cmd.payloadJson)
        } catch (_: Throwable) {
            JSONObject()
        }
        when (cmd.command) {
            "set" -> {
                alarmsAdapter?.set(
                    whenMs = o.optLong("whenMs", 0L),
                    label = o.optString("label", ""),
                    idIn = o.optString("id", ""),
                )
            }
            "cancel" -> alarmsAdapter?.cancel(o.optString("id", ""))
            "list" -> alarmsAdapter?.list()
            "stop" -> {
                if (alarmsSubscriberId == appId || alarmsSubscriberId == null) {
                    alarmsAdapter?.stop()
                    alarmsAdapter = null
                    alarmsSubscriberId = null
                }
            }
        }
    }

    private fun handleHomeAdapter(appId: String, cmd: HostOutbound.AdapterCommand) {
        if (homeAdapter == null || homeSubscriberId != appId) {
            stopHome()
            homeSubscriberId = appId
            homeAdapter = slate.app.home.HomeAdapter(context, appId, scope) { json ->
                val target = homeSubscriberId ?: return@HomeAdapter
                scope.launch { compositor.dispatchSystemEvent(target, "home", json) }
            }
        }
        val o = try {
            JSONObject(cmd.payloadJson)
        } catch (_: Throwable) {
            JSONObject()
        }
        when (cmd.command) {
            "refresh" -> homeAdapter?.refresh()
            "toggle" -> homeAdapter?.toggle(o.optString("entityId", ""))
            "set" -> {
                val brightness = if (o.has("brightness") && !o.isNull("brightness")) {
                    o.optInt("brightness")
                } else {
                    null
                }
                homeAdapter?.set(o.optString("entityId", ""), brightness)
            }
            "stop" -> {
                if (homeSubscriberId == appId || homeSubscriberId == null) {
                    stopHome()
                }
            }
        }
    }

    private fun stopHome() {
        homeAdapter?.stop()
        homeAdapter = null
        homeSubscriberId = null
    }

    private fun handleHealthAdapter(appId: String, cmd: HostOutbound.AdapterCommand) {
        if (healthAdapter == null || healthSubscriberId != appId) {
            stopHealth()
            healthSubscriberId = appId
            healthAdapter = slate.app.health.HealthAdapter(context, scope, vitalsIngest) { json ->
                val target = healthSubscriberId ?: return@HealthAdapter
                scope.launch { compositor.dispatchSystemEvent(target, "health", json) }
            }
        }
        when (cmd.command) {
            "fetch" -> healthAdapter?.fetch()
            "watch" -> healthAdapter?.watch()
            "stop" -> {
                if (healthSubscriberId == appId || healthSubscriberId == null) {
                    stopHealth()
                }
            }
        }
    }

    private fun stopHealth() {
        healthAdapter?.stop()
        healthAdapter = null
        healthSubscriberId = null
    }

    /**
     * The OSM vector map.
     *
     * The host owns the screen while this is running: [MapAdapter] renders the
     * map and pushes it with [Compositor.pushHostDisplayList], the same
     * privileged path the camera preview uses. The sub-app draws status screens
     * only, and declares `refreshPolicy: "manual"` so the compositor does not
     * repaint it over the map.
     *
     * There is no refresh command to handle, by design — see `slate.map` in
     * shared-js/slate_host.js. The companion decides when to redraw.
     */
    private fun handleMapAdapter(appId: String, cmd: HostOutbound.AdapterCommand) {
        when (cmd.command) {
            "subscribe" -> {
                val radius = try {
                    JSONObject(cmd.payloadJson).optDouble("radiusM", MapAdapter.DEFAULT_RADIUS_M)
                } catch (_: Throwable) {
                    MapAdapter.DEFAULT_RADIUS_M
                }
                stopMap()
                mapSubscriberId = appId
                mapAdapter = MapAdapter(
                    context = context,
                    scope = scope,
                    onDisplayList = { bytes ->
                        val target = mapSubscriberId ?: return@MapAdapter
                        scope.launch { compositor.pushHostDisplayList(target, bytes) }
                    },
                    onStatus = { json ->
                        val target = mapSubscriberId ?: return@MapAdapter
                        scope.launch { compositor.dispatchSystemEvent(target, "map", json) }
                    },
                ).also { it.start(radius) }
                LinkLog.i("map.subscribe for $appId r=${radius.toInt()}m")
            }
            "unsubscribe" -> {
                if (mapSubscriberId == appId || mapSubscriberId == null) {
                    stopMap()
                    LinkLog.i("map.unsubscribe for $appId")
                }
            }
        }
    }

    private fun stopMap() {
        mapAdapter?.stop()
        mapAdapter = null
        mapSubscriberId = null
    }

    /**
     * The phone's position, for whichever sub-app asked.
     *
     * Unlike nav and camera, this is not bound to one app id: the subscriber is
     * whoever issued the command, so any sub-app holding the `location`
     * permission can use it. The permission check itself already happened —
     * `BindingSurface.filterOutbound` drops a location command from an app that
     * does not declare it, so a command arriving here is authorised.
     *
     * One subscriber at a time. A second subscribe replaces the first rather
     * than running two listeners, and the previous app is told it lost the
     * stream instead of simply going quiet.
     */
    private fun handleLocationAdapter(appId: String, cmd: HostOutbound.AdapterCommand) {
        when (cmd.command) {
            "subscribe", "request" -> {
                val o = try {
                    JSONObject(cmd.payloadJson)
                } catch (_: Throwable) {
                    JSONObject()
                }
                if (locationSubscriberId != null && locationSubscriberId != appId) {
                    emitLocationStatus(locationSubscriberId!!, "unavailable")
                }
                stopLocation()
                locationSubscriberId = appId
                val adapter = LocationAdapter(context) { json ->
                    val target = locationSubscriberId ?: return@LocationAdapter
                    scope.launch {
                        compositor.dispatchSystemEvent(target, "location", json)
                    }
                }
                locationAdapter = adapter
                val status = if (cmd.command == "request") {
                    adapter.requestSingle()
                } else {
                    adapter.subscribe(
                        minIntervalMs = o.optLong("minIntervalMs", 5000L),
                        minDistanceM = o.optDouble("minDistanceM", 0.0).toFloat(),
                    )
                }
                LinkLog.i("location.${cmd.command} for $appId -> ${status.wire}")
                // A terminal state means no fix is ever coming; do not leave a
                // listener and a subscriber id behind pretending otherwise.
                if (status != LocationAdapter.Status.Searching) stopLocation()
            }
            "unsubscribe" -> {
                if (locationSubscriberId == appId || locationSubscriberId == null) {
                    stopLocation()
                    LinkLog.i("location.unsubscribe for $appId")
                }
            }
        }
    }

    private fun emitLocationStatus(appId: String, state: String) {
        val json = JSONObject().put("type", "status").put("state", state).toString()
        scope.launch { compositor.dispatchSystemEvent(appId, "location", json) }
    }

    private fun stopLocation() {
        locationAdapter?.stop()
        locationAdapter = null
        locationSubscriberId = null
    }

    private fun handleNotifAdapter(cmd: HostOutbound.AdapterCommand) {
        when (cmd.command) {
            "action" -> {
                try {
                    val o = JSONObject(cmd.payloadJson)
                    val key = o.getString("key")
                    val actionId = o.getString("actionId")
                    if (!NotifStore.invokeAction(key, actionId)) {
                        LinkLog.w("notif action missed $key/$actionId")
                    }
                } catch (t: Throwable) {
                    LinkLog.e("notif adapter", t)
                }
            }
        }
    }

    private fun handleNavAdapter(cmd: HostOutbound.AdapterCommand) {
        when (cmd.command) {
            "subscribe" -> {
                if (navAdapter == null) {
                    navAdapter = NavAdapter(context, scope) { m ->
                        if (!navSubscribed) return@NavAdapter
                        scope.launch {
                            compositor.dispatchSystemEvent(
                                ScriptRuntimeHost.NAV_ID,
                                "nav",
                                m.toJson(),
                            )
                        }
                    }
                }
                navSubscribed = true
                navAdapter?.start()
                navAdapter?.replayLast()
            }
            "unsubscribe" -> {
                navSubscribed = false
                // Keep OsmAnd bound so the next open has a live last-maneuver.
            }
            "demo" -> {
                val kind = try {
                    JSONObject(cmd.payloadJson).optString("kind", "left")
                } catch (_: Throwable) {
                    "left"
                }
                if (navAdapter == null) {
                    handleNavAdapter(
                        HostOutbound.AdapterCommand("nav", "subscribe", "{}"),
                    )
                }
                navAdapter?.injectDemo(kind)
            }
        }
    }

    private fun handleCameraAdapter(cmd: HostOutbound.AdapterCommand) {
        when (cmd.command) {
            "start" -> {
                val o = try {
                    JSONObject(cmd.payloadJson)
                } catch (_: Throwable) {
                    JSONObject()
                }
                stopCamera()
                val session = CameraPreviewSession(
                    context = context,
                    lifecycleOwner = serviceLifecycle,
                    onPatchList = { bytes ->
                        scope.launch {
                            compositor.pushHostDisplayList(ScriptRuntimeHost.CAMERA_ID, bytes)
                        }
                    },
                    onStatus = { state, fps ->
                        scope.launch {
                            val json = JSONObject()
                                .put("type", "status")
                                .put("state", state)
                                .put("fpsHint", fps)
                                .toString()
                            compositor.dispatchSystemEvent(
                                ScriptRuntimeHost.CAMERA_ID,
                                "camera",
                                json,
                            )
                        }
                    },
                    onCaptured = {
                        scope.launch {
                            val json = JSONObject().put("type", "captured").toString()
                            compositor.dispatchSystemEvent(
                                ScriptRuntimeHost.CAMERA_ID,
                                "camera",
                                json,
                            )
                        }
                    },
                )
                session.slot = o.optInt("slot", 0)
                session.patchX = o.optInt("x", 90)
                session.patchY = o.optInt("y", 40)
                session.patchW = o.optInt("w", 60)
                session.patchH = o.optInt("h", 60)
                cameraSession = session
                session.start()
            }
            "stop" -> stopCamera()
            "capture" -> cameraSession?.captureStill()
        }
    }

    private fun handleHaptic(cmd: HostOutbound.AdapterCommand) {
        val pattern = try {
            JSONObject(cmd.payloadJson).optInt("pattern", 1)
        } catch (_: Throwable) {
            1
        }
        if (SharedLink.benchmarkPaused || !compositor.linkConnected) return
        gatt.pushDisplayList(
            displayList {
                haptic(pattern)
                commit()
            },
        )
    }

    /**
     * Vibrate the phone on behalf of a sub-app.
     *
     * Deliberately not the same thing as [handleHaptic], which pushes a HAPTIC
     * op to the watch motor. This one never touches the link — it is the only
     * sub-app action so far whose whole effect is on the handset, so it works
     * with the watch disconnected.
     *
     * Duration is clamped in the JS binding and again here: a sub-app must not
     * be able to buzz the phone indefinitely.
     */
    private fun handlePhoneAdapter(cmd: HostOutbound.AdapterCommand) {
        if (cmd.command != "vibrate") return
        val ms = try {
            JSONObject(cmd.payloadJson).optInt("ms", 150)
        } catch (_: Throwable) {
            150
        }.coerceIn(0, 2000)
        if (ms == 0) return
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                ?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (vibrator == null || !vibrator.hasVibrator()) {
            LinkLog.i("phone.vibrate: no vibrator on this device")
            return
        }
        vibrator.vibrate(
            VibrationEffect.createOneShot(ms.toLong(), VibrationEffect.DEFAULT_AMPLITUDE),
        )
        LinkLog.i("phone.vibrate: ${ms}ms")
    }

    private fun stopNav() {
        navAdapter?.stop()
        navAdapter = null
        navSubscribed = false
    }

    private fun stopCamera() {
        cameraSession?.close()
        cameraSession = null
    }


    private fun startTicker() {
        if (tickJob?.isActive == true) return
        tickJob = scope.launch {
            while (isActive) {
                if (!SharedLink.benchmarkPaused) {
                    compositor.tick()
                    // Safety net if the Ready-edge flush was missed (e.g. HELLO
                    // while a prior Ready state was already latched).
                    if (pendingLauncherOpen &&
                        session.state == SessionClient.State.Ready
                    ) {
                        pendingLauncherOpen = false
                        LinkLog.i("openLauncher: ticker flush of deferred open")
                        openLauncher()
                    }
                }
                delay(TICK_MS)
            }
        }
    }

    private fun stopTicker() {
        tickJob?.cancel()
        tickJob = null
    }

    private fun armHelloWatchdog() {
        if (session.state == SessionClient.State.Ready) return
        if (helloWatchdogJob?.isActive == true) return
        helloWatchdogJob = scope.launch {
            while (isActive && helloBounceAttempts < HELLO_BOUNCE_MAX) {
                delay(HELLO_WATCHDOG_MS)
                if (session.state != SessionClient.State.Connected) return@launch
                helloBounceAttempts++
                LinkLog.w(
                    "HELLO_OFFER missing after TX subscribe — bouncing CCCD " +
                        "($helloBounceAttempts/$HELLO_BOUNCE_MAX)",
                )
                gatt.resubscribeTx()
            }
            if (session.state == SessionClient.State.Connected) {
                recoverHelloByReconnect("watchdog exhausted after $HELLO_BOUNCE_MAX bounces")
            }
        }
    }

    /**
     * CCCD bounce did not negotiate a session — tear GATT and connect again.
     *
     * Bonded phones can report a successful 0→1 CCCD write without the watch
     * emitting HELLO_OFFER. Swipe-left then stays deferred forever. A forced
     * reconnect recreates the SUBSCRIBE edge from a cold subscribe path.
     */
    private fun recoverHelloByReconnect(reason: String) {
        if (session.state == SessionClient.State.Ready) return
        val now = System.currentTimeMillis()
        if (now - lastHelloReconnectMs < HELLO_RECONNECT_MIN_MS) {
            LinkLog.i("HELLO reconnect skipped — too soon ($reason)")
            return
        }
        val addr = SharedLink.associatedAddress
            ?: gatt.metrics.value.deviceAddress.takeIf { it.isNotBlank() }
        if (addr == null) {
            LinkLog.w("HELLO reconnect: no address ($reason)")
            return
        }
        lastHelloReconnectMs = now
        helloBounceAttempts = 0
        // Keep pendingLauncherOpen so Ready-edge flush opens the drawer after
        // the new HELLO completes.
        LinkLog.w("HELLO recovery — force reconnect ($reason) addr=$addr")
        LinkForegroundService.start(
            context,
            address = addr,
            force = true,
            autoConnect = false,
        )
    }

    private fun cancelHelloWatchdog() {
        helloWatchdogJob?.cancel()
        helloWatchdogJob = null
    }

    companion object {
        const val TICK_MS = 500L
        private const val HELLO_WATCHDOG_MS = 2_000L
        private const val HELLO_BOUNCE_MAX = 3
        private const val HELLO_DESYNC_BOUNCE_MIN_MS = 3_000L
        /** Wait after a deferred-launcher CCCD bounce before escalating. */
        private const val HELLO_BOUNCE_VERIFY_MS = 2_000L
        private const val HELLO_RECONNECT_MIN_MS = 15_000L
        /**
         * Coalesce SCROLL_POS steps from one flick into a single synthetic swipe.
         * Firmware often emits 2–3 offset updates ~200 ms apart per gesture.
         */
        private const val SCROLL_POS_DEBOUNCE_MS = 280L

        /**
         * Resend the wall clock this often while connected. The watch keeps
         * time on RTC1 once set, so this is drift correction and a safety net
         * for a missed Ready edge — not a per-tick cost.
         */
        const val TIME_RESYNC_INTERVAL_MS = 15 * 60 * 1000L

        /**
         * Window in which an identical display list is treated as a duplicate.
         * Only collapses the onFocus/onRender/flush burst (~33 ms). Must stay
         * well under a human re-swipe: 500 ms previously "succeeded" on the
         * phone while the watch dropped the first list, then skipped the
         * recovery swipe as a duplicate.
         */
        const val PUSH_COALESCE_MS = 80L

        /**
         * Quiet period after session Ready before bulk-syncing notifications.
         * Ready already means HELLO_ACCEPT was acknowledged (CREDIT); this
         * gap lets deferred launcher / time-sync CONTROL win the inbox.
         */
        const val NOTIF_SYNC_DEFER_MS = 1_500L

        /**
         * Cumulative delays after the session goes Ready, for the initial time
         * sync. Spaced past the watch's 20 ms drain so the message cannot be
         * swallowed by the single-slot inbox, then repeated twice in case it
         * still collides with a heartbeat or confirm-status reply.
         */
        val TIME_SYNC_RETRY_DELAYS_MS = longArrayOf(300L, 2_000L, 8_000L)

        /**
         * Delay before the opening SETTINGS_SYNC. Same single-slot-inbox reason
         * as the time sync, and offset from it so the two do not collide in the
         * one message the watch can hold.
         */
        const val SETTINGS_OPEN_DELAY_MS = 1_200L
    }
}
