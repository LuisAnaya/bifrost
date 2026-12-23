package mx.xcv.bifrost

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Agent-first layer 10 (activity): what each managed Android device
 * is doing, reported as facts instead of something the agent has to
 * scrape out of raw shell dumps. A snapshot reads the screen state,
 * the foreground app and the current media session (owning app,
 * playback state, title and artist) through the device's own ADB
 * link. For the TV there is a second media source: content cast
 * from another device never enters the TV's own media sessions,
 * so the snapshot also asks the TV's Cast receiver what it is
 * playing when the session source finds nothing. describe
 * carries a live snapshot per device; the watchdog samples in
 * the background and emits activity.screen and activity.media
 * events on transitions only, so perception of the room's
 * activity needs no polling.
 */
object ActivityState {

    private const val PREFS = "bifrost_activity"
    private const val TICK_INTERVAL_MS = 45_000L

    // How old the TV's last successful screen reading may
    // get before a timed-out power read stops republishing
    // it and the TV is reported asleep instead. The sampler
    // ticks every 45 s, so the bound means several dead
    // reads in a row, never one slow answer.
    private const val SCREEN_STALE_MS = 180_000L

    private val ticking = AtomicBoolean(false)

    @Volatile
    private var lastTickAt = 0L

    private fun execText(
        conn: DeviceConnection,
        command: String
    ): String? = execTextEx(conn, command).first

    /** execText plus whether the read died by timeout. On
     *  this TV a shell that accepts a command and never
     *  answers inside the window is the deep-sleep
     *  signature, so callers need the distinction. */
    private fun execTextEx(
        conn: DeviceConnection,
        command: String
    ): Pair<String?, Boolean> {
        return try {
            val r = Connections.exec(
                conn, listOf("shell", command), false, 15
            )
            val timedOut = r.rc == -1 &&
                r.stderr.startsWith("timeout")
            val text = if (r.rc != 0 && r.stdout.isEmpty()) {
                null
            } else {
                String(r.stdout, Charsets.UTF_8)
            }
            Pair(text, timedOut)
        } catch (e: Exception) {
            Pair(null, false)
        }
    }

    /** Writes the last-known screen value with its reading
     *  time; the pair is the freshness record the TV's
     *  deep-sleep inference reads. */
    private fun putScreen(
        prefs: SharedPreferences,
        which: String,
        value: String
    ) {
        prefs.edit()
            .putString("screen_$which", value)
            .putLong(
                "screen_${which}_at",
                System.currentTimeMillis()
            )
            .apply()
    }

    private fun parseScreen(powerDump: String): String? = when {
        powerDump.contains("mWakefulness=Awake") -> "awake"
        powerDump.contains("mWakefulness=Asleep") -> "asleep"
        powerDump.contains("mWakefulness=Dozing") -> "dozing"
        powerDump.contains("mWakefulness=Dreaming") -> "dreaming"
        else -> null
    }

    private val foregroundPatterns = listOf(
        Regex("""topResumedActivity=ActivityRecord\{\S+ \S+ ([a-zA-Z0-9_.]+)/"""),
        Regex("""ResumedActivity: ActivityRecord\{\S+ \S+ ([a-zA-Z0-9_.]+)/"""),
        Regex("""mResumedActivity: ActivityRecord\{\S+ \S+ ([a-zA-Z0-9_.]+)/""")
    )

    private fun parseForeground(dump: String): String? {
        for (pattern in foregroundPatterns) {
            pattern.find(dump)?.let { return it.groupValues[1] }
        }
        return null
    }

    private fun mapPlaybackState(raw: String): String? = when (raw) {
        "PLAYING" -> "playing"
        "PAUSED" -> "paused"
        "BUFFERING" -> "buffering"
        "STOPPED" -> "stopped"
        else -> null
    }

