package com.tailscale.ipn

import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiteSessionTest {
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
  fun displaysOnlyThisDeviceNameAndAddressesAndWaitsForTunnel() {
    val self = IpnState.PeerStatus(DNSName = "box.tailnet.ts.net.")
    val status = IpnState.Status(Self = self, TailscaleIPs = listOf("100.64.0.1", "fd7a::1"))
    assertEquals("box.tailnet.ts.net\n100.64.0.1\nfd7a::1", deviceDetails(status))
    assertFalse(liteStatusMessage(Ipn.State.Running, false) == R.string.connected)
    assertTrue(liteStatusMessage(Ipn.State.Running, true) == R.string.connected)
  }
}
