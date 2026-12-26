package com.github.jaui.wgtun.tunnel

import android.content.Context
import android.util.Log
import com.github.jaui.wgtun.data.LogRedactor
import com.github.jaui.wgtun.data.Profile
import kotlinx.coroutines.CompletableDeferred
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Runs the bundled wstunnel binary as a child process and pumps its output into [LogBuffer].
 *
 * The binary ships as `jniLibs/arm64-v8a/libwstunnel.so`. The `lib*.so` name is not cosmetic:
 * `nativeLibraryDir` is the only directory an unrooted app may execute from since Android 10,
 * and only files matching that pattern are extracted there.
 */
class WstunnelProcess(private val context: Context) {

    private companion object {
        const val TAG = "WstunnelProcess"
        const val GRACEFUL_SHUTDOWN_SECONDS = 3L

        /** Argument separator in /proc/<pid>/cmdline. */
        const val NUL = '\u0000'
    }

    /**
     * One started process with everything that is only true of that one.
     *
     * The reader thread of a process outlives the process for a moment. While these were fields
     * of the class, a straggler could fail the `ready` of its successor, or report its own,
     * requested end as an unexpected one because the successor had reset the flag.
     */
    private class Instance(val process: Process, val config: Profile) {
        val ready = CompletableDeferred<Unit>()

        @Volatile
        var stopRequested = false
    }

    @Volatile
    private var current: Instance? = null

    /**
     * Completes once wstunnel announces its local listener, or completes exceptionally if the
     * process dies first. Belongs to the process started last.
     *
     * The service waits on this rather than sleeping a guessed interval: bringing WireGuard up
     * before the UDP socket exists means the handshake fires into nothing, and the tunnel then
     * sits there looking connected without ever completing.
     *
     * The announcement comes slightly *before* the socket is bound, so it is not proof yet — see
     * [com.github.jaui.wgtun.service.WstunnelTransport.awaitReady].
     */
    val ready: CompletableDeferred<Unit>
        get() = current?.ready ?: CompletableDeferred()

    val binary: File
        get() = File(context.applicationInfo.nativeLibraryDir, "libwstunnel.so")

    val isRunning: Boolean
        get() = current?.process?.isAlive == true

    /**
     * Starts the process. [onExit] fires on the reader thread once the process has terminated,
     * with the exit code and whether the termination was requested by us. [onProblem] and
     * [onRefused] fire there too, for trouble that does not end the process — see [Transport].
     *
     * @throws IllegalStateException if the binary is missing or not executable
     */
    fun start(
        config: Profile,
        onProblem: (message: String?) -> Unit = {},
        onRefused: (message: String) -> Unit = {},
        onExit: (exitCode: Int, requested: Boolean) -> Unit,
    ) {
        check(!isRunning) { "wstunnel is already running" }

        val binary = binary
        if (!binary.exists()) {
            throw IllegalStateException(
                "libwstunnel.so not found in ${binary.parent}. The APK was likely built without " +
                    "the arm64-v8a binary, or this device is not arm64."
            )
        }
        if (!binary.canExecute()) {
            throw IllegalStateException(
                "libwstunnel.so exists but is not executable -- check that " +
                    "packaging.jniLibs.useLegacyPackaging is enabled."
            )
        }

        LogBuffer.appendInternal("exec ${config.toRedactedCommandLine(binary.name)}")

        val builder = ProcessBuilder(listOf(binary.absolutePath) + config.toArguments())
            .directory(context.filesDir)
            .redirectErrorStream(true)
        builder.environment()["RUST_LOG"] = WstunnelOutput.logFilter(config.rustLog, config)
        if (config.tlsVerify) {
            builder.environment()["SSL_CERT_FILE"] =
                SystemCertificates.export(context.filesDir).absolutePath
        }

        val started = Instance(builder.start(), config)
        current = started

        Thread({ pumpOutput(started, onProblem, onRefused, onExit) }, "wstunnel-output").apply {
            isDaemon = true
            start()
        }
    }

