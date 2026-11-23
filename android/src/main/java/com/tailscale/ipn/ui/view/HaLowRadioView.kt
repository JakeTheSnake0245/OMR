// SPDX-License-Identifier: GPL-2.0-or-later

package com.tailscale.ipn.ui.view

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.openmanet.halow.HaLowRadioStore
import com.openmanet.halow.core.radio.RadioConfig
import com.openmanet.halow.core.radio.S1gChannels
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.util.Lists

/**
 * HaLow radio settings for the LongWave-style USB dongle, laid out like OpenMANET's own radio page
 * (country, channel, bandwidth, mesh ID, SAE key, TX power, mesh RSSI threshold, beacon interval).
 *
 * These are stored now (SAE key encrypted) and are applied once the userspace driver can transmit
 * and receive; until then only the country has an effect (it picks the regulatory data out of the
 * BCF).
 */
@Composable
fun HaLowRadioView(onBack: () -> Unit) {
  val context = LocalContext.current
  val initial = remember { HaLowRadioStore.load(context) }

  var country by remember { mutableStateOf(initial.country) }
  var bandwidth by remember { mutableStateOf(initial.bandwidthMhz) }
  var channel by remember { mutableStateOf(initial.channel) }
  var meshId by remember { mutableStateOf(initial.meshId) }
  var key by remember { mutableStateOf(HaLowRadioStore.saeKey()) }
  var tx by remember { mutableStateOf(initial.txPowerDbm.toString()) }
  var rssi by remember { mutableStateOf(initial.meshRssiThresholdDbm.toString()) }
  var beacon by remember { mutableStateOf(initial.beaconIntervalTu.toString()) }
  var forwarding by remember { mutableStateOf(initial.meshForwarding) }
  var channelMenu by remember { mutableStateOf(false) }
  var problems by remember { mutableStateOf<List<String>>(emptyList()) }
  var saved by remember { mutableStateOf(false) }

  fun current() =
      RadioConfig(
          country = country.trim().uppercase(),
          channel = channel,
          bandwidthMhz = bandwidth,
          meshId = meshId,
          txPowerDbm = tx.trim().toIntOrNull() ?: -1,
          meshRssiThresholdDbm = rssi.trim().toIntOrNull() ?: 0,
          beaconIntervalTu = beacon.trim().toIntOrNull() ?: 0,
          meshForwarding = forwarding,
      )

  val channels = S1gChannels.channelsFor(country, bandwidth)

  Scaffold(topBar = { Header(R.string.halow_radio_title, onBack = onBack) }) { innerPadding ->
    LazyColumn(modifier = Modifier.padding(innerPadding)) {
      item("note") {
        SubtleText(stringResource(R.string.halow_radio_note))
        SubtleText(stringResource(R.string.halow_radio_defaults_note))
      }

      item("band") {
        Lists.MutedHeader(stringResource(R.string.halow_radio_band_header))
        FieldRow {
          OutlinedTextField(
              value = country,
              onValueChange = {
                country = it.take(2).uppercase()
                saved = false
              },
              label = { Text(stringResource(R.string.halow_radio_country)) },
              singleLine = true,
              modifier = Modifier.weight(1f),
          )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
          for (bw in S1gChannels.usBandwidthsMhz) {
            FilterChip(
                selected = bandwidth == bw,
                onClick = {
                  bandwidth = bw
                  // keep the channel if it exists at this width, else pick the first one that does
                  val ok = S1gChannels.find(country, channel, bw) != null
                  if (!ok)
                      S1gChannels.channelsFor(country, bw).firstOrNull()?.let {
                        channel = it.number
                      }
                  saved = false
                },
                label = { Text("$bw MHz") },
            )
          }
        }
        Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
          OutlinedButton(onClick = { channelMenu = true }, enabled = channels.isNotEmpty()) {
            Text(
                S1gChannels.find(country, channel, bandwidth)?.label
                    ?: stringResource(R.string.halow_radio_pick_channel)
            )
          }
          DropdownMenu(expanded = channelMenu, onDismissRequest = { channelMenu = false }) {
            channels.forEach { c ->
              DropdownMenuItem(
                  text = { Text(c.label) },
                  onClick = {
                    channel = c.number
                    channelMenu = false
                    saved = false
                  },
              )
            }
          }
        }
      }

      item("mesh") {
        Lists.SectionDivider()
        Lists.MutedHeader(stringResource(R.string.halow_radio_mesh_header))
        FieldRow {
          OutlinedTextField(
              value = meshId,
              onValueChange = {
                meshId = it
                saved = false
              },
              label = { Text(stringResource(R.string.halow_radio_mesh_id)) },
              singleLine = true,
              modifier = Modifier.weight(1f),
          )
        }
        FieldRow {
          OutlinedTextField(
              value = key,
              onValueChange = {
                key = it
                saved = false
              },
              label = { Text(stringResource(R.string.halow_radio_sae_key)) },
              singleLine = true,
              visualTransformation = PasswordVisualTransformation(),
              keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
              modifier = Modifier.weight(1f),
          )
        }
        SubtleText(stringResource(R.string.halow_radio_key_help))
        Setting.Switch(
            R.string.halow_radio_forwarding,
            subtitle = stringResource(R.string.halow_radio_forwarding_subtitle),
            isOn = forwarding,
            onToggle = {
              forwarding = it
              saved = false
            },
        )
      }

      item("tuning") {
        Lists.SectionDivider()
        Lists.MutedHeader(stringResource(R.string.halow_radio_tuning_header))
        FieldRow {
          NumberField(stringResource(R.string.halow_radio_tx), tx, Modifier.weight(1f)) {
            tx = it
            saved = false
          }
          NumberField(
              stringResource(R.string.halow_radio_rssi),
              rssi,
              Modifier.weight(1f),
              negative = true,
          ) {
            rssi = it
            saved = false
          }
        }
        FieldRow {
          NumberField(stringResource(R.string.halow_radio_beacon), beacon, Modifier.weight(1f)) {
            beacon = it
            saved = false
          }
        }
      }

      item("actions") {
        Lists.SectionDivider()
        problems.forEach { ErrorText(it) }
        if (saved) SubtleText(stringResource(R.string.halow_radio_saved, current().summary()))
        ButtonRow {
          Button(
              onClick = {
                val cfg = current()
                val errs = cfg.validate(key.ifEmpty { null })
                problems = errs
                if (errs.isEmpty()) {
                  HaLowRadioStore.save(context, cfg)
                  HaLowRadioStore.setSaeKey(key)
                  com.openmanet.halow.HaLow.setCountry(cfg.country)
                  saved = true
                } else {
                  saved = false
                }
              }
          ) {
            Text(stringResource(R.string.save))
          }
          OutlinedButton(
              onClick = {
                val d = RadioConfig()
                country = d.country
                bandwidth = d.bandwidthMhz
                channel = d.channel
                meshId = d.meshId
                tx = d.txPowerDbm.toString()
                rssi = d.meshRssiThresholdDbm.toString()
                beacon = d.beaconIntervalTu.toString()
                forwarding = d.meshForwarding
                problems = emptyList()
                saved = false
              }
          ) {
            Text(stringResource(R.string.halow_radio_reset))
          }
        }
      }
    }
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
