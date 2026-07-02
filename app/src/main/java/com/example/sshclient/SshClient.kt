package com.example.sshclient

import android.util.Log
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.io.File
import java.io.InputStreamReader

/**
 * Prompt callback invoked on the SSH worker thread when JSch wants the user
 * to accept a new/changed host key. Must block until the user answers.
 * `message` already contains the key type + fingerprint text from JSch.
 */
typealias KeyPrompt = (message: String) -> Boolean

/** Authentication configuration. Exactly one of [password] / [keyPath] is used. */
data class AuthConfig(
    val user: String,
    val password: String? = null,
    /** Absolute path to a private key file on disk, or null for password auth. */
    val keyPath: String? = null,
    /** Passphrase for [keyPath]; null/empty if the key is unencrypted. */
    val keyPassphrase: String? = null
)

data class PortForward(
    val direction: Direction,
    /** Port the listener binds on (client side for LOCAL, server side for REMOTE). */
    val listenPort: Int,
    /** Host the forward targets (from the listening side's network). */
    val targetHost: String,
    /** Port the forward targets. */
    val targetPort: Int
) {
    enum class Direction { LOCAL, REMOTE }

    fun label(): String = when (direction) {
        Direction.LOCAL  -> "L $listenPort -> $targetHost:$targetPort"
        Direction.REMOTE -> "R $listenPort -> $targetHost:$targetPort"
    }
}

/** Thrown by [SshClient.connect] when the user rejected the host-key prompt,
 *  so the ViewModel can surface a clean "cancelled" message instead of a raw
 *  JSch `Auth fail` / `cancel` string. */
class HostKeyRejectedException(message: String) : Exception(message)

/** Thrown when connect() was cancelled via disconnect() (thread interrupt /
 *  socket close). Lets the ViewModel distinguish a deliberate cancel from a
 *  genuine failure. */
class ConnectCancelledException : Exception("cancelled")

class SshClient(private val knownHostsFile: File? = null) {

    @Volatile private var session: Session? = null
    @Volatile private var shell: ChannelShell? = null
    private var readerThread: Thread? = null
    @Volatile private var running = false

    // The thread currently inside connect()'s blocking JSch calls (session
    // connect / channel open). Kept so disconnect() can interrupt it instead
    // of waiting up to 15s for the socket connect timeout to elapse.
    @Volatile private var connectThread: Thread? = null
    // A session that has been created but not yet finished connecting; close
    // it from disconnect() to unblock a connect() stuck in socket I/O.
    @Volatile private var pendingSession: Session? = null
    // Set by the wrapped host-key prompt when the user taps "Reject"; lets
    // connect() throw a typed exception for a clean UI message.
    @Volatile private var hostKeyRejected = false

