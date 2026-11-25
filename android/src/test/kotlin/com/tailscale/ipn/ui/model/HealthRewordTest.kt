// SPDX-License-Identifier: GPL-2.0-or-later

package com.tailscale.ipn.ui.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthRewordTest {
  private fun warning(code: String, title: String, text: String) =
      Health.UnhealthyState(WarnableCode = code, Severity = Health.Severity.medium, Title = title, Text = text)

  @Test
  fun aLoginErrorThatIsTheServerNotBeingReachedDoesNotSayLoggedOut() {
    // what both phones showed for hours with no way to the server
    val w =
        warning(
            "login-state",
            "Logged out",
            "You are logged out. The last login error was: fetch control key: Get " +
                "\"https://headscale.example.com/key?v=149\": failed to resolve \"headscale.example.com\"",
        )
    val r = w.reworded()
    assertEquals("Can't reach the tailnet server", r.Title)
    assertTrue(r.Text.contains("still signed in"))
    assertEquals("login-state", r.WarnableCode) // still the same warning to the notifier
  }

  @Test
  fun aCancelledFetchDuringARestartIsTheSame() {
    val w = warning("login-state", "Logged out", "You are logged out. The last login error was: fetch control key: Get \"https://x/key\": context canceled")
    assertEquals("Can't reach the tailnet server", w.reworded().Title)
  }

  @Test
  fun aRealLogoutIsLeftAlone() {
    val plain = warning("login-state", "Logged out", "You are logged out.")
    assertEquals(plain, plain.reworded())
    val expired = warning("login-state", "Logged out", "You are logged out. The last login error was: node key expired, please re-authenticate")
    assertEquals("Logged out", expired.reworded().Title)
  }

  @Test
  fun outOfSyncSaysTheMeshIsNotAffected() {
    val w = warning("not-in-map-poll", "Out of sync", "Unable to connect to the Tailscale coordination server to synchronize the state of your tailnet.")
    val r = w.reworded()
    assertEquals("Waiting for the tailnet server", r.Title)
    assertTrue(r.Text.contains("local mesh is not affected"))
  }

  @Test
  fun otherWarningsAreUntouched() {
    val w = warning("no-derp-connection", "Relay server unavailable", "Tailscale could not connect to the relay server.")
    assertEquals(w, w.reworded())
  }

  @Test
  fun networkErrorsAreRecognisedAndOtherTextIsNot() {
    assertTrue(Health.isNetworkLoginError("dial tcp 93.184.216.34:443: i/o timeout"))
    assertTrue(Health.isNetworkLoginError("lookup headscale.example.com: no such host"))
    assertFalse(Health.isNetworkLoginError("invalid auth key"))
    assertFalse(Health.isNetworkLoginError(""))
  }
}
