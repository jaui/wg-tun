package com.github.jaui.wgtun.tunnel

import com.wireguard.android.backend.Tunnel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The tunnel handle GoBackend works against.
 *
 * WireGuard restricts names to [Tunnel.NAME_PATTERN] — at most 15 characters from
 * `[a-zA-Z0-9_=+.-]`. The name ends up as the interface name, so it is not cosmetic.
 *
 * @param onUnexpectedDown invoked when a tunnel that was up goes down without [expectDown]. That
 *        is how GoBackend reports that Android took the VPN away — the only sign there is.
 */
class WgTunnel(
    private val tunnelName: String = DEFAULT_NAME,
    private val onUnexpectedDown: () -> Unit = {},
) : Tunnel {

    companion object {
        const val DEFAULT_NAME = "wgtun"

        /**
         * Whether [c] may appear in a tunnel name.
         *
         * Spelled out rather than `isLetterOrDigit()`, which is true for 'ü' and every other
         * letter Unicode knows — while [Tunnel.NAME_PATTERN] is `[a-zA-Z0-9_=+.-]` and knows
         * none of them. A file called `Büro.conf` used to survive [sanitiseName] unchanged and
         * then fail the `require` below, at tunnel construction, long after the import.
         */
        fun isNameChar(c: Char): Boolean =
            c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "_=+.-"

        /**
         * Derives an acceptable interface name from an arbitrary string.
         *
         * This is how every tunnel gets its name: the user types a profile name and this turns it
         * into something `[a-zA-Z0-9_=+.-]{1,15}` accepts. There is no second name to keep in
         * step, which is the point — two name fields next to each other were only ever read as
         * duplicates of one another.
         */
        fun sanitiseName(raw: String): String =
            raw.filter(::isNameChar).take(Tunnel.NAME_MAX_LENGTH).ifEmpty { DEFAULT_NAME }
    }

    private val _state = MutableStateFlow(Tunnel.State.DOWN)
    val state: StateFlow<Tunnel.State> = _state.asStateFlow()

    init {
        require(!Tunnel.isNameInvalid(tunnelName)) { "Invalid tunnel name: '$tunnelName'" }
    }

    @Volatile
    private var downExpected = false

    override fun getName(): String = tunnelName

    /** To be called before taking the tunnel down, so that is not mistaken for an outage. */
    fun expectDown() {
        downExpected = true
    }

    override fun onStateChange(newState: Tunnel.State) {
        val wasUp = _state.value == Tunnel.State.UP
        _state.value = newState
        LogBuffer.appendInternal("WireGuard tunnel '$tunnelName' is now $newState")
        if (wasUp && newState == Tunnel.State.DOWN && !downExpected) onUnexpectedDown()
    }
}