    /**
     * Pick the session that represents what the device is playing:
     * the active one when it is in a reportable state and carries
     * real metadata, else the first playing or paused session with
     * metadata. The framework's own session (package "android")
     * is never content: it can sit active with a placeholder
     * description and no title requirement let it win the card
     * (Luis, 2026-12-18: the On TV card rendered "Android /
     * Android"). Bluetooth browser sessions in an error state are
     * skipped by the state filter. Returns null when nothing
     * reportable is playing.
     */
    private fun parseMedia(dump: String): JSONObject? {
        data class Session(
            val pkg: String?,
            val active: Boolean,
            val state: String?,
            val title: String?,
            val artist: String?,
            val positionMs: Long?,
            val speed: Float?
        )

        val sessions = mutableListOf<Session>()
        var pkg: String? = null
        var active = false
        var state: String? = null
        var title: String? = null
        var artist: String? = null
        var positionMs: Long? = null
        var speed: Float? = null
        var inBlock = false

        fun flush() {
            if (inBlock) {
                sessions.add(
                    Session(pkg, active, state, title, artist, positionMs, speed)
                )
            }
            pkg = null; active = false; state = null
            title = null; artist = null; inBlock = false
            positionMs = null; speed = null
        }

        for (line in dump.lines()) {
            if (line.startsWith("    ") && !line.startsWith("      ") &&
                line.contains("(userId=")
            ) {
                flush()
                inBlock = true
                continue
            }
            if (!inBlock) continue
            val trimmed = line.trim()
            when {
                trimmed.startsWith("package=") ->
                    pkg = trimmed.removePrefix("package=").trim()
                trimmed.startsWith("active=") ->
                    active = trimmed.removePrefix("active=").trim() == "true"
                trimmed.startsWith("state=PlaybackState") -> {
                    val m = Regex("""state=([A-Z_]+)\(""").find(trimmed)
                    state = m?.let { mapPlaybackState(it.groupValues[1]) }
                    positionMs = Regex("""position=(-?\d+)""").find(trimmed)
                        ?.groupValues?.get(1)?.toLongOrNull()
                    speed = Regex("""speed=([0-9.]+)""").find(trimmed)
                        ?.groupValues?.get(1)?.toFloatOrNull()
                }
                trimmed.startsWith("metadata:") &&
                    trimmed.contains("description=") -> {
                    val desc = trimmed.substringAfter("description=")
                    val parts = desc.split(", ")
                    title = parts.getOrNull(0)?.takeIf { it.isNotBlank() }
                    artist = parts.getOrNull(1)
                        ?.takeIf { it.isNotBlank() && it != "null" }
                }
            }
        }
        flush()

        val chosen = sessions.firstOrNull {
                it.active && it.state != null && it.title != null &&
                    it.pkg != "android"
            }
            ?: sessions.firstOrNull {
                (it.state == "playing" || it.state == "paused") &&
                    it.title != null && it.pkg != "android"
            }
            ?: return null
        val media = JSONObject()
            .put("app", chosen.pkg ?: JSONObject.NULL)
            .put("state", chosen.state)
        chosen.title?.let { media.put("title", it) }
        chosen.artist?.let { media.put("artist", it) }
        chosen.positionMs?.let { media.put("position_ms", it) }
        chosen.speed?.let { media.put("speed", it.toDouble()) }
        return media
    }

    /** Packages currently holding audio focus (the focus stack
     * section of dumpsys audio). */
    private fun focusHolders(dump: String): Set<String> {
        val out = mutableSetOf<String>()
        var inStack = false
        for (line in dump.lines()) {
            if (line.contains("Audio Focus stack entries")) {
                inStack = true
                continue
            }
            if (!inStack) continue
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            if (!trimmed.startsWith("source:")) break
            val m = Regex("""pack: (\S+)""").find(line)
            if (m != null) out.add(m.groupValues[1])
        }
        return out
    }

