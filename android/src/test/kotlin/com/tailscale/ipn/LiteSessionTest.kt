// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnState
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteSessionTest {
  private fun LiteSession.Snapshot.withEvent(
      state: Ipn.State?,
      url: String?,
  ): LiteSession.Snapshot = withEvent(LiteSession.Event(State = state?.value, BrowseToURL = url))

  @Test
  fun loginUrlPersistsDuringSignInAndClearsAfterAuthentication() {
    val url = "https://login.tailscale.com/a/test"
    val pending = LiteSession.Snapshot().withEvent(Ipn.State.NeedsLogin, url)
    assertEquals(url, pending.withEvent(null, null).loginUrl)
    assertNull(pending.withEvent(Ipn.State.NeedsMachineAuth, null).loginUrl)
    assertNull(
        pending.withEvent(Ipn.State.Running, null).withEvent(Ipn.State.NeedsLogin, null).loginUrl
    )
  }

  @Test
  fun ignoresAuthUrlOutsideSignInAndRejectsNonHttps() {
    assertNull(LiteSession.Snapshot().withEvent(Ipn.State.Running, "https://example.com").loginUrl)
    assertNull(
        LiteSession.Snapshot().withEvent(Ipn.State.NeedsLogin, "http://example.com").loginUrl
    )
  }

  @Test
  fun onlyAuthenticatedStatesCanResumeVpnAtBoot() {
    assertEquals(
        setOf(Ipn.State.NeedsMachineAuth, Ipn.State.Stopped, Ipn.State.Starting, Ipn.State.Running),
        Ipn.State.entries.filter { it.hasLiteSession() }.toSet(),
    )
  }

  @Test
  fun bootAndStickyRestartRespectTheSavedConnectionSwitch() {
    assertTrue(liteShouldResumeVpn(authenticated = true, enabled = true))
    assertFalse(liteShouldResumeVpn(authenticated = true, enabled = false))
    assertFalse(liteShouldResumeVpn(authenticated = false, enabled = true))
  }

  @Test
  fun peerNotificationsSeedUpdateAndRemoveDevicesByNodeId() {
    val json = Json { ignoreUnknownKeys = true }
    val initial =
        json.decodeFromString<LitePeerEvent>(
            """{"State":6,"InitialStatus":{"Self":{"NodeID":1},"Peer":{
          "peer-a":{"NodeID":2,"DNSName":"old.ts.net.","InNetworkMap":true,"TailscaleIPs":["fd7a::2","100.64.0.2"]},
          "peer-b":{"NodeID":3,"HostName":"ipv6-only","InNetworkMap":true,"TailscaleIPs":["fd7a::3"]},
          "stale":{"NodeID":4,"DNSName":"stale.ts.net.","TailscaleIPs":["100.64.0.4"]}
        }}}"""
        )
    val deltas =
        json.decodeFromString<LitePeerEvent>(
            """{"PeersChanged":[{"ID":2,"Name":"renamed.ts.net.","Addresses":["100.64.0.8/32"]},
          {"ID":5,"Hostinfo":{"Hostname":"new-host"},"Addresses":["100.64.0.5/32"]}],"PeersRemoved":[3]}"""
        )
    val seeded = emptyMap<Long, LitePeer>().withEvent(initial)
    assertEquals(
        mapOf(2L to LitePeer("old.ts.net", "100.64.0.2"), 3L to LitePeer("ipv6-only", "fd7a::3")),
        seeded,
    )
    val updated = seeded.withEvent(deltas)
    assertEquals(
        mapOf(
            2L to LitePeer("renamed.ts.net", "100.64.0.8"),
            5L to LitePeer("new-host", "100.64.0.5"),
        ),
        updated,
    )
    assertEquals(
        emptyMap<Long, LitePeer>(),
        updated.withEvent(LitePeerEvent(State = Ipn.State.NeedsLogin.value)),
    )
    assertEquals(seeded, updated.withEvent(initial))
  }

  @Test
  fun displaysOnlyThisDeviceNameAndAddressesAndWaitsForTunnel() {
    val self = IpnState.PeerStatus(DNSName = "box.tailnet.ts.net.")
    val status = IpnState.Status(Self = self, TailscaleIPs = listOf("100.64.0.1", "fd7a::1"))
    assertEquals("box.tailnet.ts.net\n100.64.0.1\nfd7a::1", deviceDetails(status))
    assertFalse(liteStatusMessage(Ipn.State.Running, false) == R.string.connected)
    assertTrue(liteStatusMessage(Ipn.State.Running, true) == R.string.connected)
  }

  @Test
  fun qrLeavesRoomForTitleAndUrlOnShortOrNarrowScreens() {
    assertEquals(216, liteQrSizeDp(640, 360))
    assertEquals(320, liteQrSizeDp(960, 540))
    assertEquals(208, liteQrSizeDp(240, 640))
  }

  @Test
  fun showsOfflineWarningDuringSignInUntilNetworkReturns() {
    assertTrue(liteShowsOfflineWarning(Ipn.State.NeedsLogin, networkAvailable = false))
    assertFalse(liteShowsOfflineWarning(Ipn.State.NeedsLogin, networkAvailable = true))
    assertFalse(liteShowsOfflineWarning(Ipn.State.Running, networkAvailable = false))
  }

  @Test
  fun selfRenameUpdatesDisplayedDeviceWithoutChangingConnectionState() {
    val json = Json { ignoreUnknownKeys = true }
    val initial =
        json.decodeFromString<LiteSession.Event>(
            """{"State":6,"InitialStatus":{"Self":{"DNSName":"old.ts.net."},"TailscaleIPs":["100.64.0.1"]}}"""
        )
    val rename =
        json.decodeFromString<LiteSession.Event>(
            """{"SelfChange":{"Name":"new.ts.net.","Addresses":["100.64.0.1/32","fd7a::1/128"]}}"""
        )
    val before = LiteSession.Snapshot().withEvent(initial)
    val after = before.withEvent(rename)
    assertEquals("old.ts.net\n100.64.0.1", deviceDetails(before.self))
    assertEquals(Ipn.State.Running, after.state)
    assertEquals("new.ts.net\n100.64.0.1\nfd7a::1", deviceDetails(after.self))
    assertNull(after.withEvent(Ipn.State.NeedsLogin, null).self)

    val beforeRunning =
        LiteSession.Snapshot().withEvent(Ipn.State.NeedsLogin, null).withEvent(rename)
    assertEquals(after.self, beforeRunning.withEvent(Ipn.State.Running, null).self)
  }
}
