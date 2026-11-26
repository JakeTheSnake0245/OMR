// SPDX-License-Identifier: GPL-2.0-or-later

package com.tailscale.ipn.ui.view

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.openmanet.halow.HaLow
import com.openmanet.halow.HaLowProfiles
import com.openmanet.halow.MeshController
import com.openmanet.halow.MeshStatusText
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.util.Lists

/**
 * The Radio tab: who this node is, the saved networks (one tap switches to another), and the active network's settings at a
 * glance. Changing the settings is one tap away in the editor; everything here changes this phone only.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RadioTabView(onEdit: () -> Unit, onAdd: () -> Unit = onEdit) {
  val context = LocalContext.current
  val mesh by MeshController.state.collectAsState()
  val radio by HaLow.ui.collectAsState()
  val profiles by HaLowProfiles.profilesFlow.collectAsState()
  val activeId by HaLowProfiles.activeFlow.collectAsState()
  val active = profiles.firstOrNull { it.id == activeId }
  val running = mesh.phase != MeshController.Phase.STOPPED && mesh.phase != MeshController.Phase.FAILED
  val status = MeshStatusText.describe(context, mesh)
  var sharing by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }

  Scaffold(topBar = { Header(R.string.tab_radio) }) { inner ->
    LazyColumn(modifier = Modifier.padding(inner), contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 16.dp)) {
      item("node") {
        Lists.MutedHeader(stringResource(R.string.radio_this_node))
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surfaceContainer).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
          Text(mesh.selfName ?: stringResource(R.string.radio_no_name), style = MaterialTheme.typography.titleMedium)
          Text(
              listOfNotNull(mesh.address ?: stringResource(R.string.radio_no_address), mesh.channelText).joinToString(" · "),
              style = MaterialTheme.typography.bodySmall,
              fontFamily = FontFamily.Monospace,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Text(status.headline, style = MaterialTheme.typography.bodyMedium)
          radio.stats?.upSeconds?.takeIf { it > 0 }?.let {
            Text(
                stringResource(R.string.radio_up, upText(it)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }
      item("profiles") {
        Lists.MutedHeader(stringResource(R.string.radio_networks))
        if (profiles.isEmpty()) {
          SubtleText(stringResource(R.string.radio_no_networks))
        } else {
          FlowRow(
              Modifier.padding(horizontal = 16.dp),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            profiles.forEach { p ->
              FilterChip(
                  selected = p.id == activeId,
                  onClick = {
                    if (p.id != activeId) {
                      HaLowProfiles.activeId = p.id
                      MeshController.applyProfileChange() // restarts the mesh on the chosen network
                    }
                  },
                  label = { Text(p.name) },
              )
            }
          }
          SubtleText(stringResource(R.string.radio_switch_note))
        }
      }
      active?.let { p ->
        item("settings") {
          Lists.MutedHeader(p.name)
          SettingLine(R.string.radio_f_name, p.meshId)
          SettingLine(R.string.radio_f_password, "••••••••")
          SettingLine(R.string.radio_f_country, p.country.uppercase())
          val setting = p.txPowerDbm
          val actual = mesh.txDbm
          SettingLine(
              R.string.radio_f_power,
              when {
                setting == null -> stringResource(R.string.radio_power_max) + (actual?.let { " · $it dBm" } ?: "")
                actual != null && setting > actual -> stringResource(R.string.radio_power_capped, setting, actual)
                else -> "$setting dBm"
              },
          )
          SettingLine(R.string.radio_f_channel, "ch ${p.channel} · ${p.opBwMhz} MHz")
        }
      }
      item("actions") {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
          Button(onClick = if (active == null) onAdd else onEdit) { Text(stringResource(if (active == null) R.string.radio_add else R.string.radio_edit)) }
          if (active != null) OutlinedButton(onClick = onAdd) { Text(stringResource(R.string.radio_add)) }
          if (active != null) {
            OutlinedButton(onClick = { if (running) MeshController.stop() else MeshController.start() }) {
              Text(stringResource(if (running) R.string.halow_mesh_stop else R.string.halow_mesh_start))
            }
          }
        }
        val sharePassword = active?.let { HaLowProfiles.password(it.id) }
        if (active != null && sharePassword != null) {
          OutlinedButton(onClick = { sharing = true }, modifier = Modifier.padding(horizontal = 16.dp)) {
            Text(stringResource(R.string.share_button))
          }
          if (sharing) ShareNetworkDialog(active, sharePassword) { sharing = false }
        }
        SubtleText(stringResource(R.string.radio_scope_note))
      }
    }
  }
}

@Composable
private fun SettingLine(label: Int, value: String) {
  Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.SpaceBetween) {
    Text(stringResource(label), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(value, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
  }
}

/** "2 h 14 min", "37 min", "45 s". */
internal fun upText(seconds: Long): String =
    when {
      seconds >= 3600 -> "${seconds / 3600} h ${(seconds % 3600) / 60} min"
      seconds >= 60 -> "${seconds / 60} min"
      else -> "$seconds s"
    }
