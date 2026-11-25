// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.model

import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import com.tailscale.ipn.ui.theme.warning
import kotlinx.serialization.Serializable

class Health {
  companion object {
    private val NETWORK_ERRORS =
        listOf(
            "fetch control key",
            "context canceled",
            "failed to resolve",
            "no such host",
            "dial tcp",
            "i/o timeout",
            "connection refused",
            "connection reset",
            "network is unreachable",
            "no route to host",
            "tls handshake",
            "deadline exceeded",
            "refused",
        )

    /** True if a login error text is the phone failing to reach the server, not the server turning it away. */
    fun isNetworkLoginError(text: String): Boolean {
      val t = text.lowercase()
      return NETWORK_ERRORS.any { t.contains(it) }
    }
  }

  @Serializable
  data class State(
      // WarnableCode -> UnhealthyState or null
      var Warnings: Map<String, UnhealthyState?>? = null,
  )

  @Serializable
  data class UnhealthyState(
      var WarnableCode: String,
      var Severity: Severity,
      var Title: String,
      var Text: String,
      var BrokenSince: String? = null,
      var Args: Map<String, String>? = null,
      var ImpactsConnectivity: Boolean? = false,
      var DependsOn: List<String>? = null, // an array of WarnableCodes this depends on
  ) : Comparable<UnhealthyState> {
    fun hiddenByDependencies(currentWarnableCodes: Set<String>): Boolean {
      return this.DependsOn?.let {
        it.any { depWarnableCode -> currentWarnableCodes.contains(depWarnableCode) }
      } == true
    }

    /**
     * The warning as this app words it. Two of Tailscale's own warnings read as "your account is broken" when the
     * cause is only that the tailnet server cannot be reached from where the phone is, which is the normal state on a
     * mesh with no way out: "Logged out" whose last login error is a failed fetch of the server's key (or a lookup,
     * connection or timeout failure), and "Out of sync". Nothing needs signing in again, and the local mesh is not
     * affected, so they say so. Everything else is left as Tailscale says it, and a real logout (no network error
     * in it) stays "Logged out".
     */
    fun reworded(): UnhealthyState =
        when {
          WarnableCode == "login-state" && Health.isNetworkLoginError(Text) ->
              copy(
                  Title = "Can't reach the tailnet server",
                  Text =
                      "You are still signed in; nothing needs signing in again. The phone just can't reach the " +
                          "tailnet server from where it is. The local mesh keeps working, and the tailnet " +
                          "comes back by itself when a network that reaches the server is up (the mesh " +
                          "gateway's internet, Wi-Fi or mobile data).",
              )
          WarnableCode == "not-in-map-poll" ->
              copy(
                  Title = "Waiting for the tailnet server",
                  Text =
                      "Nothing heard from the tailnet server for a few minutes. The local mesh is not " +
                          "affected; this clears by itself when a path to the server is back.",
              )
          else -> this
        }

    /** Hydrated value copied to the clipboard for debugging. */
    val clipboardText: String
      get() = "$WarnableCode: $Title" + if (Text.isNotEmpty()) "\n$Text" else ""

    override fun compareTo(other: UnhealthyState): Int {
      // Compare by severity first
      val severityComparison = other.Severity.compareTo(Severity)
      if (severityComparison != 0) {
        return severityComparison
      }

      // If severities are equal, connectivity impacting issues first
      val connectivityComparison =
          (other.ImpactsConnectivity ?: false).compareTo(ImpactsConnectivity ?: false)
      if (connectivityComparison != 0) {
        return connectivityComparison
      }

      // Otherwise, alphabetical by WarnableCode
      return WarnableCode.compareTo(other.WarnableCode)
    }
  }

  @Serializable
  enum class Severity : Comparable<Severity> {
    low,
    medium,
    high;

    @Composable
    fun listItemColors(): ListItemColors {
      val default = ListItemDefaults.colors()
      return when (this) {
        Severity.low ->
            ListItemColors(
                containerColor = MaterialTheme.colorScheme.surface,
                headlineColor = MaterialTheme.colorScheme.secondary,
                leadingIconColor = MaterialTheme.colorScheme.secondary,
                overlineColor = MaterialTheme.colorScheme.secondary.copy(alpha = 0.8f),
                supportingTextColor = MaterialTheme.colorScheme.secondary,
                trailingIconColor = MaterialTheme.colorScheme.secondary,
                disabledHeadlineColor = default.disabledHeadlineColor,
                disabledLeadingIconColor = default.disabledLeadingIconColor,
                disabledTrailingIconColor = default.disabledTrailingIconColor,
            )
        Severity.medium,
        Severity.high ->
            ListItemColors(
                containerColor = MaterialTheme.colorScheme.warning,
                headlineColor = MaterialTheme.colorScheme.onPrimary,
                leadingIconColor = MaterialTheme.colorScheme.onPrimary,
                overlineColor = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.8f),
                supportingTextColor = MaterialTheme.colorScheme.onPrimary,
                trailingIconColor = MaterialTheme.colorScheme.onPrimary,
                disabledHeadlineColor = default.disabledHeadlineColor,
                disabledLeadingIconColor = default.disabledLeadingIconColor,
                disabledTrailingIconColor = default.disabledTrailingIconColor,
            )
      }
    }
  }
}
