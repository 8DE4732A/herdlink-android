package io.github.herdlink.android

import android.app.Application
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal class FleetModel(app: Application) : AndroidViewModel(app) {
    private val store = CredentialStore(app)
    private val http = RelayConnection.defaultHttpClient()
    private val _connections = MutableStateFlow<List<RelayConnection>>(emptyList())
    val connections = _connections.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()
    // This pending pairing (including its one-time token) exists only in memory.
    private val _pendingCleartext = MutableStateFlow<HostProfile?>(null)
    val pendingCleartext = _pendingCleartext.asStateFlow()
    private var foreground = false

    init {
        try {
            _connections.value = store.load().map(::makeConnection)
        } catch (_: Exception) {
            _error.value = "Unable to read protected device storage. Existing credentials were not overwritten."
        }
    }
    private fun makeConnection(profile: HostProfile): RelayConnection {
        return RelayConnection(profile, http, store::upsert, Build.MODEL.take(80))
    }

    fun pair(link: String): Boolean {
        val profile = try { HostProfile.parse(link) } catch (e: PairingException) {
            _error.value = e.message
            return false
        }
        if (profile.cleartextRelay) {
            _pendingCleartext.value = profile
            return true
        }
        return addProfile(profile)
    }

    fun confirmCleartextPair() {
        val profile = _pendingCleartext.value ?: return
        _pendingCleartext.value = null
        addProfile(profile)
    }

    fun cancelCleartextPair() {
        _pendingCleartext.value = null
    }

    private fun addProfile(profile: HostProfile): Boolean {
        if (_connections.value.any { it.profile.hostId == profile.hostId }) {
            _error.value = "This machine is already listed. Remove it before pairing again."
            return false
        }
        if (_connections.value.size >= 32) {
            _error.value = "Machine limit reached (32)."
            return false
        }
        val c = makeConnection(profile)
        _connections.value = _connections.value + c
        if (foreground) c.start()
        return true
    }

    fun remove(connection: RelayConnection) {
        connection.close()
        try {
            store.remove(connection.profile.hostId)
            _connections.value = _connections.value.filterNot { it === connection }
        } catch (_: Exception) {
            _error.value = "Could not remove protected device credentials. Try again."
        }
    }

    fun onForeground() {
        foreground = true
        _connections.value.forEach { it.start() }
    }

    fun onBackground() {
        foreground = false
        // MVP is foreground-only; closing sockets releases remote input and reduces mobile power use.
        _connections.value.forEach { it.pause() }
    }

    fun clearError() { _error.value = null }

    override fun onCleared() {
        _pendingCleartext.value = null
        _connections.value.forEach { it.close() }
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
        super.onCleared()
    }
}