    /**
     * The TV's power state as the remote tier reports it
     * ("awake" / "asleep"), or null when the tier has no
     * reading. Opens the session on demand when none has
     * reported yet; the transport throttles retries, so a
     * dark TV costs one bounded attempt, not a hang.
     */
    private fun remoteScreen(context: Context): String? {
        if (!RemoteTransport.isPaired(context)) return null
        if (!RemoteTransport.isLive()) return null
        if (RemoteTransport.tvOn == null) {
            RemoteTransport.ensureSession(context)
        }
        if (!RemoteTransport.tvOnFresh()) return null
        return RemoteTransport.tvOn?.let {
            if (it) "awake" else "asleep"
        }
    }

    /** A live snapshot of one device ("tv" or "phone"). */
    fun snapshot(context: Context, which: String): JSONObject {
        val adbUp = if (which == "tv") {
            Connections.tvIsUp()
        } else {
            Connections.phoneIsUp()
        }
        // One link fact for every surface: DeviceState.tvLink
        // reads exactly this. The TV link is connected when at
        // least one transport tier is live (design section 3).
        val up = adbUp ||
            (which == "tv" && RemoteTransport.isLive())
        val out = JSONObject().put("connected", up)
        // The widget renders its device lines from these prefs,
        // so every live snapshot writes its screen state through:
        // the widget and the Status page then always render the
        // same last-known value and cannot disagree (Luis,
        // 2026-12-17: the widget said Linked while Status said
        // Awake, because only the watchdog ever wrote the pref).
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!up) {
            prefs.edit().remove("screen_$which")
                .remove("screen_${which}_at").apply()
            return out
        }
        if (which == "tv" && !adbUp) {
            // Remote tier only: the debug shell is down, so
            // never touch it (it hangs on a sleeping TV). The
            // coarse power state is all this tier knows; when
            // even that is unknown the screen stays absent and
            // the line reads Linked.
            val rs = remoteScreen(context)
            if (rs != null) {
                putScreen(prefs, which, rs)
                out.put("screen", rs)
            }
            out.put("foreground_app", JSONObject.NULL)
            out.put("media", JSONObject.NULL)
            return out
        }
        if (which == "tv" && RemoteTransport.isLive() &&
            RemoteTransport.tvOn == false &&
            RemoteTransport.tvOnFresh()
        ) {
            // The live remote session reports the TV asleep:
            // authoritative, and free. The debug shell hangs
            // in that state (2026-12-21) and a sleeping TV
            // has no foreground or media to report anyway,
            // so the debug reads are skipped entirely.
            putScreen(prefs, which, "asleep")
            out.put("screen", "asleep")
            out.put("foreground_app", JSONObject.NULL)
            out.put("media", JSONObject.NULL)
            return out
        }
        val conn = if (which == "tv") Connections.tv else Connections.phone
        val (power, powerTimedOut) =
            execTextEx(conn, "dumpsys power")
        var screen = power?.let { parseScreen(it) }
        if (screen == null && which == "tv") {
            // The debug link's shell hangs on a sleeping TV
            // while its connection lingers (verified live
            // 2026-12-21: after a remote power-off, dumpsys
            // power never answered and the Status card kept
            // the stale Awake state with a Turn off tile on
            // a TV that was already off). The remote tier
            // knows the power state; fall back to it.
            screen = remoteScreen(context)
            if (screen != null) {
                // The remaining reads ride the same dead
                // shell and would only hang; the remote tier
                // carries no foreground or media data.
                putScreen(prefs, which, screen)
                out.put("screen", screen)
                out.put("foreground_app", JSONObject.NULL)
                out.put("media", JSONObject.NULL)
                return out
            }
            if (powerTimedOut) {
                // The shell accepted the command and never
                // answered: on this TV that is the deep-sleep
                // signature (verified live 2026-12-21 and
                // 2026-12-23), not a transient failure. The
                // remote tier has no fresh reading either, so
                // a last-known screen older than the stale
                // bound stops being published and the TV is
                // reported asleep; the remaining reads ride
                // the same dead shell and are skipped.
                val lastKnown = prefs.getString(
                    "screen_$which", null
                )
                val lastAt = prefs.getLong(
                    "screen_${which}_at", 0L
                )
                if (lastKnown != null && lastAt > 0L &&
                    System.currentTimeMillis() - lastAt >
                    SCREEN_STALE_MS
                ) {
                    putScreen(prefs, which, "asleep")
                    out.put("screen", "asleep")
                    out.put("foreground_app", JSONObject.NULL)
                    out.put("media", JSONObject.NULL)
                    return out
                }
            }
        }
        if (screen != null) {
            putScreen(prefs, which, screen)
        }
        out.put("screen", screen ?: JSONObject.NULL)
        val activities = execText(conn, "dumpsys activity activities")
        val foreground = activities?.let { parseForeground(it) }
        out.put("foreground_app", foreground ?: JSONObject.NULL)
        val mediaDump = execText(conn, "dumpsys media_session")
        var media = mediaDump?.let { parseMedia(it) }
        if (media != null) {
            // A media session can be a remote mirror: Spotify
            // Connect keeps a synced ghost session on every
            // signed-in device, claiming "playing" while the
            // sound comes out of another device entirely. The
            // session only counts as playing on THIS device when
            // its app holds audio focus here (A/B-verified on
            // the TV, 2026-12-16: a mirror leaves the focus
            // stack empty, local playback holds its package).
            // Fail-open: without an audio dump, keep the media.
            // A remote-playback session is the exception: when
            // this device casts to another, the session is the
            // truth about what plays and its app never holds
            // local focus, by design (verified live 2026-12-20:
            // a cast browser session, PLAYING with full metadata,
            // had no focus request at all while its movie played
            // on the TV). Android labels such sessions with a
            // "Casting to" artist string.
            val audioDump = execText(conn, "dumpsys audio")
            if (audioDump != null &&
                media.optString("app") !in focusHolders(audioDump) &&
                !media.optString("artist").startsWith("Casting to")
            ) {
                media = null
            }
        }
        if (which == "tv" && media == null) {
            // The Cast receiver is the TV's second media source:
            // it plays what other devices send it without ever
            // publishing a session the dump above could show.
            media = castMedia(context)
        }
        if (which == "tv" && media == null &&
            foreground?.contains("miracast", ignoreCase = true) == true
        ) {
            // Third source: the TV is mirroring the phone (its
            // foreground is the Miracast sink), so it displays
            // whatever the phone plays and holds no media data of
            // its own at all. The phone's session is the only
            // place the content exists as data; borrow it when
            // the phone declares it is casting. The app field is
            // rewritten to "cast": the card and the events then
            // name the transport, not the phone's player app.
            val phoneMedia = snapshot(context, "phone")
                .optJSONObject("media")
            if (phoneMedia != null &&
                phoneMedia.optString("artist")
                    .startsWith("Casting to")
            ) {
                media = JSONObject(phoneMedia.toString())
                    .put("app", "cast")
            }
        }
        if (which == "tv" && screen == "asleep") {
            // A sleeping TV shows nothing: the last media
            // session survives in the dump with its PLAYING state
            // frozen, and painting it would contradict the screen
            // state in this same snapshot (Luis, 2026-12-18: the
            // On TV card kept a movie "Playing" over a TV that
            // had been asleep for an hour). The watchdog's
            // transition logic turns the null into a stopped
            // event, so every surface agrees.
            media = null
        }
        out.put("media", media ?: JSONObject.NULL)
        return out
    }

    /**
     * What the TV's Cast receiver is playing, in the same shape
     * parseMedia returns, or null when no Cast media session is
     * active. Verified live 2026-12-20: a movie cast from the
     * phone's browser left no trace at all in the TV's
     * media_session dump (only a stale paused session from the
     * TV's own Spotify app), while the receiver itself reported
     * the movie over the Cast protocol. An IDLE player state
     * means the session exists but nothing is loaded, which is
     * not media. The title falls back to the receiver app's name
     * when the content carries none.
     */
    private fun castMedia(context: Context): JSONObject? {
        val res = try {
            CastClient.execute(
                context, JSONObject().put("action", "media_status")
            )
        } catch (e: Exception) {
            return null
        }
        if (!res.optBoolean("ok")) return null
        val state = when (res.optString("player_state")) {
            "PLAYING" -> "playing"
            "PAUSED" -> "paused"
            "BUFFERING" -> "buffering"
            else -> return null
        }
        val appName = res.optString("app_name", "")
        val title = res.optString("title", "").ifBlank { null }
            ?: appName.ifBlank { null }
            ?: return null
        val media = JSONObject()
            .put("app", "cast")
            .put("state", state)
            .put("title", title)
        if (appName.isNotEmpty() && appName != title) {
            media.put("artist", appName)
        }
        if (res.has("current_time")) {
            media.put(
                "position_ms",
                (res.optDouble("current_time") * 1000).toLong()
            )
        }
        media.put("speed", if (state == "playing") 1.0 else 0.0)
        return media
    }

    fun describe(context: Context): JSONObject =
        JSONObject()
            .put("tv", snapshot(context, "tv"))
            .put("phone", snapshot(context, "phone"))

    /** Watchdog entry: throttled, single-flight, off the caller's thread. */
    fun tick(context: Context) {
        val now = System.currentTimeMillis()
        if (now - lastTickAt < TICK_INTERVAL_MS) return
        if (!ticking.compareAndSet(false, true)) return
        lastTickAt = now
        val appContext = context.applicationContext
        thread {
            try {
                for (which in listOf("tv", "phone")) {
                    try {
                        tickDevice(appContext, which)
                    } catch (e: Exception) {
                        // One device never blocks the other.
                    }
                }
                // The widget refreshes on every tick, not only on
                // changes, so it never sits more than one cycle
                // behind the tracker (Luis, 2026-12-16).
                StatusWidget.refresh(appContext)
            } finally {
                ticking.set(false)
            }
        }
    }

    private fun tickDevice(context: Context, which: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val up = if (which == "tv") {
            Connections.tvIsUp() || RemoteTransport.isLive()
        } else {
            Connections.phoneIsUp()
        }
        if (!up) {
            // Forget the last known state so a reconnect reports fresh.
            prefs.edit()
                .remove("media_$which")
                .remove("screen_$which")
                .remove("screen_${which}_at")
                .apply()
            StatusWidget.refresh(context)
            return
        }
        // Read the previous screen BEFORE the snapshot: the
        // snapshot writes the fresh value into the same pref
        // (write-through for the widget), so reading it after
        // would always match and the transition event would
        // never fire.
        val lastScreen = prefs.getString("screen_$which", null)
        val snap = snapshot(context, which)
        val screen = if (snap.isNull("screen")) {
            null
        } else {
            snap.optString("screen").ifBlank { null }
        }
        if (screen != null && lastScreen != screen) {
            if (lastScreen != null) {
                EventOutbox.emit(
                    context, "activity.screen", which,
                    JSONObject().put("screen", screen)
                )
            }
            StatusWidget.refresh(context)
        }
        val media = snap.optJSONObject("media")
        val key = if (media == null) {
            ""
        } else {
            listOf(
                media.optString("app"),
                media.optString("state"),
                media.optString("title")
            ).joinToString("|")
        }
        val lastKey = prefs.getString("media_$which", "") ?: ""
        if (key != lastKey) {
            prefs.edit().putString("media_$which", key).apply()
            if (media != null) {
                val payload = JSONObject()
                    .put("app", media.optString("app"))
                    .put("state", media.optString("state"))
                if (media.has("title")) {
                    payload.put("title", media.optString("title"))
                }
                if (media.has("artist")) {
                    payload.put("artist", media.optString("artist"))
                }
                EventOutbox.emit(context, "activity.media", which, payload)
            } else if (lastKey.isNotEmpty()) {
                EventOutbox.emit(
                    context, "activity.media", which,
                    JSONObject()
                        .put("app", lastKey.substringBefore("|"))
                        .put("state", "stopped")
                )
            }
        }
    }
}
