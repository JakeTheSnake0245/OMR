// SPDX-License-Identifier: GPL-2.0-or-later

package com.tailscale.ipn.ui.view

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.openmanet.halow.HaLow
import com.openmanet.halow.HaLowProfiles
import com.openmanet.halow.MeshController
import com.openmanet.halow.TxPowerStore
import com.openmanet.halow.core.profile.Addressing
import com.openmanet.halow.core.profile.BatmanAlgorithm
import com.openmanet.halow.core.profile.DynamicPeering
import com.openmanet.halow.core.profile.ImportException
import com.openmanet.halow.core.profile.MeshProfile
import com.openmanet.halow.core.profile.ProfileJson
import com.openmanet.halow.core.profile.PowerGuard
import com.openmanet.halow.core.profile.TxPower
import com.openmanet.halow.core.s1g.S1gPlan
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.util.Lists

/**
 * Mesh profiles for the USB dongle: pick the active one, edit, import (JSON or a node's `uci show
 * wireless`), export, and join / leave the mesh. Everything the radio uses is derived from the
 * profile through the S1G channel plan, so the editor only offers choices that exist for the
 * selected country and shows what they work out to.
 */
@Composable
fun HaLowRadioView(onBack: () -> Unit) {
  val context = LocalContext.current
  val profiles by HaLowProfiles.profilesFlow.collectAsState()
  val activeId by HaLowProfiles.activeFlow.collectAsState()
  val mesh by MeshController.state.collectAsState()

  var editing by remember { mutableStateOf<MeshProfile?>(null) }
  var editingIsNew by remember { mutableStateOf(false) }
  var showImport by remember { mutableStateOf(false) }
  var exporting by remember { mutableStateOf<MeshProfile?>(null) }
  var message by remember { mutableStateOf<String?>(null) }
  var startError by remember { mutableStateOf<String?>(null) }

  // First run: nothing to list yet, so open the editor straight away with a blank network.
  LaunchedEffect(Unit) {
    if (HaLowProfiles.profilesFlow.value.isEmpty()) {
      editing = newProfileTemplate()
      editingIsNew = true
    }
  }

  val edited = editing
  if (edited != null) {
    ProfileEditor(
        initial = edited,
        isNew = editingIsNew,
        onDone = { saved ->
          editing = null
          saved?.let { message = context.getString(R.string.halow_profile_saved, it.name) }
        },
    )
    return
  }

  Scaffold(topBar = { Header(R.string.halow_radio_title, onBack = onBack) }) { innerPadding ->
    LazyColumn(modifier = Modifier.padding(innerPadding)) {
      item("note") { SubtleText(stringResource(R.string.halow_profiles_note)) }

      item("mesh") {
        Lists.MutedHeader(stringResource(R.string.halow_mesh_header))
        val running =
            mesh.phase != MeshController.Phase.STOPPED && mesh.phase != MeshController.Phase.FAILED
        // What is and is not connected, in plain words (the radio's own terms are for debug builds, below)
        val status = com.openmanet.halow.MeshStatusText.describe(context, mesh)
        StatusRow(status.headline, "", meshKindColor(mesh.kind))
        status.detail?.let { SubtleText(it) }
        if (com.tailscale.ipn.BuildConfig.DEBUG) {
          SubtleText(
              buildString {
                append(mesh.phase.name.lowercase())
                mesh.profile?.let { append(" · $it") }
                mesh.detail?.let { append(" · $it") }
                if (mesh.peers.isNotEmpty()) append("\npeers: ${mesh.peers.joinToString()}")
                mesh.stats?.let { append("\n$it") }
              }
          )
        }
        startError?.let { ErrorText(it) }
        ButtonRow {
          if (running) {
            OutlinedButton(onClick = { MeshController.stop() }) {
              Text(stringResource(R.string.halow_mesh_stop))
            }
          } else {
            Button(
                onClick = { startError = MeshController.start() },
                enabled = activeId != null,
            ) {
              Text(stringResource(R.string.halow_mesh_start))
            }
          }
        }
        Lists.SectionDivider()
      }

      item("header") { Lists.MutedHeader(stringResource(R.string.halow_profiles_header)) }
      if (profiles.isEmpty())
          item("none") { SubtleText(stringResource(R.string.halow_profiles_none)) }
      items(profiles, key = { it.id }) { p ->
        ProfileRow(
            profile = p,
            active = p.id == activeId,
            onUse = { HaLowProfiles.activeId = p.id },
            onEdit = {
              editing = p
              editingIsNew = false
            },
            onExport = { exporting = p },
            onDelete = { HaLowProfiles.delete(p.id) },
        )
      }
      message?.let { m -> item("msg") { SubtleText(m) } }
      item("actions") {
        ButtonRow {
          Button(
              onClick = {
                editing = newProfileTemplate()
                editingIsNew = true
              }
          ) {
            Text(stringResource(R.string.halow_profile_new))
          }
          OutlinedButton(onClick = { showImport = true }) {
            Text(stringResource(R.string.halow_profile_import))
          }
        }
      }
      item("calibration") { CalibrationSection() }
    }
  }

  if (showImport) {
    ImportDialog(
        onDismiss = { showImport = false },
        onImported = { text ->
          showImport = false
          message = text
        },
    )
  }
  exporting?.let { ExportDialog(it, onDismiss = { exporting = null }) }
}

