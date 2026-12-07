// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnState
import com.tailscale.ipn.util.TSLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.runningFold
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

internal fun liteShouldResumeVpn(authenticated: Boolean, enabled: Boolean): Boolean =
    authenticated && enabled

internal class LiteSession(private val app: App) {
  data class Snapshot(
      val state: Ipn.State = Ipn.State.NoState,
      val loginUrl: String? = null,
      val self: IpnState.Status? = null,
  )

  @Serializable
  internal data class Event(
      val State: Int? = null,
      val BrowseToURL: String? = null,
      val InitialStatus: IpnState.Status? = null,
      val SelfChange: SelfNode? = null,
  ) {
    val state: Ipn.State?
      get() = State?.let { Ipn.State.fromInt(it) }
  }

  @Serializable
  internal data class SelfNode(
      val Name: String = "",
      val Addresses: List<String>? = null,
      val Hostinfo: HostInfo? = null,
  ) {
    @Serializable data class HostInfo(val Hostname: String? = null)

    fun status(): IpnState.Status =
        IpnState.Status(
            Self = IpnState.PeerStatus(DNSName = Name, HostName = Hostinfo?.Hostname.orEmpty()),
            TailscaleIPs = Addresses?.map { it.substringBefore('/') },
        )
  }

  private val json = Json { ignoreUnknownKeys = true }
  private val _snapshot = MutableStateFlow(Snapshot())
  val snapshot = _snapshot.asStateFlow()
  val vpnActive = MutableStateFlow(false)
  private var watcher: NotificationManager? = null

  @OptIn(ExperimentalSerializationApi::class)
  fun start(backend: Application) {
    app.applicationScope.launch(Dispatchers.IO) {
      watcher =
          backend.watchNotifications(NOTIFY_INITIAL_STATE or NOTIFY_INITIAL_STATUS) { stream ->
            runCatching {
              val event = json.decodeFromStream<Event>(stream.inputStream())
              val state = event.state
              if (state != null && state != Ipn.State.NoState) {
                app.rememberVpnSession(state.hasLiteSession())
              }
              if (
                  state?.hasLiteSession() == true &&
                      _snapshot.value.state == Ipn.State.NeedsLogin &&
                      !app.liteVpnEnabled.value
              ) {
                app.setWantRunning(false)
              }
              _snapshot.update { it.withEvent(event) }
            }
                .onFailure { TSLog.e("LiteSession", "Could not read backend notification") }
          }
    }
  }

  fun clearLoginUrl() {
    _snapshot.update { it.copy(loginUrl = null) }
  }

  @OptIn(ExperimentalSerializationApi::class)
  fun watchPeers(backend: Application) = callbackFlow {
    val watcher =
        backend.watchNotifications(
            NOTIFY_INITIAL_STATE or
                NOTIFY_INITIAL_STATUS or
                NOTIFY_PEER_CHANGES or
                NOTIFY_PEER_PATCHES or
                NOTIFY_SUSPEND_WHEN_BEHIND
        ) { stream ->
          runCatching {
            val event = json.decodeFromStream<LitePeerEvent>(stream.inputStream())
            if (event.hasPeerUpdate()) trySendBlocking(event)
          }
              .onFailure { TSLog.e("LiteSession", "Could not read peer notification") }
        }
    awaitClose { watcher.stop() }
  }
      .runningFold(emptyMap<Long, LitePeer>()) { peers, event -> peers.withEvent(event) }
      .distinctUntilChanged()
      .flowOn(Dispatchers.IO)

  fun stop() {
    watcher?.stop()
  }

  private companion object {
    const val NOTIFY_INITIAL_STATE = 1L shl 1
    const val NOTIFY_PEER_CHANGES = 1L shl 12
    const val NOTIFY_INITIAL_STATUS = 1L shl 14
    const val NOTIFY_PEER_PATCHES = 1L shl 15
    const val NOTIFY_SUSPEND_WHEN_BEHIND = 1L shl 19
  }
}

internal fun LiteSession.Snapshot.withEvent(event: LiteSession.Event): LiteSession.Snapshot {
  val next = event.state ?: state
  val nextUrl =
      if (next == Ipn.State.NeedsLogin) {
        event.BrowseToURL?.takeIf { it.startsWith("https://") } ?: loginUrl
      } else {
        null
      }
  val nextSelf =
      if (state.hasLiteSession() && !next.hasLiteSession()) {
        null
      } else {
        event.SelfChange?.status() ?: event.InitialStatus ?: self
      }
  return LiteSession.Snapshot(next, nextUrl, nextSelf)
}
