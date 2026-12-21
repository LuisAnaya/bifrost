package mx.xcv.bifrost

import android.graphics.Color

/**
 * The one device-state model every surface renders: the Status
 * hero, the Devices rows, the activity cards and the home-screen
 * widget all take their dot colors from here, so a device wears
 * the same color on every surface at the same moment.
 *
 * Link-state colors: green = connected, amber = paired but not
 * connected, red = the last attempt failed, gray = not paired or
 * off. Screen state (awake, dreaming, asleep, dozing) is a text
 * label, never a dot color. The state TEXTS come from here too
 * (linkLabel, lineLabel, screenLabel): every surface prints the
 * same word for the same state.
 */
object DeviceState {

    val GREEN = Color.rgb(61, 220, 151)
    val AMBER = Color.rgb(255, 200, 87)
    val RED = Color.rgb(255, 107, 122)
    val GRAY = Color.rgb(110, 124, 142)

    enum class Link { CONNECTED, PAIRED, ERROR, ABSENT }

    fun color(link: Link): Int = when (link) {
        Link.CONNECTED -> GREEN
        Link.PAIRED -> AMBER
        Link.ERROR -> RED
        Link.ABSENT -> GRAY
    }

    fun phoneLink(): Link = when {
        Connections.phoneIsUp() -> Link.CONNECTED
        Connections.phoneHadError() -> Link.ERROR
        else -> Link.PAIRED
    }

    fun tvLink(): Link = when {
        // Hybrid transport (design section 3): the TV link is
        // connected when at least one tier is live. This is
        // the same fact ActivityState.snapshot reports as its
        // connected flag, so no surface can disagree with
        // another about whether the TV is connected.
        Connections.tvIsUp() || RemoteTransport.isLive() ->
            Link.CONNECTED
        Connections.tvHadError() -> Link.ERROR
        else -> Link.PAIRED
    }

    fun linkFor(name: String): Link =
        if (name == "TV") tvLink() else phoneLink()

    /** The one word each link state wears on every surface. */
    fun linkLabel(link: Link): String = when (link) {
        Link.CONNECTED -> "Connected"
        Link.PAIRED -> "Paired"
        Link.ERROR -> "Failed"
        Link.ABSENT -> "Not linked"
    }

    /**
     * The word a device line shows after the name: the screen
     * label while connected, the link label otherwise. The widget
     * and the activity cards both print exactly this.
     */
    fun lineLabel(link: Link, screen: String?): String =
        if (link == Link.CONNECTED) screenLabel(screen)
        else linkLabel(link)

    /** Screen state as a text label; unknown states read Linked. */
    fun screenLabel(screen: String?): String = when (screen) {
        "awake" -> "Awake"
        "dreaming" -> "Dreaming"
        "asleep" -> "Asleep"
        "dozing" -> "Dozing"
        else -> "Linked"
    }
}