/**
 * The radio's calibration file: which one is in use, what it allows, and how to load a vendor's file made for
 * this exact board (checked first, with a before and after) or go back to the bundled one. The file is what fixes the
 * most power the board may transmit; see HaLow.calibration.
 */
@Composable
private fun CalibrationSection() {
  val context = LocalContext.current
  val radio by HaLow.ui.collectAsState()
  var refresh by remember { mutableStateOf(0) }
  val cal = remember(radio.boot, refresh) { HaLow.calibration() }
  var preview by remember { mutableStateOf<HaLow.CalibrationPreview?>(null) }
  var error by remember { mutableStateOf<String?>(null) }
  var saved by remember { mutableStateOf(false) }
  val picker =
      rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
          HaLow.previewCalibration(context, uri)
              .fold(
                  onSuccess = {
                    preview = it
                    error = null
                  },
                  onFailure = { error = it.message },
              )
        }
      }

  Lists.SectionDivider()
  Lists.MutedHeader(stringResource(R.string.halow_cal_header))
  if (cal == null) {
    SubtleText(stringResource(R.string.halow_cal_unknown))
  } else {
    SubtleText(
        stringResource(
            R.string.halow_cal_current,
            cal.name,
            cal.maxTxDbm?.let { "%.2f".format(it) } ?: "?",
            stringResource(
                if (cal.custom) R.string.halow_cal_custom else R.string.halow_cal_bundled
            ),
        )
    )
  }
  SubtleText(stringResource(R.string.halow_cal_help))
  error?.let { ErrorText(it) }
  ButtonRow {
    OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = cal != null) {
      Text(stringResource(R.string.halow_cal_use))
    }
    if (cal?.custom == true) {
      OutlinedButton(
          onClick = {
            val e = HaLow.restoreBundledCalibration()
            error = e
            if (e == null) {
              saved = true
              refresh++
            }
          }
      ) {
        Text(stringResource(R.string.halow_cal_restore))
      }
    }
  }
  if (saved) {
    SubtleText(stringResource(R.string.halow_cal_saved))
    ButtonRow {
      Button(
          onClick = {
            saved = false
            MeshController.stop()
            HaLow.bootNow()
          }
      ) {
        Text(stringResource(R.string.halow_cal_restart))
      }
    }
  }
  preview?.let { p ->
    AlertDialog(
        onDismissRequest = { preview = null },
        title = { Text(stringResource(R.string.halow_cal_confirm_title)) },
        text = {
          Text(
              stringResource(
                  R.string.halow_cal_confirm_body,
                  p.fileName,
                  "%.2f".format(p.maxTxDbm),
                  p.maxTx4MhzDbm?.let { "%.2f".format(it) } ?: "?",
                  p.currentMaxTxDbm?.let { "%.2f dBm".format(it) } ?: "?",
              )
          )
        },
        confirmButton = {
          TextButton(
              onClick = {
                val e = HaLow.applyCalibration(p)
                error = e
                preview = null
                if (e == null) {
                  saved = true
                  refresh++
                }
              }
          ) {
            Text(stringResource(R.string.halow_cal_confirm_yes))
          }
        },
        dismissButton = {
          TextButton(onClick = { preview = null }) { Text(stringResource(R.string.cancel)) }
        },
    )
  }
}

