// SPDX-License-Identifier: GPL-2.0-or-later

package com.tailscale.ipn.ui.view

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openmanet.halow.HaLow
import com.openmanet.halow.HaLowLog
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.theme.listItem
import com.tailscale.ipn.ui.util.Lists

internal fun haLowColor(p: HaLow.Phase): Color =
    when (p) {
      HaLow.Phase.RUNNING -> statusGreen
      HaLow.Phase.READY,
      HaLow.Phase.BOOTING,
      HaLow.Phase.PROBING,
      HaLow.Phase.PERMISSION -> statusAmber
      HaLow.Phase.FAILED -> statusRed
      HaLow.Phase.NO_DEVICE -> statusGrey
    }

/**
 * OpenMANET_Route's HaLow page: the userspace driver for LongWave-style (Morse Micro MM81xx) USB
 * dongles. Status, boot, firmware/BCF, live stability counters and the log — plus the entry points
 * to the radio settings and the node web GUI viewer.
 */
@Composable
fun HaLowView(onBack: () -> Unit, onRadioSettings: () -> Unit, onNodeGui: () -> Unit) {
  val context = LocalContext.current
  val ui by HaLow.ui.collectAsState()
  val log by HaLowLog.tail.collectAsState()
  var chooser by remember { mutableStateOf<HaLow.Kind?>(null) }
  var showLicence by remember { mutableStateOf(false) }
  var importKind by remember { mutableStateOf(HaLow.Kind.FIRMWARE) }
  val importer =
      rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) HaLow.importFile(context, uri, importKind)
      }

  Scaffold(topBar = { Header(R.string.halow_title, onBack = onBack) }) { innerPadding ->
    LazyColumn(modifier = Modifier.padding(innerPadding)) {
      item("status") {
        Lists.MutedHeader(stringResource(R.string.halow_status_header))
        StatusRow(stringResource(R.string.halow_dongle), ui.headline, haLowColor(ui.phase))
        ui.detail?.let { SubtleText(it) }
        val ids = listOfNotNull(ui.usbIds, ui.chip).joinToString("  ·  ")
        // The developer tools (probe, USB scan, boot report, counters, hex trace and the log) are
        // for debug builds; the production app shows status and a restart button.
        if (com.tailscale.ipn.BuildConfig.DEBUG && ids.isNotEmpty()) MonoText(ids)
        ButtonRow {
          if (com.tailscale.ipn.BuildConfig.DEBUG) {
            Button(onClick = { HaLow.probeNow() }) { Text(stringResource(R.string.halow_probe)) }
          }
          OutlinedButton(
              onClick = { HaLow.bootNow() },
              enabled =
                  ui.phase == HaLow.Phase.READY ||
                      ui.phase == HaLow.Phase.RUNNING ||
                      ui.phase == HaLow.Phase.FAILED,
          ) {
            Text(
                stringResource(
                    if (ui.phase == HaLow.Phase.RUNNING) R.string.halow_reboot
                    else R.string.halow_boot
                )
            )
          }
          if (com.tailscale.ipn.BuildConfig.DEBUG) {
            OutlinedButton(onClick = { HaLow.scanUsb() }) {
              Text(stringResource(R.string.halow_scan))
            }
          }
        }
      }

      item("auto") {
        if (!com.tailscale.ipn.BuildConfig.DEBUG) return@item
        Setting.Switch(
            R.string.halow_auto_boot,
            subtitle = stringResource(R.string.halow_auto_boot_subtitle),
            isOn = ui.autoBoot,
            onToggle = { HaLow.setAutoBoot(it) },
        )
      }

      item("files") {
        // The firmware is bundled, so a person has nothing to pick: these rows are for debug builds
        // and for a build that has no firmware at all.
        if (!com.tailscale.ipn.BuildConfig.DEBUG && ui.files.any { !it.isBcf }) return@item
        Lists.SectionDivider()
        Lists.MutedHeader(stringResource(R.string.halow_files_header))
        FileRow(stringResource(R.string.halow_firmware), ui.firmware) {
          chooser = HaLow.Kind.FIRMWARE
        }
        FileRow(
            stringResource(R.string.halow_bcf),
            ui.bcf ?: stringResource(R.string.halow_bcf_auto),
        ) {
          chooser = HaLow.Kind.BCF
        }
        SubtleText(stringResource(R.string.halow_files_help))
      }

      item("licence") {
        Lists.SectionDivider()
        NavRow(
            stringResource(R.string.halow_licence),
            stringResource(R.string.halow_licence_subtitle),
        ) {
          showLicence = true
        }
      }

      ui.boot?.takeIf { com.tailscale.ipn.BuildConfig.DEBUG }?.let { b ->
        item("boot") {
          Lists.SectionDivider()
          Lists.MutedHeader(stringResource(R.string.halow_boot_header))
          StatusRow(
              b.chip,
              "up in ${b.bootMs} ms (${b.tries} ${if (b.tries == 1) "try" else "tries"})",
              if (b.failsafe) statusRed else statusGreen,
          )
          MonoText(
              buildString {
                b.fwVersion?.let { appendLine("firmware     $it") }
                appendLine("command ABI  ${b.commandAbi}")
                appendLine("boot code    ${b.bootCode}")
                appendLine("BCF          ${b.bcf}")
                appendLine("OTP board    ${b.otpBoard}")
                appendLine("MAC (fw)     ${b.mac}")
                b.maxApStations?.let { appendLine("max AP STAs  $it") }
                append("flags        ${b.flags}")
                b.warnings.forEach { append("\nWARNING      $it") }
              }
          )
        }
      }

      ui.stats?.takeIf { com.tailscale.ipn.BuildConfig.DEBUG }?.let { s ->
        item("stats") {
          Lists.SectionDivider()
          Lists.MutedHeader(stringResource(R.string.halow_stability_header))
          MonoText(
              "up %02d:%02d:%02d    health %d ok / %d fail%s\nint events %d   idle polls %d   errors %d\nirq runs %d   non-zero %d   last 0x%x"
                  .format(
                      s.upSeconds / 3600,
                      s.upSeconds / 60 % 60,
                      s.upSeconds % 60,
                      s.healthOk,
                      s.healthFail,
                      if (s.halted) "   HALTED" else "",
                      s.intEvents,
                      s.idlePolls,
                      s.intErrors,
                      s.irqRuns,
                      s.irqNonZero,
                      s.lastIrq,
                  )
          )
        }
      }

      item("nav") {
        Lists.SectionDivider()
        Lists.MutedHeader(stringResource(R.string.halow_configure_header))
        NavRow(
            stringResource(R.string.halow_radio_title),
            stringResource(R.string.halow_radio_subtitle),
            onRadioSettings,
        )
        NavRow(
            stringResource(R.string.halow_nodes_title),
            stringResource(R.string.halow_nodes_subtitle),
            onNodeGui,
        )
      }

      item("log") {
        if (!com.tailscale.ipn.BuildConfig.DEBUG) return@item
        Lists.SectionDivider()
        Lists.MutedHeader(stringResource(R.string.halow_log_header))
        Setting.Switch(
            title = stringResource(R.string.halow_hex_trace),
            subtitle = stringResource(R.string.halow_hex_trace_subtitle),
            isOn = ui.hexTrace,
            onToggle = { HaLow.setHexTrace(it) },
        )
        ButtonRow {
          OutlinedButton(
              onClick = {
                (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("HaLow log", HaLow.logSnapshot()))
              }
          ) {
            Text(stringResource(R.string.halow_copy_log))
          }
        }
        SelectionContainer {
          Text(
              log.ifEmpty { "—" },
              fontFamily = FontFamily.Monospace,
              fontSize = 10.sp,
              lineHeight = 13.sp,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
          )
        }
      }
    }
  }

  if (showLicence) {
    val text =
        remember {
          runCatching {
                // the file is shown as shipped; only its hard line breaks inside a paragraph are joined so it fits a phone
                context.assets.open("legal/MORSE-MICRO-LICENSE.txt").use {
                  it.readBytes().decodeToString().replace(Regex("(?<=\\S)\\n(?=\\S)"), " ")
                }
              }
              .getOrDefault(context.getString(R.string.halow_licence_missing))
        }
    AlertDialog(
        onDismissRequest = { showLicence = false },
        title = { Text(stringResource(R.string.halow_licence)) },
        text = {
          LazyColumn {
            item {
              SelectionContainer {
                Text(text, style = MaterialTheme.typography.bodySmall)
              }
            }
          }
        },
        confirmButton = {
          TextButton(onClick = { showLicence = false }) { Text(stringResource(R.string.ok)) }
        },
    )
  }

  chooser?.let { kind ->
    val files = ui.files.filter { it.isBcf == (kind == HaLow.Kind.BCF) }
    AlertDialog(
        onDismissRequest = { chooser = null },
        title = {
          Text(
              stringResource(
                  if (kind == HaLow.Kind.FIRMWARE) R.string.halow_pick_firmware
                  else R.string.halow_pick_bcf
              )
          )
        },
        text = {
          Column {
            if (files.isEmpty()) Text(stringResource(R.string.halow_no_files))
            files.forEach { f ->
              ListItem(
                  colors = MaterialTheme.colorScheme.listItem,
                  headlineContent = { Text(f.name, style = MaterialTheme.typography.bodyMedium) },
                  supportingContent = { Text("${f.sizeKiB} KiB") },
                  modifier =
                      Modifier.clickable {
                        HaLow.select(kind, f.name)
                        chooser = null
                      },
              )
            }
          }
        },
        confirmButton = {
          TextButton(
              onClick = {
                importKind = kind
                chooser = null
                importer.launch(arrayOf("*/*"))
              }
          ) {
            Text(stringResource(R.string.halow_import))
          }
        },
        dismissButton = {
          TextButton(onClick = { chooser = null }) { Text(stringResource(R.string.cancel)) }
        },
    )
  }
}

