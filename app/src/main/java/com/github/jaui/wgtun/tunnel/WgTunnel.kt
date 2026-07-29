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
 */
class WgTunnel(private val tunnelName: String = DEFAULT_NAME) : Tunnel {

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
         * Strips whatever WireGuard will not accept, leaving an empty string empty.
         *
         * What a text field needs. [sanitiseName]'s fallback to [DEFAULT_NAME] is right for an
         * import — a file has to end up called *something* — and wrong under a cursor: clearing
         * the field to type a new name made it snap back to "wgtun", so the name the user then
         * typed landed after it.
         */
        fun filterName(raw: String): String =
            raw.filter(::isNameChar).take(Tunnel.NAME_MAX_LENGTH)

        /** Trims and sanitises an arbitrary string into something WireGuard accepts. */
        fun sanitiseName(raw: String): String =
            filterName(raw).ifEmpty { DEFAULT_NAME }
    }

    private val _state = MutableStateFlow(Tunnel.State.DOWN)
    val state: StateFlow<Tunnel.State> = _state.asStateFlow()

    init {
        require(!Tunnel.isNameInvalid(tunnelName)) { "Invalid tunnel name: '$tunnelName'" }
    }

    override fun getName(): String = tunnelName

    override fun onStateChange(newState: Tunnel.State) {
        _state.value = newState
        LogBuffer.appendInternal("WireGuard tunnel '$tunnelName' is now $newState")
    }
}
