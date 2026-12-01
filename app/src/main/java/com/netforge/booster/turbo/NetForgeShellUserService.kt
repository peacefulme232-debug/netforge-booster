package com.netforge.booster.turbo

import android.content.Context
import androidx.annotation.Keep
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Official Shizuku UserService running in the privileged shell process (UID 2000 / adb).
 * Never invoked directly via Shizuku.newProcess; bound via Shizuku.bindUserService.
 */
@Keep
class NetForgeShellUserService() : IShellService.Stub() {

    @Keep
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : this()

    override fun destroy() {
        exitProcess(0)
    }

    override fun runCommand(command: String?, timeoutSec: Int): String {
        val cmd = command?.trim().orEmpty()
        if (cmd.isEmpty()) {
            return "${EXIT_PREFIX}1\nEmpty shell command"
        }

        val clampedTimeout = timeoutSec.coerceIn(1, 30).toLong()
        var process: Process? = null
        return try {
            process = ProcessBuilder("sh", "-c", cmd)
                .redirectErrorStream(true)
                .start()

            val outputBuilder = StringBuilder()
            val readerThread = Thread {
                try {
                    BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                        val buffer = CharArray(2048)
                        var totalChars = 0
                        while (true) {
                            val read = reader.read(buffer)
                            if (read <= 0) break
                            val remaining = MAX_OUTPUT_CHARS - totalChars
                            if (remaining > 0) {
                                val toAppend = minOf(read, remaining)
                                outputBuilder.append(buffer, 0, toAppend)
                                totalChars += toAppend
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Stream closed on timeout/termination; ignore cleanly.
                }
            }.apply {
                isDaemon = true
                start()
            }

            val finished = process.waitFor(clampedTimeout, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                readerThread.join(500)
                "${EXIT_PREFIX}124\nCommand timed out after ${clampedTimeout}s"
            } else {
                readerThread.join(1000)
                val exitCode = process.exitValue()
                "${EXIT_PREFIX}$exitCode\n${outputBuilder.toString().trimEnd()}"
            }
        } catch (t: Throwable) {
            try {
                process?.destroyForcibly()
            } catch (_: Throwable) {
            }
            "${EXIT_PREFIX}1\n${t.javaClass.simpleName}: ${t.message ?: "Shell execution failed"}"
        }
    }

    companion object {
        const val EXIT_PREFIX = "__NETFORGE_EXIT__="
        private const val MAX_OUTPUT_CHARS = 64 * 1024
    }
}
