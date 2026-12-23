package com.freeftp.app

import com.freeftp.core.Protocol
import com.freeftp.core.RemoteClient
import com.freeftp.core.ServerProfile
import com.freeftp.core.ftp.FtpRemoteClient
import com.freeftp.core.sftp.HostKeyPolicy
import com.freeftp.core.sftp.HostKeyStore
import com.freeftp.core.sftp.SftpRemoteClient
import com.freeftp.core.transfer.TransferManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The live connection to a server, plus the transfer queue that runs alongside it.
 *
 * Browsing and transferring get **separate** connections. A single FTP control channel
 * can carry only one operation at a time, so sharing one would mean the file list froze
 * for the length of every download; two connections let the user keep browsing while
 * bytes move, which is what every desktop client does.
 */
class SessionHolder(private val hostKeys: HostKeyStore) {

    private val _profile = MutableStateFlow<ServerProfile?>(null)
    val profile: StateFlow<ServerProfile?> = _profile.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val browseMutex = Mutex()
    private val transferMutex = Mutex()

    private var browseClient: RemoteClient? = null
    private var transferClient: RemoteClient? = null
    private var browseLastUsed = 0L
    private var transferLastUsed = 0L

    val transfers: TransferManager = TransferManager(
        scope = scope,
        clientProvider = { transferClient() },
    )

    /**
     * Opens a connection for [profile]. When [trustNewHostKey] is false an unknown SSH
     * host key aborts the connection, so the user can be shown the fingerprint first.
     */
    suspend fun connect(profile: ServerProfile, trustNewHostKey: Boolean): Unit = browseMutex.withLock {
        closeAll()
        val fresh = newClient(profile, trustNewHostKey)
        fresh.connect()
        browseClient = fresh
        browseLastUsed = System.currentTimeMillis()
        _profile.value = profile
    }

    /** Runs [block] against the browsing connection, one caller at a time. */
    suspend fun <T> withClient(block: (RemoteClient) -> T): T = browseMutex.withLock {
        val active = browseClient ?: error("Not connected")
        if (!isUsable(active, browseLastUsed)) active.connect()
        browseLastUsed = System.currentTimeMillis()
        block(active)
    }

    /**
     * Records an edit to the profile this session is running, so a change made while
     * connected (a new start folder, say) is reflected without reconnecting.
     */
    fun updateProfile(profile: ServerProfile) {
        if (_profile.value?.id == profile.id) _profile.value = profile
    }

    suspend fun disconnect() = browseMutex.withLock { closeAll() }

    private suspend fun transferClient(): RemoteClient = transferMutex.withLock {
        val profile = _profile.value ?: error("Not connected")
        transferClient?.takeIf { isUsable(it, transferLastUsed) }?.let {
            transferLastUsed = System.currentTimeMillis()
            return it
        }
        runCatching { transferClient?.disconnect() }
        // A transfer connection reuses the host key already accepted for this session.
        newClient(profile, trustNewHostKey = true).also {
            it.connect()
            transferClient = it
            transferLastUsed = System.currentTimeMillis()
        }
    }

    /**
     * Whether a connection can be trusted without trying it first.
     *
     * `isConnected` only reports what the local socket believes, and a server that has
     * timed the session out leaves it believing the wrong thing. After a spell of
     * inactivity — long enough for a server to have given up, short enough not to
     * matter mid-batch — the connection is asked a cheap question instead, so the cost
     * of a stale session is one extra round trip rather than a failed transfer.
     */
    private fun isUsable(client: RemoteClient, lastUsed: Long): Boolean {
        if (!client.isConnected) return false
        if (System.currentTimeMillis() - lastUsed < LIVENESS_PROBE_AFTER_MILLIS) return true
        return runCatching { client.workingDirectory() }.isSuccess
    }

    private fun newClient(profile: ServerProfile, trustNewHostKey: Boolean): RemoteClient =
        when (profile.protocol) {
            Protocol.SFTP -> SftpRemoteClient(
                profile = profile,
                hostKeyStore = hostKeys,
                hostKeyPolicy = if (trustNewHostKey) HostKeyPolicy.TRUST_ON_FIRST_USE else HostKeyPolicy.STRICT,
            )

            else -> FtpRemoteClient(profile)
        }

    private companion object {
        /** Idle time after which a connection is probed rather than trusted. */
        const val LIVENESS_PROBE_AFTER_MILLIS = 15_000L
    }

    private fun closeAll() {
        runCatching { browseClient?.disconnect() }
        runCatching { transferClient?.disconnect() }
        browseClient = null
        transferClient = null
        _profile.value = null
    }
}