/**
 * A blank profile with the first valid channel for the default country; no network's values are
 * assumed.
 */
private fun newProfileTemplate(): MeshProfile {
  val country = "US"
  val bw = S1gPlan.widths(country).first { it >= 2 }
  return MeshProfile(
      name = "",
      meshId = "",
      country = country,
      channel = S1gPlan.channels(country, bw).first(),
      opBwMhz = bw,
      primBwMhz = 1,
      prim1MhzIdx = 0,
  )
}

@Composable
private fun ProfileRow(
    profile: MeshProfile,
    active: Boolean,
    onUse: () -> Unit,
    onEdit: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
  val summary = runCatching {
    val c = profile.resolve().channel
    "${profile.meshId} · ${c.country} ch${c.channel} · ${c.opBwMhz} MHz · ${c.freqKhz / 1000.0} MHz"
  }
      .getOrDefault(profile.meshId)
  Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
      Text(profile.name, style = MaterialTheme.typography.titleMedium)
      if (active) {
        Text(
            stringResource(R.string.halow_profile_active_tag),
            color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.labelLarge,
        )
      }
    }
    Text(
        summary,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(top = 4.dp),
    ) {
      if (!active)
          OutlinedButton(onClick = onUse) { Text(stringResource(R.string.halow_profile_use)) }
      OutlinedButton(onClick = onEdit) { Text(stringResource(R.string.halow_profile_edit)) }
      OutlinedButton(onClick = onExport) { Text(stringResource(R.string.halow_profile_export)) }
      TextButton(onClick = onDelete) { Text(stringResource(R.string.halow_profile_delete)) }
    }
  }
}

@Composable
private fun ImportDialog(onDismiss: () -> Unit, onImported: (String) -> Unit) {
  val context = LocalContext.current
  var text by remember { mutableStateOf("") }
  var error by remember { mutableStateOf<String?>(null) }
  AlertDialog(
      onDismissRequest = onDismiss,
      title = { Text(stringResource(R.string.halow_import_title)) },
      text = {
        Column {
          Text(
              stringResource(R.string.halow_import_hint),
              style = MaterialTheme.typography.bodySmall,
          )
          OutlinedTextField(
              value = text,
              onValueChange = {
                text = it
                error = null
              },
              minLines = 6,
              maxLines = 12,
              modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
          )
          error?.let { ErrorText(it) }
        }
      },
      confirmButton = {
        TextButton(
            enabled = text.isNotBlank(),
            onClick = {
              try {
                val r = HaLowProfiles.importText(text)
                val note = buildString {
                  append(context.getString(R.string.halow_import_done, r.profile.name))
                  if (!r.passwordImported)
                      append(". ").append(context.getString(R.string.halow_import_no_password))
                  r.warnings.forEach { append("\n").append(it) }
                }
                onImported(note)
              } catch (e: ImportException) {
                error = e.message
              } catch (e: MeshProfile.Invalid) {
                error = e.message
              }
            },
        ) {
          Text(stringResource(R.string.halow_import_action))
        }
      },
      dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
  )
}

