// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import com.tailscale.ipn.ui.model.Ipn
import kotlinx.serialization.Serializable

internal data class LitePeer(val name: String, val address: String)

@Serializable
internal data class LitePeerEvent(
    val State: Int? = null,
    val InitialStatus: Status? = null,
    val PeersChanged: List<Node> = emptyList(),
    val PeersRemoved: List<Long> = emptyList(),
) {
  @Serializable data class Status(val Peer: Map<String, Peer>? = null)

  @Serializable
  data class Peer(
      val NodeID: Long = 0,
      val DNSName: String = "",
      val HostName: String = "",
      val TailscaleIPs: List<String>? = null,
      val InNetworkMap: Boolean = false,
  )

  @Serializable
  data class Node(
      val ID: Long,
      val Name: String = "",
      val Hostinfo: LiteSession.SelfNode.HostInfo? = null,
      val Addresses: List<String>? = null,
  )

  fun hasPeerUpdate(): Boolean =
      InitialStatus != null ||
          PeersChanged.isNotEmpty() ||
          PeersRemoved.isNotEmpty() ||
          State == Ipn.State.NeedsLogin.value
}

internal fun Map<Long, LitePeer>.withEvent(event: LitePeerEvent): Map<Long, LitePeer> {
  if (event.State == Ipn.State.NeedsLogin.value) return emptyMap()
  val peers =
      event.InitialStatus?.let { status ->
        buildMap {
          for (peer in status.Peer.orEmpty().values) {
            if (!peer.InNetworkMap || peer.NodeID == 0L) continue
            litePeer(peer.DNSName, peer.HostName, peer.TailscaleIPs)?.let { put(peer.NodeID, it) }
          }
        }
      } ?: this
  if (event.PeersChanged.isEmpty() && event.PeersRemoved.isEmpty()) return peers
  return peers.toMutableMap().apply {
    for (node in event.PeersChanged) {
      val peer = litePeer(node.Name, node.Hostinfo?.Hostname.orEmpty(), node.Addresses)
      if (peer == null) remove(node.ID) else put(node.ID, peer)
    }
    for (id in event.PeersRemoved) remove(id)
  }
}

private fun litePeer(dnsName: String, hostName: String, addresses: List<String>?): LitePeer? {
  val ips = addresses.orEmpty().map { it.substringBefore('/') }.filter(String::isNotBlank)
  val ip = ips.firstOrNull { ':' !in it } ?: ips.firstOrNull() ?: return null
  val name = dnsName.trimEnd('.').ifEmpty { hostName }.ifEmpty { ip }
  return LitePeer(name, ip)
}
