// SPDX-License-Identifier: GPL-2.0-or-later

package com.tailscale.ipn.ui.view

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.openmanet.halow.HaLow
import com.openmanet.halow.HaLowProfiles
import com.openmanet.halow.MeshController
import com.openmanet.halow.MeshStatusText
import com.openmanet.halow.core.mesh.MeshLinkStatus
import com.openmanet.halow.core.profile.NetworkShare
import com.tailscale.ipn.R

/**
 * Joining a mesh in four steps, ending on the live status: plug in the dongle, choose the network, watch it connect, then
 * share it and finish. The radio's details come from a preset (the OpenMANET US channel), and the full editor stays one tap
 * away for anything else.
 */
@Composable
fun SetupView(onDone: () -> Unit, onCustom: () -> Unit, onBack: () -> Unit) {
  var step by rememberSaveable { mutableIntStateOf(0) }
  var meshName by rememberSaveable { mutableStateOf(NetworkShare.usPreset().meshId) }
  var password by rememberSaveable { mutableStateOf("") }
  var problem by rememberSaveable { mutableStateOf<String?>(null) }
  var sharing by rememberSaveable { mutableStateOf(false) }
  val mesh by MeshController.state.collectAsState()
  val radio by HaLow.ui.collectAsState()
  val context = LocalContext.current

  Scaffold(topBar = { Header(R.string.setup_title, onBack = if (step == 0) onBack else ({ step = step - 1 })) }) { inner ->
    Column(
        Modifier.padding(inner).verticalScroll(rememberScrollState()).padding(16.dp).fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(stringResource(R.string.setup_step, step + 1, 4), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
      when (step) {
        0 -> {
          Text(stringResource(R.string.setup_s1_title), style = MaterialTheme.typography.titleLarge)
          val found = radio.phase == HaLow.Phase.RUNNING || radio.phase == HaLow.Phase.READY
          Card {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
              Box(Modifier.size(12.dp).background(if (found) statusGreen else statusAmber, CircleShape))
              Text(if (found) stringResource(R.string.setup_s1_found) else stringResource(R.string.setup_s1_missing), style = MaterialTheme.typography.titleMedium)
            }
            Text(radio.boot?.chip?.substringBefore(" (") ?: radio.headline, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
          }
          Text(stringResource(R.string.setup_s1_tip))
          Button(onClick = { step = 1 }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.setup_next)) }
        }
        1 -> {
          Text(stringResource(R.string.setup_s2_title), style = MaterialTheme.typography.titleLarge)
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = true, onClick = {}, label = { Text(stringResource(R.string.setup_s2_preset)) })
            FilterChip(selected = false, onClick = onCustom, label = { Text(stringResource(R.string.setup_s2_custom)) })
          }
          Text(stringResource(R.string.setup_s2_preset_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
          OutlinedTextField(
              value = meshName, onValueChange = { meshName = it; problem = null },
              label = { Text(stringResource(R.string.radio_f_name)) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
          )
          OutlinedTextField(
              value = password, onValueChange = { password = it; problem = null },
              label = { Text(stringResource(R.string.radio_f_password)) }, singleLine = true,
              visualTransformation = PasswordVisualTransformation(),
              keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
              supportingText = { Text(stringResource(R.string.setup_s2_pw_hint)) },
              modifier = Modifier.fillMaxWidth(),
          )
          problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
          Text(stringResource(R.string.setup_s2_qr), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
          Button(
              onClick = {
                problem = joinNetwork(context, meshName.trim(), password)
                if (problem == null) step = 2
              },
              modifier = Modifier.fillMaxWidth(),
          ) { Text(stringResource(R.string.setup_s2_join)) }
        }
        2 -> {
          Text(stringResource(R.string.setup_s3_title), style = MaterialTheme.typography.titleLarge)
          val text = MeshStatusText.describe(context, mesh)
          Card {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
              Box(Modifier.size(12.dp).background(meshKindColor(mesh.kind), CircleShape))
              Text(text.headline, style = MaterialTheme.typography.titleMedium)
            }
            text.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            mesh.address?.let { Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
          }
          val connected = MeshLinkStatus.isConnected(mesh.kind)
          Button(onClick = { step = 3 }, enabled = connected, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.setup_next)) }
          if (!connected) {
            OutlinedButton(onClick = { step = 3 }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.setup_s3_anyway)) }
            Text(stringResource(R.string.setup_s3_wait), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
          }
        }
        else -> {
          Text(stringResource(R.string.setup_s4_title), style = MaterialTheme.typography.titleLarge)
          Text(stringResource(R.string.setup_s4_body))
          val active = HaLowProfiles.profiles().firstOrNull { it.id == HaLowProfiles.activeId }
          val pw = active?.let { HaLowProfiles.password(it.id) }
          if (active != null && pw != null) {
            OutlinedButton(onClick = { sharing = true }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.share_button)) }
            if (sharing) ShareNetworkDialog(active, pw) { sharing = false }
          }
          Button(onClick = onDone, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.setup_done)) }
        }
      }
    }
  }
}

@Composable
private fun Card(content: @Composable () -> Unit) {
  Column(
      Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainer).padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    content()
  }
}

/**
 * Saves the US preset under the name and password given, makes it the active network and starts (or restarts) the mesh on it.
 * Returns what is wrong, in words, or null when it worked.
 */
private fun joinNetwork(context: android.content.Context, meshName: String, password: String): String? {
  if (meshName.isBlank()) return context.getString(R.string.setup_err_name)
  if (password.length !in 8..63) return context.getString(R.string.setup_err_password)
  val wanted = NetworkShare.usPreset().copy(name = meshName, meshId = meshName)
  val problems = wanted.validate()
  if (problems.isNotEmpty()) return problems.first()
  return try {
    val existing = HaLowProfiles.profiles().firstOrNull { it.meshId == wanted.meshId && it.channel == wanted.channel && it.opBwMhz == wanted.opBwMhz }
    val p = existing ?: wanted
    if (existing == null) HaLowProfiles.save(p)
    HaLowProfiles.setPassword(p.id, password)
    HaLowProfiles.activeId = p.id
    val running = MeshController.state.value.phase.let { it != MeshController.Phase.STOPPED && it != MeshController.Phase.FAILED }
    if (running) {
      MeshController.applyProfileChange()
      null
    } else {
      MeshController.start()?.takeIf { !it.contains("already running") }
    }
  } catch (e: Exception) {
    e.message ?: context.getString(R.string.setup_err_save)
  }
}