@Composable
private fun ExportDialog(profile: MeshProfile, onDismiss: () -> Unit) {
  val context = LocalContext.current
  var includePassword by remember { mutableStateOf(false) }
  val hasPassword = remember { HaLowProfiles.password(profile.id) != null }
  val json =
      ProfileJson.export(profile, if (includePassword) HaLowProfiles.password(profile.id) else null)
  AlertDialog(
      onDismissRequest = onDismiss,
      title = { Text(stringResource(R.string.halow_export_title)) },
      text = {
        Column {
          if (hasPassword) {
            Setting.Switch(
                R.string.halow_export_include_pw,
                isOn = includePassword,
                onToggle = { includePassword = it },
            )
          }
          Text(
              json,
              style = MaterialTheme.typography.bodySmall,
              modifier = Modifier.padding(top = 8.dp),
          )
        }
      },
      confirmButton = {
        TextButton(
            onClick = {
              val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
              val clip = ClipData.newPlainText("mesh profile", json)
              if (includePassword && Build.VERSION.SDK_INT >= 33) {
                clip.description.extras =
                    PersistableBundle().apply {
                      putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                    }
              }
              cm.setPrimaryClip(clip)
              onDismiss()
            }
        ) {
          Text(stringResource(R.string.halow_export_copy))
        }
      },
      dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
  )
}

