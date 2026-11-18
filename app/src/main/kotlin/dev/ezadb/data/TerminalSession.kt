package dev.ezadb.data

import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.shell.AdbPtyShellSession
import com.flyfishxu.kadb.shell.AdbShellPacket
import com.flyfishxu.kadb.shell.AdbShellStream
import com.flyfishxu.kadb.stream.AdbStream
import dev.ezadb.core.TerminalKind
import dev.ezadb.core.TerminalLine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okio.Buffer
import android.content.Context
import dev.ezadb.R

/**
 * An interactive shell on the device. Tries the strongest transport first and falls back
 * when adbd refuses it: PTY (`shell,v2,TERM=…,pty:`) → framed raw shell (`shell,v2,raw:`) →
 * legacy `shell:`. Some firmwares (seen on Android 8 based boxes) reject the PTY service
 * with a bare stream close, which used to surface as "Unknown error".
 */
class TerminalSession(
    private val kadb: Kadb,
    private val context: Context,
    private val scope: CoroutineScope,
    private val onLine: (TerminalLine) -> Unit,
    private val onClosed: (String?) -> Unit,
) {
    private var pty: AdbPtyShellSession? = null
    private var framed: AdbShellStream? = null
    private var raw: AdbStream? = null
    private var job: Job? = null
    var interactive: Boolean = false
        private set

    /**
     * Opens the best shell this device accepts. Blocking: call from a background dispatcher.
     * Returns a localized note when a fallback transport was used, or null for the PTY path.
     * Throws when no streaming shell can be opened at all.
     */
    fun start(): String? {
        var firstFailure: Throwable? = null
        if (kadb.supportsFeature("shell_v2")) {
            val ptyResult = runCatching { kadb.openPtyShellSession() }
            ptyResult.onSuccess { session ->
                pty = session
                interactive = true
                // The PTY echoes input itself; the VM turns echo off right after start.
                runCatching { session.write("stty -echo\n") }
                launchReader { session.read() }
                return null
            }
            firstFailure = ptyResult.exceptionOrNull()

            val framedResult = runCatching { kadb.openShell() }
            framedResult.onSuccess { shell ->
                framed = shell
                interactive = false
                launchReader { shell.read() }
                return fallbackNote(firstFailure)
            }
        }
        val rawResult = runCatching { kadb.open("shell:") }
        rawResult.onSuccess { stream ->
            raw = stream
            interactive = false
            job = scope.launch(Dispatchers.IO) { readRaw() }
            return if (firstFailure != null) fallbackNote(firstFailure) else null
        }
        throw rawResult.exceptionOrNull() ?: firstFailure ?: IllegalStateException("no shell transport")
    }

    fun send(text: String) {
        pty?.write(text) ?: framed?.write(text) ?: raw?.sink?.apply {
            writeUtf8(text)
            flush()
        }
    }

    fun sendLine(command: String) {
        send(command + "\n")
    }

    fun interrupt() = send("\u0003")
    fun eof() = send("\u0004")

    fun resize(rows: Int, cols: Int) {
        runCatching { pty?.resize(rows, cols) }
        runCatching { framed?.resize(rows, cols) }
    }

    fun close() {
        job?.cancel()
        shutdown()
    }

    private fun launchReader(read: () -> AdbShellPacket) {
        job = scope.launch(Dispatchers.IO) { readPackets(read) }
    }

    private fun fallbackNote(cause: Throwable?): String =
        context.getString(R.string.terminal_pty_fallback, cause?.let { AdbErrors.message(context, it) }.orEmpty())

    private fun shutdown() {
        runCatching { pty?.close() }
        runCatching { framed?.close() }
        runCatching { raw?.close() }
        pty = null
        framed = null
        raw = null
    }

    private suspend fun readPackets(read: () -> AdbShellPacket) {
        try {
            while (scope.isActive) {
                when (val packet = read()) {
                    is AdbShellPacket.StdOut -> emit(String(packet.payload, Charsets.UTF_8), TerminalKind.STDOUT)
                    is AdbShellPacket.StdError -> emit(String(packet.payload, Charsets.UTF_8), TerminalKind.STDERR)
                    is AdbShellPacket.Exit -> {
                        val code = packet.payload.firstOrNull()?.toInt()?.and(0xFF) ?: 0
                        onLine(TerminalLine(context.getString(R.string.terminal_exit_code, code), TerminalKind.EXIT))
                        break
                    }
                }
            }
            onClosed(null)
        } catch (error: Throwable) {
            onClosed(AdbErrors.message(context, error).ifBlank { context.getString(R.string.terminal_closed) })
        } finally {
            shutdown()
        }
    }

    private suspend fun readRaw() {
        val stream = raw ?: return
        val buffer = Buffer()
        try {
            while (scope.isActive) {
                val read = stream.source.read(buffer, 8192L)
                if (read == -1L) break
                emit(buffer.readString(Charsets.UTF_8), TerminalKind.STDOUT)
            }
            onClosed(null)
        } catch (error: Throwable) {
            onClosed(AdbErrors.message(context, error).ifBlank { context.getString(R.string.terminal_closed) })
        } finally {
            runCatching { stream.close() }
        }
    }

    private fun emit(text: String, kind: TerminalKind) {
        if (text.isEmpty()) return
        onLine(TerminalLine(text, kind))
    }
}
