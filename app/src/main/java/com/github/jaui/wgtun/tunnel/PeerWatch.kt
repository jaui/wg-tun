package com.github.jaui.wgtun.tunnel

/**
 * Tells from the counters of one peer whether it answers.
 *
 * WireGuard's protocol leaves no room for a healthy peer that says nothing: whoever receives data
 * and has none to send back replies with an empty packet within ten seconds, and if that does not
 * come, the sender asks for a new handshake after fifteen and then every five. So silence is proof
 * as soon as there was something to answer, no matter how recent the last handshake is.
 *
 * What needs no answer is a keepalive. Those go out every 25 seconds on an idle connection, and
 * nothing at all may come back for minutes. Neither is a peer that nothing is sent to broken.
 *
 * Counts polls and not time. A phone that slept for an hour has not been waiting for that hour,
 * and nobody can set the number of polls back the way they can a clock.
 */
internal class PeerWatch {

    companion object {
        /** After how many polls without an answer a peer counts as silent. Half a minute. */
        const val UNANSWERED_POLLS = 15

        /**
         * The same after the network has changed, when there is a reason to doubt. Still longer
         * than the ten seconds a healthy peer may take.
         */
        const val UNANSWERED_POLLS_AFTER_CHANGE = 7

        /** A packet can get lost, but not this many questions in a row. */
        private const val MIN_ASKED = 3

        /**
         * How long a silent peer is remembered after it was last asked. Five minutes, so that
         * traffic which comes and goes does not make the display do the same.
         */
        private const val FORGOTTEN_POLLS = 150

        /** An empty packet as WireGuard counts it. */
        private const val KEEPALIVE_BYTES = 32

        /** More than fit between two polls, even with the shortest interval there is. */
        private const val MAX_KEEPALIVES = 4

        /**
         * Data may look like this too, if there is very little of it. That only costs time: the
         * request for a handshake that follows has a size no number of keepalives adds up to.
         */
        private fun isKeepaliveOnly(bytes: Long) =
            bytes % KEEPALIVE_BYTES == 0L && bytes <= KEEPALIVE_BYTES * MAX_KEEPALIVES
    }

    private var lastHandshake = 0L
    private var lastRx: Long? = null
    private var lastTx: Long? = null

    /** In how many polls it was asked something since the last answer, and how long ago. */
    private var asked = 0
    private var notAskedFor = 0
    private var patience = UNANSWERED_POLLS

    /** Polls since it was first asked without an answer, or 0. */
    var unanswered = 0
        private set

    /** Something came back, and nothing has cast doubt on it since. */
    var hasAnswered = false
        private set

    /** It is being asked and does not answer. */
    var isSilent = false
        private set

    /**
     * Everything WireGuard counts as received has been authenticated, so any of it is proof, a
     * new handshake as much as a byte.
     *
     * @param doubtedAt only a handshake after this counts, if there is nothing to compare with
     * @return whether anything came back since the last time, and whether anything needs to
     */
    private fun compare(statistics: PeerStatistics, doubtedAt: Long): Pair<Boolean, Boolean> {
        val handshake = statistics.latestHandshakeEpochMillis
        val heard = (handshake > doubtedAt && handshake != lastHandshake) ||
            lastRx?.let { statistics.rxBytes > it } == true
        val sent = lastTx?.let { statistics.txBytes - it } ?: 0
        lastHandshake = handshake
        lastRx = statistics.rxBytes
        lastTx = statistics.txBytes
        return heard to (sent > 0 && !isKeepaliveOnly(sent))
    }

    /** Takes note of the counters without a conclusion, for when the tunnel is not meant to work. */
    fun skip(statistics: PeerStatistics) {
        compare(statistics, 0)
    }

    /** One poll. @return whether the peer was heard from */
    fun observe(statistics: PeerStatistics, doubtedAt: Long): Boolean {
        val (heard, needsAnswer) = compare(statistics, doubtedAt)
        if (heard) {
            startOver()
            patience = UNANSWERED_POLLS
            hasAnswered = true
            return true
        }

        if (needsAnswer) asked++
        if (asked == 0) return false
        notAskedFor = if (needsAnswer) 0 else notAskedFor + 1
        unanswered++
        if (notAskedFor >= FORGOTTEN_POLLS) {
            startOver()
        } else if (unanswered >= patience && asked >= MIN_ASKED) {
            isSilent = true
            hasAnswered = false
        }
        return false
    }

    /** The way to the peer may be another one now. What it has answered so far still stands. */
    fun onNetworkChanged() {
        // What was sent over the old network may be lost, which is nobody's fault.
        if (!isSilent) startOver()
        patience = UNANSWERED_POLLS_AFTER_CHANGE
    }

    /** What got through so far says nothing about now. */
    fun doubt() {
        lastRx = null
        hasAnswered = false
        startOver()
    }

    private fun startOver() {
        unanswered = 0
        asked = 0
        notAskedFor = 0
        isSilent = false
    }
}
