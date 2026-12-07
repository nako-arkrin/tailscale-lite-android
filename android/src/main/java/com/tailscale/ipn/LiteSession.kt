package com.tailscale.ipn

import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnState
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import libtailscale.Application
import libtailscale.NotificationManager

internal fun Ipn.State.hasLiteSession(): Boolean =
    this == Ipn.State.NeedsMachineAuth ||
        this == Ipn.State.Stopped ||
        this == Ipn.State.Starting ||
        this == Ipn.State.Running

internal class LiteSession(private val app: App) {
  data class Snapshot(val state: Ipn.State = Ipn.State.NoState, val loginUrl: String? = null)

  @Serializable private data class Event(val State: Int? = null, val BrowseToURL: String? = null)

  private val json = Json { ignoreUnknownKeys = true }
  private val _snapshot = MutableStateFlow(Snapshot())
  val snapshot = _snapshot.asStateFlow()
  private val _self = MutableStateFlow<IpnState.Status?>(null)
  val self = _self.asStateFlow()
  val vpnActive = MutableStateFlow(false)
  private var watcher: NotificationManager? = null

  @OptIn(ExperimentalSerializationApi::class)
  fun start(backend: Application) {
    app.applicationScope.launch(Dispatchers.IO) {
      watcher =
          backend.watchNotifications(2) { stream ->
            runCatching {
              val event = json.decodeFromStream<Event>(stream.inputStream())
              val state = event.State?.let { Ipn.State.fromInt(it) }
              if (state != null && state != Ipn.State.NoState) {
                app.rememberVpnSession(state.hasLiteSession())
              }
              _snapshot.update { it.withEvent(state, event.BrowseToURL) }
            }
                .onFailure { TSLog.e("LiteSession", "Could not read backend notification") }
          }
    }
    app.applicationScope.launch {
      snapshot.collect { (state) ->
        if (!state.hasLiteSession()) {
          _self.value = null
        } else {
          Client(app.applicationScope).statusWithoutPeers { result ->
            if (snapshot.value.state == state) {
              result.onSuccess { _self.value = it }
            }
          }
        }
      }
    }
  }

  fun clearLoginUrl() {
    _snapshot.update { it.copy(loginUrl = null) }
  }

  fun stop() {
    watcher?.stop()
  }
}

internal fun LiteSession.Snapshot.withEvent(state: Ipn.State?, url: String?): LiteSession.Snapshot {
  val next = state ?: this.state
  val nextUrl =
      if (next == Ipn.State.NeedsLogin) {
        url?.takeIf { it.startsWith("https://") } ?: loginUrl
      } else {
        null
      }
  return LiteSession.Snapshot(next, nextUrl)
}
