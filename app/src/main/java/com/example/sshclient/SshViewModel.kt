package com.example.sshclient

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File

data class KeyPromptRequest(
    val message: String,
    val deferred: CompletableDeferred<Boolean>
)

class SshViewModel(application: Application) : AndroidViewModel(application) {

    private companion object {
        /** Max chars retained in the terminal scrollback buffer. ~256 KB is
         *  plenty of visible history while keeping the StateFlow value cheap
         *  to copy on every append (a long session used to grow unbounded). */
        private const val MAX_TERMINAL_CHARS = 256 * 1024
    }

    private val ssh = SshClient(knownHostsFile = File(application.filesDir, "known_hosts"))

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val _isConnecting = MutableStateFlow(false)
    val isConnecting: StateFlow<Boolean> = _isConnecting.asStateFlow()

    /** Accumulated terminal text so the UI can survive config changes.
     *  Capped at [MAX_TERMINAL_CHARS] via a ring window so a long-running
     *  session can't grow this StateFlow without bound. */
    private val _terminalContent = StringBuilder()
    private val _terminalFlow = MutableStateFlow("")
    val terminalContent: StateFlow<String> = _terminalFlow.asStateFlow()

    /** Pending host-key verification request, or null. */
    private val _keyPrompt = MutableStateFlow<KeyPromptRequest?>(null)
    val keyPrompt: StateFlow<KeyPromptRequest?> = _keyPrompt.asStateFlow()

    /** Active port forwards for the UI list. */
    private val _forwards = MutableStateFlow<List<PortForward>>(emptyList())
    val forwards: StateFlow<List<PortForward>> = _forwards.asStateFlow()

    /** Whether a reconnect with the last successful auth is possible. */
    private val _canReconnect = MutableStateFlow(false)
    val canReconnect: StateFlow<Boolean> = _canReconnect.asStateFlow()

    /** One-shot error events surfaced to the UI as Toasts (not just terminal text). */
    private val _errorEvents = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val errorEvents: SharedFlow<String> = _errorEvents.asSharedFlow()

    /** Remembered last successful connect (so a dropped link can be re-established
     *  with one tap, without re-entering the password which isn't persisted). */
    @Volatile private var lastConnect: LastConnect? = null

    init {
        viewModelScope.launch {
            ssh.output.collect { appendTerminal(it) }
        }
        viewModelScope.launch {
            ssh.disconnected.collect {
                if (_isConnected.value) {
                    _isConnected.value = false
                    _forwards.value = emptyList()
                    appendTerminal("\r\n*** Connection lost (remote closed the channel or a keepalive timed out) ***\r\n")
                }
            }
        }
    }

    fun connect(
        auth: AuthConfig,
        host: String,
        port: Int,
        agentForwarding: Boolean = false
    ) {
        if (_isConnected.value || _isConnecting.value) return
        _isConnecting.value = true

        viewModelScope.launch(Dispatchers.IO) {
            try {
                ssh.connect(auth, host, port, ::promptHostKey, agentForwarding)
                // Guard against the narrow race where the remote closed the
                // channel in the instant after connect() returned: the reader's
                // `disconnected` emit would have been ignored (isConnected was
                // still false), so verify the channel is actually still alive
                // before claiming connected.
                if (!ssh.isConnected) {
                    appendTerminal("\r\n*** Error: session closed by remote ***\r\n")
                    return@launch
                }
                _isConnected.value = true
                lastConnect = LastConnect(auth, host, port, agentForwarding)
                _canReconnect.value = true
                appendTerminal("\r\n*** Connected to $host (agent-fwd=$agentForwarding) ***\r\n")
            } catch (e: ConnectCancelledException) {
                appendTerminal("\r\n*** Connection cancelled ***\r\n")
            } catch (e: HostKeyRejectedException) {
                appendTerminal("\r\n*** ${e.message} — connection cancelled ***\r\n")
                _errorEvents.tryEmit("Host key rejected — connection cancelled")
            } catch (e: Exception) {
                appendTerminal("\r\n*** Error: ${e.message} ***\r\n")
                _errorEvents.tryEmit("Connection failed: ${e.message}")
            } finally {
                _isConnecting.value = false
            }
        }
    }