    private fun pumpOutput(
        instance: Instance,
        onProblem: (String?) -> Unit,
        onRefused: (String) -> Unit,
        onExit: (Int, Boolean) -> Unit,
    ) {
        val process = instance.process
        val ready = instance.ready
        val marker = WstunnelOutput.readyMarker(instance.config.proto)
        val redactor = LogRedactor(instance.config)
        val watch = TroubleWatch(instance.config)
        var isMuted = false
        try {
            BufferedReader(InputStreamReader(process.inputStream)).use { stream ->
                while (true) {
                    val line = stream.readLine() ?: break
                    // wstunnel stamps every line with an RFC3339 timestamp that LogBuffer would
                    // only repeat; on a phone that redundancy costs half the visible width.
                    if (!isMuted) {
                        LogBuffer.append(redactor.redact(AnsiCodes.dropLeadingTimestamp(line)))
                    }
                    if (!ready.isCompleted && AnsiCodes.strip(line).contains(marker)) {
                        LogBuffer.appendInternal(
                            "local ${instance.config.proto} listener is coming up"
                        )
                        ready.complete(Unit)
                    }
                    when (val trouble = watch.read(line)) {
                        is Trouble.Problem -> onProblem(trouble.message)
                        Trouble.Over -> onProblem(null)
                        is Trouble.Refused -> {
                            // The same few lines, thousands of times until the process is gone.
                            // They would push everything else out of the log.
                            if (!isMuted) LogBuffer.appendInternal("leaving out the rest of its output")
                            isMuted = true
                            onRefused(trouble.message)
                        }
                        null -> Unit
                    }
                }
            }
        } catch (e: Exception) {
            if (!instance.stopRequested) Log.w(TAG, "reading wstunnel output failed", e)
        }

        val exitCode = runCatching { process.waitFor() }.getOrDefault(-1)
        if (!ready.isCompleted) {
            ready.completeExceptionally(
                IllegalStateException("wstunnel exited with code $exitCode before the listener was up")
            )
        }
        onExit(exitCode, instance.stopRequested)
    }

    /** Asks the process to terminate, then insists. */
    fun stop() {
        val instance = current ?: return
        instance.stopRequested = true
        val running = instance.process

        running.destroy()
        if (!running.waitFor(GRACEFUL_SHUTDOWN_SECONDS, TimeUnit.SECONDS)) {
            LogBuffer.appendInternal("wstunnel ignored SIGTERM, killing it")
            running.destroyForcibly()
            runCatching { running.waitFor(GRACEFUL_SHUTDOWN_SECONDS, TimeUnit.SECONDS) }
        }
        if (current === instance) current = null
    }

    /**
     * Kills wstunnel processes left over from a previous run.
     *
     * Android does not reap an app's child processes when the app dies, so a crash or a swipe
     * from the task switcher can leave the binary running and holding the local UDP port.
     *
     * `/proc` is mounted with hidepid for apps, so this only ever sees processes of our own UID
     * -- which is exactly the set we are allowed to kill and the only set we care about. The
     * cmdline is matched against the binary path rather than a stored PID, because PIDs get
     * recycled and [java.lang.Process.pid] is only available from API 33.
     *
     * @return the number of processes killed
     */
    fun killOrphans(): Int {
        val binaryPath = binary.absolutePath
        val self = android.os.Process.myPid()
        var killed = 0

        val procEntries = File("/proc").listFiles() ?: return 0
        for (entry in procEntries) {
            val pid = entry.name.toIntOrNull() ?: continue
            if (pid == self) continue

            val cmdline = runCatching { File(entry, "cmdline").readBytes() }.getOrNull() ?: continue
            if (cmdline.isEmpty()) continue

            // /proc/<pid>/cmdline separates arguments with NUL bytes. Match the binary against
            // *any* argument rather than just argv[0]: under the emulator's ARM translation,
            // binfmt_misc puts the translator in argv[0] and our binary only shows up further
            // along, e.g.
            //   /system/bin/ndk_translation_program_runner_binfmt_misc_arm64
            //   /data/app/.../lib/arm64/libwstunnel.so   <- argv[1]
            //   /data/app/.../lib/arm64/libwstunnel.so   <- argv[2], the real argv[0]
            // Comparing argv[0] alone silently finds nothing there. Exact per-argument equality
            // keeps this precise, and /proc is mounted with hidepid so only our own UID is
            // visible anyway.
            val arguments = String(cmdline).split(NUL)
            if (arguments.none { it == binaryPath }) continue

            LogBuffer.appendInternal("killing orphaned wstunnel (pid $pid)")
            runCatching { android.os.Process.killProcess(pid) }
                .onSuccess { killed++ }
                .onFailure { Log.w(TAG, "could not kill orphan $pid", it) }
        }
        return killed
    }
}