@Composable
private fun FileRow(label: String, value: String?, onClick: () -> Unit) {
  ListItem(
      colors = MaterialTheme.colorScheme.listItem,
      headlineContent = { Text(label, style = MaterialTheme.typography.bodyMedium) },
      supportingContent = {
        Text(
            value ?: stringResource(R.string.halow_none),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      },
      trailingContent = {
        Text(stringResource(R.string.halow_change), color = MaterialTheme.colorScheme.primary)
      },
      modifier = Modifier.clickable(onClick = onClick),
  )
}

@Composable
internal fun NavRow(title: String, subtitle: String, onClick: () -> Unit) {
  ListItem(
      colors = MaterialTheme.colorScheme.listItem,
      headlineContent = { Text(title, style = MaterialTheme.typography.bodyMedium) },
      supportingContent = {
        Text(
            subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      },
      trailingContent = { Text("›", style = MaterialTheme.typography.titleLarge) },
      modifier = Modifier.clickable(onClick = onClick),
  )
}

@Composable
internal fun MonoText(text: String) {
  Text(
      text,
      fontFamily = FontFamily.Monospace,
      style = MaterialTheme.typography.bodySmall,
      modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
  )
}

@Composable
internal fun SubtleText(text: String) {
  Text(
      text,
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
  )
}