    // DROP_OLDEST so a slow UI consumer never blocks the reader; a generous
    // buffer makes drops extremely unlikely in practice.
    private val _output = MutableSharedFlow<String>(
        replay = 0,
        extraBufferCapacity = 4096,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val output: SharedFlow<String> = _output.asSharedFlow()

    /** Emits when the remote side closes the channel unexpectedly. */
    private val _disconnected = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val disconnected: SharedFlow<Unit> = _disconnected.asSharedFlow()

    fun connect(
        auth: AuthConfig,
        host: String,
        port: Int,
        onKeyPrompt: KeyPrompt,
        agentForwarding: Boolean = false
    ) {
        require(session == null) { "Already connected" }
        val jsch = JSch()
        hostKeyRejected = false

        // Wrap the prompt so a "Reject" answer is flagged for connect()'s
        // catch block, producing a clean HostKeyRejectedException instead of
        // leaking JSch's raw "Auth fail"/"cancel" text to the UI.
        val wrappedPrompt: KeyPrompt = { msg ->
            val ok = onKeyPrompt(msg)
            if (!ok) hostKeyRejected = true
            ok
        }

        // Set up TOFU known_hosts storage so accepted keys are remembered.
        if (knownHostsFile != null) {
            if (!knownHostsFile.exists()) knownHostsFile.createNewFile()
            jsch.setKnownHosts(knownHostsFile.absolutePath)
        }

        // Public-key auth: register the identity (with passphrase) before the
        // session is created. JSch will try it first, then fall back to
        // password if present.
        if (auth.keyPath != null) {
            val pass = auth.keyPassphrase?.takeIf { it.isNotEmpty() }?.toByteArray()
            jsch.addIdentity(auth.keyPath, pass)
        }

        val s = jsch.getSession(auth.user, host, port)
        s.setConfig("StrictHostKeyChecking", "ask")
        s.setConfig("HashKnownHosts", "yes")
        // Keep NAT from killing idle mobile connections.
        s.serverAliveInterval = 15_000
        s.serverAliveCountMax = 3

        if (auth.password != null) s.setPassword(auth.password)

        val userInfo = InteractiveUserInfo(
            password = auth.password ?: "",
            passphrase = auth.keyPassphrase ?: "",
            keyPrompt = wrappedPrompt
        )
        s.userInfo = userInfo

        // Expose the not-yet-fully-connected session + the current thread so a
        // concurrent disconnect() can unblock the blocking connect() below by
        // closing the socket and interrupting the thread.
        pendingSession = s
        connectThread = Thread.currentThread()
        try {
            // 5s timeout: Thread.interrupt() does NOT unblock a plain
            // java.net.Socket.connect() — only NIO channels are interruptible.
            // A shorter timeout limits the worst-case wait for an unreachable
            // host so the Cancel button doesn't appear to do nothing.
            s.connect(5000)
            session = s
            pendingSession = null

            val ch = s.openChannel("shell") as ChannelShell
            ch.setPtyType("xterm")
            if (agentForwarding) ch.setAgentForwarding(true)
            if (pendingCols > 0 && pendingRows > 0) {
                ch.setPtySize(pendingCols, pendingRows, pendingCols * 8, pendingRows * 16)
            }
            ch.connect(5000)
            shell = ch

            running = true
            readerThread = Thread({ readLoop(ch) }, "ssh-reader").apply {
                isDaemon = true
                start()
            }
        } catch (e: Throwable) {
            // Clean up any half-built session so its socket doesn't linger.
            // Also null out session/shell so the next connect() isn't blocked
            // by the "Already connected" guard (happens when the SSH handshake
            // succeeds but the shell channel open/connect fails).
            try { s.disconnect() } catch (_: Exception) {}
            session = null
            shell = null
            // Distinguish a deliberate cancel (disconnect() called during
            // connect) from a genuine failure.
            if (Thread.interrupted()) throw ConnectCancelledException()
            if (hostKeyRejected) throw HostKeyRejectedException("Host key rejected")
            throw e
        } finally {
            pendingSession = null
            connectThread = null
        }
    }

    private fun readLoop(ch: ChannelShell) {
        // InputStreamReader holds back trailing partial multi-byte sequences
        // until enough bytes arrive, so UTF-8 isn't corrupted across reads.
        val reader = InputStreamReader(ch.getInputStream(), Charsets.UTF_8)
        val buffer = CharArray(4096)
        try {
            while (running && !ch.isClosed) {
                // Poll ready() so we never block inside read() — this lets the
                // loop notice ch.isClosed becoming true (e.g. after `exit`)
                // even while the terminal is idle, instead of hanging forever.
                if (reader.ready()) {
                    val n = reader.read(buffer)
                    if (n > 0) {
                        _output.tryEmit(String(buffer, 0, n))
                    } else if (n == -1) {
                        break
                    }
                } else {
                    Thread.sleep(50)
                }
            }
        } catch (e: Exception) {
            if (running) Log.e("SshClient", "read error", e)
        } finally {
            // If we're still "running" here, the loop exited because the
            // remote closed the channel (not because disconnect() was called).
            if (running) {
                running = false
                try { ch.disconnect() } catch (_: Exception) {}
                try { session?.disconnect() } catch (_: Exception) {}
                shell = null
                session = null
                _disconnected.tryEmit(Unit)
            }
        }
    }

    private val sendLock = Any()

    fun send(text: String) {
        val ch = shell ?: return
        try {
            synchronized(sendLock) {
                ch.getOutputStream().apply {
                    write(text.toByteArray(Charsets.UTF_8))
                    flush()
                }
            }
        } catch (e: Exception) {
            Log.e("SshClient", "send error", e)
        }
    }

    /** Remembered geometry set by the WebView before the connection is up. */
    @Volatile private var pendingCols: Int = 0
    @Volatile private var pendingRows: Int = 0

    fun setInitialSize(cols: Int, rows: Int) {
        pendingCols = cols
        pendingRows = rows
        if (cols > 0 && rows > 0 && isConnected) {
            try { shell?.setPtySize(cols, rows, cols * 8, rows * 16) } catch (_: Exception) {}
        }
    }

    fun resize(cols: Int, rows: Int) {
        if (!isConnected) {
            pendingCols = cols; pendingRows = rows; return
        }
        try { shell?.setPtySize(cols, rows, cols * 8, rows * 16) } catch (_: Exception) {}
    }

    // ---------------------------------------------------------------- Port forwarding

    fun addLocalForward(listenPort: Int, targetHost: String, targetPort: Int): Int {
        val s = session ?: throw IllegalStateException("Not connected")
        return s.setPortForwardingL(listenPort, targetHost, targetPort)
    }

    fun addRemoteForward(listenPort: Int, targetHost: String, targetPort: Int) {
        val s = session ?: throw IllegalStateException("Not connected")
        s.setPortForwardingR(listenPort, targetHost, targetPort)
    }

    fun removeLocalForward(listenPort: Int) {
        session?.delPortForwardingL(listenPort)
    }

    fun removeRemoteForward(listenPort: Int) {
        session?.delPortForwardingR(listenPort)
    }

    fun disconnect() {
        running = false
        // If a connect() is mid-flight, unblock its socket I/O: interrupt the
        // worker thread and close the half-built session socket. Without this
        // a Disconnect tap during handshake waits up to 15s for the connect
        // timeout.
        connectThread?.interrupt()
        try { pendingSession?.disconnect() } catch (_: Exception) {}
        try { shell?.disconnect() } catch (_: Exception) {}
        try { session?.disconnect() } catch (_: Exception) {}
        shell = null
        session = null
        readerThread = null
    }

    val isConnected: Boolean get() = session?.isConnected == true && shell?.isConnected == true

    /** Delete the TOFU known_hosts store (no-op while a session is open so we
     *  don't confuse JSch's in-memory host key cache). */
    fun clearKnownHosts() {
        if (isConnected) return
        try { knownHostsFile?.delete() } catch (_: Exception) {}
    }
}

/**
 * Bridges JSch's blocking [UserInfo] callbacks to the Android UI.
 * [promptYesNo] runs on the SSH thread and delegates to [keyPrompt].
 */
private class InteractiveUserInfo(
    private val password: String,
    private val passphrase: String,
    private val keyPrompt: KeyPrompt
) : UserInfo {

    override fun getPassphrase(): String = passphrase
    override fun getPassword(): String = password

    override fun promptPassphrase(message: String?): Boolean = passphrase.isNotEmpty()

    override fun promptPassword(message: String?): Boolean = true

    override fun promptYesNo(message: String?): Boolean {
        if (message.isNullOrEmpty()) return false
        return try {
            keyPrompt(message)
        } catch (e: Exception) {
            Log.e("SshClient", "key prompt failed", e)
            false
        }
    }

    override fun showMessage(message: String?) { /* no-op */ }
}