    private fun promptHostKey(message: String): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val req = KeyPromptRequest(message, deferred)
        _keyPrompt.value = req
        val accepted = runBlocking { deferred.await() }
        _keyPrompt.value = null
        return accepted
    }

    fun answerKeyPrompt(accept: Boolean) {
        _keyPrompt.value?.deferred?.complete(accept)
        _keyPrompt.value = null
    }

    fun disconnect() {
        viewModelScope.launch(Dispatchers.IO) {
            val wasConnected = _isConnected.value
            ssh.disconnect()
            _isConnected.value = false
            if (wasConnected) {
                appendTerminal("\r\n*** Disconnected ***\r\n")
            }
        }
    }

    /** Re-establish the last successful session using the remembered auth
     *  (handy when a keepalive drop kills the link — password is otherwise
     *  not retained across UI reconnects for security). */
    fun reconnect() {
        val last = lastConnect ?: return
        connect(last.auth, last.host, last.port, last.agentForwarding)
    }

    /** Wipe the TOFU known_hosts store so the next connect re-prompts for the
     *  host key (useful when a server's key legitimately changed). */
    fun clearKnownHosts() {
        ssh.clearKnownHosts()
    }

    fun send(text: String) {
        if (text.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) { ssh.send(text) }
    }

    fun setInitialSize(cols: Int, rows: Int) {
        viewModelScope.launch(Dispatchers.IO) { ssh.setInitialSize(cols, rows) }
    }

    fun resize(cols: Int, rows: Int) {
        viewModelScope.launch(Dispatchers.IO) { ssh.resize(cols, rows) }
    }

    fun addForward(pf: PortForward) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                when (pf.direction) {
                    PortForward.Direction.LOCAL -> ssh.addLocalForward(pf.listenPort, pf.targetHost, pf.targetPort)
                    PortForward.Direction.REMOTE -> ssh.addRemoteForward(pf.listenPort, pf.targetHost, pf.targetPort)
                }
                _forwards.update { it + pf }
                appendTerminal("\r\n*** ${pf.label()} added ***\r\n")
            } catch (e: Exception) {
                appendTerminal("\r\n*** Forward failed: ${e.message} ***\r\n")
                _errorEvents.tryEmit("Forward failed: ${e.message}")
            }
        }
    }

    fun removeForward(pf: PortForward) {
        viewModelScope.launch(Dispatchers.IO) {
            val list = _forwards.value
            // Only proceed if this forward is still in the active list; otherwise
            // it was already removed (e.g. by the auto-disconnect clearing forwards).
            if (pf !in list) return@launch
            try {
                when (pf.direction) {
                    PortForward.Direction.LOCAL -> ssh.removeLocalForward(pf.listenPort)
                    PortForward.Direction.REMOTE -> ssh.removeRemoteForward(pf.listenPort)
                }
                _forwards.update { it.filter { item -> item != pf } }
                appendTerminal("\r\n*** ${pf.label()} removed ***\r\n")
            } catch (e: Exception) {
                appendTerminal("\r\n*** Remove forward failed: ${e.message} ***\r\n")
                _errorEvents.tryEmit("Remove forward failed: ${e.message}")
            }
        }
    }

    private data class LastConnect(
        val auth: AuthConfig,
        val host: String,
        val port: Int,
        val agentForwarding: Boolean
    )

    private fun appendTerminal(text: String) {
        // Append + cap via a rolling window. Synchronized so concurrent
        // appends from the main-thread collectors and the IO-thread
        // connect/disconnect callbacks don't tear the buffer or the flow.
        synchronized(_terminalContent) {
            _terminalContent.append(text)
            if (_terminalContent.length > MAX_TERMINAL_CHARS) {
                val drop = _terminalContent.length - MAX_TERMINAL_CHARS
                // Drop a whole line if the boundary lands mid-line so we don't
                // render a half ANSI escape sequence at the top of the screen.
                val cut = _terminalContent.indexOf('\n', drop).let { if (it == -1) drop else it + 1 }
                _terminalContent.delete(0, cut)
            }
            _terminalFlow.value = _terminalContent.toString()
        }
    }

    override fun onCleared() {
        answerKeyPrompt(false)
        ssh.disconnect()
    }
}