@Composable
private fun ProfileEditor(initial: MeshProfile, isNew: Boolean, onDone: (MeshProfile?) -> Unit) {
  var name by remember { mutableStateOf(initial.name) }
  var meshId by remember { mutableStateOf(initial.meshId) }
  var password by remember { mutableStateOf("") }
  var country by remember { mutableStateOf(initial.country) }
  var bw by remember { mutableStateOf(initial.opBwMhz) }
  var channel by remember { mutableStateOf(initial.channel) }
  var primBw by remember { mutableStateOf(initial.primBwMhz) }
  var primIdx by remember { mutableStateOf(initial.prim1MhzIdx) }
  var beacon by remember { mutableStateOf(initial.beaconIntervalTu.toString()) }
  var rssi by remember { mutableStateOf(initial.meshRssiThreshold.toString()) }
  var maxLinks by remember { mutableStateOf(initial.maxPeerLinks.toString()) }
  var tx by remember { mutableStateOf(initial.txPowerDbm?.toString() ?: "") }
  var forwarding by remember { mutableStateOf(initial.forwarding) }
  var mbca by remember { mutableStateOf(initial.mbca.config) }
  var dyn by remember { mutableStateOf(initial.dynamicPeering.enabled) }
  var dynMargin by remember { mutableStateOf(initial.dynamicPeering.rssiMargin.toString()) }
  var algo by remember { mutableStateOf(initial.batmanAlgorithm) }
  var pwe by remember { mutableStateOf(initial.saePwe) }
  val staticInit = initial.addressing as? Addressing.Static
  var useStatic by remember { mutableStateOf(staticInit != null) }
  var ip by remember { mutableStateOf(staticInit?.address ?: "") }
  var prefix by remember { mutableStateOf(staticInit?.prefixLength?.toString() ?: "16") }
  var gateway by remember { mutableStateOf(staticInit?.gateway ?: "") }
  var channelMenu by remember { mutableStateOf(false) }
  var countryMenu by remember { mutableStateOf(false) }
  var txMenu by remember { mutableStateOf(false) }
  var showErrors by remember { mutableStateOf(false) }
  var showAdvanced by remember { mutableStateOf(false) }

  fun build() =
      initial.copy(
          name = name.trim(),
          meshId = meshId,
          country = country,
          channel = channel,
          opBwMhz = bw,
          primBwMhz = primBw,
          prim1MhzIdx = primIdx,
          beaconIntervalTu = beacon.toIntOrNull() ?: 0,
          meshRssiThreshold = rssi.toIntOrNull() ?: 1,
          maxPeerLinks = maxLinks.toIntOrNull() ?: 0,
          txPowerDbm =
              tx.trim().takeIf { it.isNotEmpty() }?.toIntOrNull() ?: if (tx.isBlank()) null else -1,
          forwarding = forwarding,
          mbca = initial.mbca.copy(config = mbca),
          dynamicPeering =
              DynamicPeering(
                  dyn,
                  dynMargin.toIntOrNull() ?: 0,
                  initial.dynamicPeering.blacklistTimeoutS,
              ),
          batmanAlgorithm = algo,
          saePwe = pwe,
          addressing =
              if (useStatic)
                  Addressing.Static(
                      ip.trim(),
                      prefix.toIntOrNull() ?: 0,
                      gateway.trim().ifEmpty { null },
                  )
              else Addressing.Dhcp,
      )

  val profile = build()
  val problems =
      profile.validate() +
          if (isNew && password.isEmpty()) listOf("enter the SAE password") else emptyList()
  val widths = S1gPlan.widths(country)
  val channels = S1gPlan.channels(country, bw)
  val hadPassword = remember { !isNew && HaLowProfiles.password(initial.id) != null }

  Scaffold(topBar = { Header(R.string.halow_radio_title, onBack = { onDone(null) }) }) {
      innerPadding ->
    LazyColumn(modifier = Modifier.padding(innerPadding)) {
      item("name") {
        FieldRow {
          OutlinedTextField(
              name,
              { name = it },
              label = { Text(stringResource(R.string.halow_profile_name)) },
              singleLine = true,
              modifier = Modifier.weight(1f),
          )
        }
        FieldRow {
          OutlinedTextField(
              meshId,
              { meshId = it },
              label = { Text(stringResource(R.string.halow_radio_mesh_id)) },
              singleLine = true,
              modifier = Modifier.weight(1f),
          )
        }
        FieldRow {
          OutlinedTextField(
              value = password,
              onValueChange = { password = it },
              label = { Text(stringResource(R.string.halow_radio_sae_key)) },
              singleLine = true,
              visualTransformation = PasswordVisualTransformation(),
              keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
              modifier = Modifier.weight(1f),
          )
        }
        SubtleText(
            stringResource(
                if (hadPassword) R.string.halow_profile_key_help_keep
                else R.string.halow_profile_key_help_new
            )
        )
      }

      item("band") {
        Lists.SectionDivider()
        Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
          OutlinedButton(onClick = { countryMenu = true }) {
            Text("${stringResource(R.string.halow_radio_country)}: $country")
          }
          DropdownMenu(expanded = countryMenu, onDismissRequest = { countryMenu = false }) {
            S1gPlan.countries.forEach { cc ->
              DropdownMenuItem(
                  text = { Text(cc) },
                  onClick = {
                    val oldCountry = country
                    val oldBw = bw
                    country = cc
                    countryMenu = false
                    // keep the bandwidth if the new country has it, and the frequency (or the
                    // nearest one that exists there), not the first channel of the list
                    if (bw !in S1gPlan.widths(cc)) bw = S1gPlan.widths(cc).first()
                    channel = nearestChannel(oldCountry, oldBw, channel, cc, bw)
                  },
              )
            }
          }
        }
        Lists.MutedHeader(stringResource(R.string.halow_profile_bandwidth))
        ChipRow {
          widths.forEach { w ->
            FilterChip(
                selected = bw == w,
                onClick = {
                  val oldBw = bw
                  bw = w
                  // stay on the same frequency (or the nearest channel to it) at the new width
                  channel = nearestChannel(country, oldBw, channel, country, w)
                  if (primBw > w) primBw = w
                  if (primIdx >= w) primIdx = 0
                },
                label = { Text("$w MHz") },
            )
          }
        }
        Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
          OutlinedButton(onClick = { channelMenu = true }, enabled = channels.isNotEmpty()) {
            Text(
                if (channel in channels) {
                  val mhz =
                      S1gPlan.classFor(country, bw, channel)?.centreKhz(channel)?.let { it / 1000.0 }
                  "${stringResource(R.string.halow_profile_channel)} $channel" +
                      (mhz?.let { " · $it MHz" } ?: "")
                } else stringResource(R.string.halow_radio_pick_channel)
            )
          }
          DropdownMenu(expanded = channelMenu, onDismissRequest = { channelMenu = false }) {
            channels.forEach { c ->
              val mhz = S1gPlan.classFor(country, bw, c)?.centreKhz(c)?.let { it / 1000.0 }
              DropdownMenuItem(
                  text = { Text("$c  (${mhz ?: "?"} MHz)") },
                  onClick = {
                    channel = c
                    channelMenu = false
                  },
              )
            }
          }
        }
        // Transmit power is one of the four things the radio is set by (channel, bandwidth, power,
        // network), so it is here with them rather than under "Advanced". A list, not a number to type:
        // the dongle cannot transmit more than its limit, and a high level on a weak USB supply drops
        // it off the bus (see TxPower).
        val txLimit =
            TxPower.limitDbm(country, bw, remember(country, bw) { TxPowerStore.learned(country, bw) })
        val txSetting = tx.trim().toIntOrNull()
        val txLevel = TxPower.levelOf(txSetting, txLimit)
        Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
          OutlinedButton(onClick = { txMenu = true }) {
            Text(
                stringResource(
                    R.string.halow_tx_button,
                    "${txTierName(txLevel.tier)} · ${txLevel.dbm} dBm",
                )
            )
          }
          DropdownMenu(expanded = txMenu, onDismissRequest = { txMenu = false }) {
            (listOf(TxPower.maximum(txLimit)) + TxPower.levels(txLimit)).forEach { lv ->
              DropdownMenuItem(
                  text = {
                    Column {
                      Text(
                          stringResource(
                              R.string.halow_tx_item,
                              txTierName(lv.tier),
                              lv.dbm,
                              lv.milliwatts,
                          )
                      )
                      Text(
                          txTierHint(lv.tier),
                          style = MaterialTheme.typography.bodySmall,
                          color = MaterialTheme.colorScheme.secondary,
                      )
                    }
                  },
                  onClick = {
                    tx = if (lv.tier == TxPower.Tier.MAX) "" else lv.dbm.toString()
                    txMenu = false
                  },
              )
            }
          }
        }
        if (TxPower.isAboveLimit(txSetting, txLimit)) {
          SubtleText(stringResource(R.string.halow_tx_above, txSetting ?: 0, txLimit))
        }
        SubtleText(
            stringResource(R.string.halow_profile_tx_help, txLimit, TxPower.mw(txLimit))
        )
        // The app lowers the power by itself when the radio hangs (PowerGuard): say so, and let it be lifted again.
        var heldAt by remember(bw) { mutableStateOf(TxPowerStore.cap(bw)) }
        heldAt?.let { cap ->
          if (PowerGuard.isHolding(txSetting, txLimit, cap)) {
            SubtleText(stringResource(R.string.halow_tx_held, cap))
            TextButton(
                onClick = {
                  TxPowerStore.clearCap(bw)
                  heldAt = null
                }
            ) {
              Text(stringResource(R.string.halow_tx_held_reset))
            }
          }
        }
        Lists.MutedHeader(stringResource(R.string.halow_profile_primary_width))
        ChipRow {
          listOf(1, 2)
              .filter { it <= bw }
              .forEach { w ->
                FilterChip(
                    selected = primBw == w,
                    onClick = { primBw = w },
                    label = { Text("$w MHz") },
                )
              }
        }
        Lists.MutedHeader(stringResource(R.string.halow_profile_primary_index))
        ChipRow {
          (0 until bw).forEach { i ->
            FilterChip(selected = primIdx == i, onClick = { primIdx = i }, label = { Text("$i") })
          }
        }
        runCatching { profile.resolve().channel }
            .getOrNull()
            ?.let { c ->
              SubtleText(
                  stringResource(
                      R.string.halow_profile_derived,
                      c.opClass,
                      c.globalOpClass,
                      "${c.freqKhz / 1000.0}",
                      c.primaryChannel,
                      c.primaryGlobalOpClass,
                      c.fcBssBwBits,
                  )
              )
            }
      }

      item("advanced") {
        Lists.SectionDivider()
        TextButton(
            onClick = { showAdvanced = !showAdvanced },
            modifier = Modifier.padding(horizontal = 8.dp),
        ) {
          Text(stringResource(R.string.halow_profile_advanced) + if (showAdvanced) " ▾" else " ▸")
        }
      }
      if (showAdvanced) {
        item("tuning") {
          FieldRow {
            NumberField(stringResource(R.string.halow_radio_beacon), beacon, Modifier.weight(1f)) {
              beacon = it
            }
            NumberField(
                stringResource(R.string.halow_profile_max_links),
                maxLinks,
                Modifier.weight(1f),
            ) {
              maxLinks = it
            }
          }
          FieldRow {
            NumberField(
                stringResource(R.string.halow_radio_rssi),
                rssi,
                Modifier.weight(1f),
                negative = true,
            ) {
              rssi = it
            }
          }
          Setting.Switch(
              R.string.halow_radio_forwarding,
              subtitle = stringResource(R.string.halow_radio_forwarding_subtitle),
              isOn = forwarding,
              onToggle = { forwarding = it },
          )
          Lists.MutedHeader(stringResource(R.string.halow_profile_mbca))
          ChipRow {
            // TBTT selection (bit 0) is mandatory: the radio firmware cannot beacon a mesh without
            // it
            listOf(1, 3).forEach { m ->
              FilterChip(selected = mbca == m, onClick = { mbca = m }, label = { Text("$m") })
            }
          }
          Setting.Switch(R.string.halow_profile_dyn_peering, isOn = dyn, onToggle = { dyn = it })
          if (dyn) {
            FieldRow {
              NumberField(
                  stringResource(R.string.halow_profile_dyn_margin),
                  dynMargin,
                  Modifier.weight(1f),
              ) {
                dynMargin = it
              }
            }
          }
          Lists.MutedHeader(stringResource(R.string.halow_profile_algo))
          ChipRow {
            BatmanAlgorithm.entries.forEach { a ->
              FilterChip(
                  selected = algo == a,
                  onClick = { algo = a },
                  label = { Text(a.name.replace('_', '-')) },
              )
            }
          }
          Lists.MutedHeader(stringResource(R.string.halow_profile_pwe))
          ChipRow {
            (0..2).forEach { v ->
              FilterChip(selected = pwe == v, onClick = { pwe = v }, label = { Text("$v") })
            }
          }
          Setting.Switch(
              R.string.halow_profile_static,
              subtitle = stringResource(R.string.halow_profile_static_subtitle),
              isOn = useStatic,
              onToggle = { useStatic = it },
          )
          if (useStatic) {
            FieldRow {
              OutlinedTextField(
                  ip,
                  { ip = it },
                  label = { Text(stringResource(R.string.halow_profile_ip)) },
                  singleLine = true,
                  modifier = Modifier.weight(1f),
              )
            }
            FieldRow {
              NumberField(
                  stringResource(R.string.halow_profile_prefix),
                  prefix,
                  Modifier.weight(1f),
              ) {
                prefix = it
              }
              OutlinedTextField(
                  gateway,
                  { gateway = it },
                  label = { Text(stringResource(R.string.halow_profile_gateway)) },
                  singleLine = true,
                  modifier = Modifier.weight(2f),
              )
            }
          }
        }
      }

      item("actions") {
        Lists.SectionDivider()
        if (showErrors) problems.forEach { ErrorText(it) }
        ButtonRow {
          Button(
              onClick = {
                if (problems.isNotEmpty()) {
                  showErrors = true
                } else {
                  val p = build()
                  HaLowProfiles.save(p)
                  if (password.isNotEmpty()) HaLowProfiles.setPassword(p.id, password)
                  // The first network entered becomes the active one: a person who has just typed
                  // their network name and password wants the radio to join it.
                  if (HaLowProfiles.activeId == null) HaLowProfiles.activeId = p.id
                  if (HaLowProfiles.activeId == p.id) {
                    HaLowProfiles.activeId = p.id // re-apply the country
                    // Frequency, bandwidth, power, name and password take effect now, not at the
                    // next start: a running mesh is restarted with them.
                    MeshController.applyProfileChange()
                  }
                  onDone(p)
                }
              }
          ) {
            Text(stringResource(R.string.save))
          }
          OutlinedButton(onClick = { onDone(null) }) { Text(stringResource(R.string.cancel)) }
        }
      }
    }
  }
}

/**
 * The channel to use after the bandwidth or country changed: the one whose centre frequency is
 * nearest the old one, so a 925.0 MHz network stays at 925 MHz when the width is switched and back
 * (falling back to the first channel only when the old frequency cannot be worked out).
 */
private fun nearestChannel(
    oldCountry: String,
    oldBw: Int,
    oldChannel: Int,
    newCountry: String,
    newBw: Int,
): Int {
  val candidates = S1gPlan.channels(newCountry, newBw)
  val oldKhz =
      S1gPlan.classFor(oldCountry, oldBw, oldChannel)?.centreKhz(oldChannel)?.toLong()
          ?: return candidates.firstOrNull() ?: oldChannel
  return candidates.minByOrNull { c ->
    val khz = S1gPlan.classFor(newCountry, newBw, c)?.centreKhz(c)?.toLong() ?: Long.MAX_VALUE / 2
    kotlin.math.abs(khz - oldKhz)
  } ?: oldChannel
}

@Composable
private fun txTierName(t: TxPower.Tier): String =
    stringResource(
        when (t) {
          TxPower.Tier.MAX -> R.string.halow_tx_tier_max
          TxPower.Tier.STRONG -> R.string.halow_tx_tier_strong
          TxPower.Tier.BALANCED -> R.string.halow_tx_tier_balanced
          TxPower.Tier.EFFICIENT -> R.string.halow_tx_tier_efficient
          TxPower.Tier.SHORT -> R.string.halow_tx_tier_short
          TxPower.Tier.LOWEST -> R.string.halow_tx_tier_lowest
        }
    )

@Composable
private fun txTierHint(t: TxPower.Tier): String =
    stringResource(
        when (t) {
          TxPower.Tier.MAX -> R.string.halow_tx_hint_max
          TxPower.Tier.STRONG -> R.string.halow_tx_hint_strong
          TxPower.Tier.BALANCED -> R.string.halow_tx_hint_balanced
          TxPower.Tier.EFFICIENT -> R.string.halow_tx_hint_efficient
          TxPower.Tier.SHORT -> R.string.halow_tx_hint_short
          TxPower.Tier.LOWEST -> R.string.halow_tx_hint_lowest
        }
    )

@Composable
private fun ChipRow(content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
  Row(
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
  ) {
    content()
  }
}

@Composable
private fun NumberField(
    label: String,
    value: String,
    modifier: Modifier,
    negative: Boolean = false,
    onChange: (String) -> Unit,
) {
  OutlinedTextField(
      value = value,
      onValueChange = { v ->
        onChange(v.filter { it.isDigit() || (negative && it == '-') }.take(6))
      },
      label = { Text(label) },
      singleLine = true,
      keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
      modifier = modifier.fillMaxWidth().padding(end = 8.dp),
  )
}
