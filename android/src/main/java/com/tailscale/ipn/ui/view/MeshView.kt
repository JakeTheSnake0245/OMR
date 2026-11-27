// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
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
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.openmanet.halow.NodePosition
import com.openmanet.halow.NodeSettings
import com.tailscale.ipn.R
import com.tailscale.ipn.mesh.MeshProbe
import com.tailscale.ipn.mesh.MeshRouter
import com.tailscale.ipn.mesh.MeshRouter.LinkMode
import com.tailscale.ipn.ui.util.Lists
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal val statusGreen = Color(0xFF3FB950)
internal val statusAmber = Color(0xFFD29922)
internal val statusRed = Color(0xFFE5534B)
internal val statusGrey = Color(0xFF8B949E)

internal fun meshColor(s: MeshRouter.Status) =
    when {
      !s.enabled -> statusGrey
      // Routes alone mean nothing: a LongWave link keeps its routes while the mesh is down, so
      // green needs the link itself to be up.
      s.linkUp && s.routes.isNotEmpty() && s.meshHostAlive != false -> statusGreen
      s.linkUp -> statusAmber
      else -> statusGrey
    }

/** The colour for the mesh's plain-words status: green only when other nodes are reachable, amber while it works on it. */
internal fun meshKindColor(k: com.openmanet.halow.core.mesh.MeshLinkStatus.Kind) =
    when (k) {
      com.openmanet.halow.core.mesh.MeshLinkStatus.Kind.OFF -> statusGrey
      com.openmanet.halow.core.mesh.MeshLinkStatus.Kind.FAILED -> statusRed
      com.openmanet.halow.core.mesh.MeshLinkStatus.Kind.CONNECTED,
      com.openmanet.halow.core.mesh.MeshLinkStatus.Kind.CONNECTED_OWN_ADDRESS -> statusGreen
      // starting, looking, no peers, linking, getting an address: not connected (yet): something is still to happen
      else -> statusAmber
    }

@Composable
private fun StatusDot(color: Color) {
  Box(Modifier.size(12.dp).background(color, CircleShape))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MeshView(
    onBack: (() -> Unit)?,
    onNodeGui: () -> Unit = {},
    onHaLow: () -> Unit = {},
    onHaLowRadio: () -> Unit = {},
) {
  val context = LocalContext.current
  val prefs = remember { MeshRouter.prefs(context) }
  val status by MeshRouter.status.collectAsState()
  val scope = rememberCoroutineScope()
  // The LongWave option only exists while a LongWave-type USB dongle is plugged in.
  val halow by com.openmanet.halow.HaLow.ui.collectAsState()
  val dongleAttached = halow.phase != com.openmanet.halow.HaLow.Phase.NO_DEVICE

  var enabled by remember { mutableStateOf(prefs.getBoolean(MeshRouter.KEY_ENABLED, true)) }
  var linkMode by remember {
    mutableStateOf(LinkMode.from(prefs.getString(MeshRouter.KEY_LINK_MODE, null)))
  }
  var wifiSsid by remember { mutableStateOf(prefs.getString(MeshRouter.KEY_WIFI_SSID, "")!!) }
  var hotspotSsid by remember { mutableStateOf(prefs.getString(MeshRouter.KEY_HOTSPOT_SSID, "")!!) }
  var hotspotPass by remember { mutableStateOf(MeshRouter.hotspotPassword(context)) }
  var hotspotSec by remember {
    mutableStateOf(prefs.getString(MeshRouter.KEY_HOTSPOT_SEC, "wpa2")!!)
  }
  var autoSubnet by remember { mutableStateOf(prefs.getBoolean(MeshRouter.KEY_AUTO_SUBNET, true)) }
  var cidrs by remember {
    mutableStateOf(prefs.getString(MeshRouter.KEY_CIDRS, MeshRouter.DEFAULT_CIDRS)!!)
  }
  var meshHost by remember { mutableStateOf(prefs.getString(MeshRouter.KEY_MESH_HOST, "")!!) }
  var watchdog by remember { mutableStateOf(prefs.getBoolean(MeshRouter.KEY_WATCHDOG, false)) }
  var rescue by remember { mutableStateOf(prefs.getBoolean(MeshRouter.KEY_RESCUE, true)) }
  var uplink by remember {
    mutableStateOf(MeshRouter.UplinkMode.from(prefs.getString(MeshRouter.KEY_UPLINK, null)))
  }
  var groups by remember {
    mutableStateOf(prefs.getString(MeshRouter.KEY_GROUPS, MeshRouter.DEFAULT_GROUPS)!!)
  }
  var gateway by remember { mutableStateOf(prefs.getString(MeshRouter.KEY_GATEWAY, "")!!) }
  var autoMesh by remember { mutableStateOf(prefs.getBoolean(MeshRouter.KEY_AUTO_START, true)) }
  var localVpn by remember { mutableStateOf(prefs.getBoolean(MeshRouter.KEY_LOCAL_VPN, true)) }
  // Everything below the link choice is for setting a network up, not for using one: collapsed.
  var showAdvanced by remember { mutableStateOf(false) }
  var offlineMap by remember { mutableStateOf(MeshRouter.offlineMapEnabled(context)) }
  var offlineMapWiped by remember { mutableStateOf(false) }

  var counters by remember { mutableStateOf(MeshRouter.Counters()) }
  LaunchedEffect(Unit) {
    MeshRouter.recheckWifi()
    while (true) {
      counters = MeshRouter.counters()
      delay(1000)
    }
  }

  val testLines = remember { mutableStateListOf<String>() }
  var testJob by remember { mutableStateOf<Job?>(null) }
  var scanJob by remember { mutableStateOf<Job?>(null) }
  var scanProgress by remember { mutableStateOf("") }
  var devices by remember { mutableStateOf<List<MeshProbe.Device>?>(null) }
  var wifiChoices by remember { mutableStateOf<List<WifiChoice>?>(null) }

  fun save(apply: android.content.SharedPreferences.Editor.() -> Unit) {
    prefs.edit().apply(apply).apply()
    MeshRouter.settingsChanged()
  }

  val locationPermission =
      rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) wifiChoices = scanWifi(context)
      }
  // The switch that shares this phone's position with the mesh's other nodes: on only once Android has allowed it
  var sharePosition by remember {
    mutableStateOf(NodeSettings.sharePosition && NodePosition.hasPermission(context))
  }
  val positionPermission =
      rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        sharePosition = granted
        NodeSettings.sharePosition = granted
      }

  Scaffold(topBar = { Header(R.string.mesh_title, onBack = onBack) }) { innerPadding ->
    LazyColumn(modifier = Modifier.padding(innerPadding)) {
      item("status") {
        Lists.MutedHeader(stringResource(R.string.mesh_status_header))
        val routing = status.linkUp && status.routes.isNotEmpty()
        // The router row, host probe, packet counters and raw dial errors are for debug builds.
        if (com.tailscale.ipn.BuildConfig.DEBUG) StatusRow(
            stringResource(R.string.mesh_status_router),
            if (routing) "Routing ${status.routes.joinToString()}"
            else if (status.enabled) "waiting for mesh link" else "off",
            if (routing) statusGreen else statusGrey,
        )
        StatusRow(
            stringResource(R.string.mesh_status_link),
            status.linkDetail,
            if (status.linkUp) statusGreen else statusGrey,
        )
        StatusRow(
            stringResource(R.string.mesh_status_internet),
            status.internet,
            when {
              status.rescueActive -> statusAmber
              status.internet.startsWith("none") -> statusRed
              else -> statusGreen
            },
        )
        status.meshHostStatus?.takeIf { com.tailscale.ipn.BuildConfig.DEBUG }?.let {
          StatusRow(
              stringResource(R.string.mesh_status_host),
              it,
              when (status.meshHostAlive) {
                true -> statusGreen
                false -> statusRed
                null -> statusGrey
              },
          )
        }
        if (com.tailscale.ipn.BuildConfig.DEBUG) Text(
            "→ mesh ${counters.toMesh}    ← mesh ${counters.fromMesh}" +
                if (counters.toInternet > 0) "    → cellular ${counters.toInternet}" else "",
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        status.error?.let { ErrorText(it) }
        status.vpnWarning?.let { ErrorText(it) }
        if (com.tailscale.ipn.BuildConfig.DEBUG &&
            counters.dialErrors > 0 &&
            counters.lastDialError.isNotEmpty()) {
          Text(
              stringResource(R.string.mesh_last_error, counters.lastDialError),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(horizontal = 16.dp),
          )
        }
      }

      item("enabled") {
        Lists.SectionDivider()
        Setting.Switch(
            R.string.mesh_enabled,
            subtitle = stringResource(R.string.mesh_enabled_subtitle),
            isOn = enabled,
            onToggle = {
              enabled = it
              save { putBoolean(MeshRouter.KEY_ENABLED, it) }
            },
        )
      }

      item("link") {
        Lists.SectionDivider()
        Lists.MutedHeader(stringResource(R.string.mesh_link_header))
        // Wraps rather than scrolls: a hidden fourth option (LongWave) would never be found.
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
          // LongWave stays visible if it is the selected mode, so it can always be switched away
          // from.
          for (mode in
              LinkMode.entries.filter {
                it != LinkMode.LONGWAVE || dongleAttached || linkMode == LinkMode.LONGWAVE
              }) {
            FilterChip(
                selected = linkMode == mode,
                onClick = {
                  linkMode = mode
                  save { putString(MeshRouter.KEY_LINK_MODE, mode.key) }
                },
                label = { Text(linkModeLabel(mode)) },
            )
          }
        }
        Text(
            stringResource(
                when (linkMode) {
                  LinkMode.ETHERNET -> R.string.mesh_link_ethernet_help
                  LinkMode.WIFI -> R.string.mesh_link_wifi_help
                  LinkMode.HOTSPOT -> R.string.mesh_link_hotspot_help
                  LinkMode.LONGWAVE -> R.string.mesh_link_longwave_help
                }
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        when (linkMode) {
          LinkMode.ETHERNET -> {}
          LinkMode.WIFI -> {
            FieldRow {
              OutlinedTextField(
                  value = wifiSsid,
                  onValueChange = { wifiSsid = it },
                  label = { Text(stringResource(R.string.mesh_wifi_ssid)) },
                  singleLine = true,
                  modifier = Modifier.weight(1f),
              )
            }
            ButtonRow {
              OutlinedButton(
                  onClick = {
                    // The connected network's name when Android shows it; otherwise the list of networks in range, so
                    // the button always does something (some phones hide the name even with location allowed).
                    currentSsid(context)?.let { wifiSsid = it }
                        ?: if (hasLocationPermission(context)) wifiChoices = scanWifi(context)
                        else locationPermission.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                  }
              ) {
                Text(stringResource(R.string.mesh_use_current_wifi))
              }
              Button(onClick = { save { putString(MeshRouter.KEY_WIFI_SSID, wifiSsid.trim()) } }) {
                Text(stringResource(R.string.save))
              }
            }
          }
          LinkMode.HOTSPOT -> {
            FieldRow {
              OutlinedTextField(
                  value = hotspotSsid,
                  onValueChange = { hotspotSsid = it },
                  label = { Text(stringResource(R.string.mesh_hotspot_ssid)) },
                  singleLine = true,
                  modifier = Modifier.weight(1f),
              )
            }
            FieldRow {
              OutlinedTextField(
                  value = hotspotPass,
                  onValueChange = { hotspotPass = it },
                  label = {
                    Text(stringResource(R.string.mesh_hotspot_password, hotspotSec.uppercase()))
                  },
                  singleLine = true,
                  visualTransformation = PasswordVisualTransformation(),
                  keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                  modifier = Modifier.weight(1f),
              )
            }
            ButtonRow {
              OutlinedButton(
                  onClick = {
                    if (hasLocationPermission(context)) wifiChoices = scanWifi(context)
                    else locationPermission.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                  }
              ) {
                Text(stringResource(R.string.mesh_scan))
              }
              Button(
                  onClick = {
                    MeshRouter.setHotspotPassword(context, hotspotPass)
                    save {
                      putString(MeshRouter.KEY_HOTSPOT_SSID, hotspotSsid.trim())
                      putString(MeshRouter.KEY_HOTSPOT_SEC, hotspotSec)
                    }
                  }
              ) {
                Text(stringResource(R.string.mesh_connect))
              }
            }
          }
          LinkMode.LONGWAVE -> {
            StatusRow(
                stringResource(R.string.halow_dongle),
                halow.headline,
                haLowColor(halow.phase),
            )
            SubtleText(stringResource(R.string.mesh_longwave_note))
            Setting.Switch(
                R.string.mesh_autostart,
                subtitle = stringResource(R.string.mesh_autostart_subtitle),
                isOn = autoMesh,
                onToggle = {
                  autoMesh = it
                  save { putBoolean(MeshRouter.KEY_AUTO_START, it) }
                },
            )
            Setting.Switch(
                R.string.mesh_local_vpn,
                subtitle = stringResource(R.string.mesh_local_vpn_subtitle),
                isOn = localVpn,
                onToggle = {
                  localVpn = it
                  save { putBoolean(MeshRouter.KEY_LOCAL_VPN, it) }
                },
            )
            Setting.Switch(
                R.string.mesh_share_position,
                subtitle = stringResource(R.string.mesh_share_position_subtitle),
                isOn = sharePosition,
                onToggle = { on ->
                  if (!on) {
                    sharePosition = false
                    NodeSettings.sharePosition = false
                  } else if (NodePosition.hasPermission(context)) {
                    sharePosition = true
                    NodeSettings.sharePosition = true
                  } else {
                    positionPermission.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                  }
                },
            )
            ButtonRow {
              Button(onClick = onHaLow) { Text(stringResource(R.string.halow_title)) }
              OutlinedButton(onClick = onHaLowRadio) {
                Text(stringResource(R.string.halow_radio_title))
              }
            }
          }
        }
        // HD01s and Pis running OpenMANET are reached over Ethernet / Wi-Fi: open their own web
        // GUI.
        NavRow(
            stringResource(R.string.halow_nodes_title),
            stringResource(R.string.halow_nodes_subtitle),
            onNodeGui,
        )
      }

      item("advanced") {
        Lists.SectionDivider()
        NavRow(
            stringResource(R.string.mesh_advanced),
            stringResource(
                if (showAdvanced) R.string.mesh_advanced_hide else R.string.mesh_advanced_subtitle
            ),
        ) {
          showAdvanced = !showAdvanced
        }
      }

      item("subnets") {
        if (!showAdvanced) return@item
        Lists.SectionDivider()
        Lists.MutedHeader(stringResource(R.string.mesh_subnets_header))
        Setting.Switch(
            R.string.mesh_auto_subnet,
            subtitle = stringResource(R.string.mesh_auto_subnet_subtitle),
            isOn = autoSubnet,
            onToggle = {
              autoSubnet = it
              save { putBoolean(MeshRouter.KEY_AUTO_SUBNET, it) }
            },
        )
        val problems =
            cidrs
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .mapNotNull { c ->
                  val norm = MeshRouter.normalizeCidr(c) ?: return@mapNotNull "$c: not a CIDR"
                  MeshRouter.unsafeReason(norm)?.let { "$c: $it" }
                }
        val valid = problems.isEmpty() && MeshRouter.parseCidrs(cidrs).isNotEmpty()
        FieldRow {
          OutlinedTextField(
              value = cidrs,
              onValueChange = { cidrs = it },
              label = {
                Text(
                    stringResource(
                        if (autoSubnet) R.string.mesh_ranges_auto else R.string.mesh_cidrs
                    )
                )
              },
              supportingText = problems.firstOrNull()?.let { { Text(it) } },
              isError = !valid,
              singleLine = true,
              modifier = Modifier.weight(1f),
          )
        }
        ButtonRow {
          Button(
              enabled = valid,
              onClick = {
                cidrs = MeshRouter.parseCidrs(cidrs).joinToString(", ")
                save { putString(MeshRouter.KEY_CIDRS, cidrs) }
              },
          ) {
            Text(stringResource(R.string.save))
          }
        }
        if (linkMode == LinkMode.LONGWAVE) {
          // Multicast cannot be routed like a subnet, so a LongWave mesh carries the groups listed here
          // (TAK's by default) between the mesh and the phone's apps.
          val groupProblems =
              groups
                  .split(',', ' ', ';')
                  .map { it.trim() }
                  .filter { it.isNotEmpty() }
                  .mapNotNull { g -> MeshRouter.groupProblem(g)?.let { "$g: $it" } }
          FieldRow {
            OutlinedTextField(
                value = groups,
                onValueChange = { groups = it },
                label = { Text(stringResource(R.string.mesh_groups)) },
                supportingText = {
                  Text(groupProblems.firstOrNull() ?: stringResource(R.string.mesh_groups_help))
                },
                isError = groupProblems.isNotEmpty(),
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
          }
          ButtonRow {
            Button(
                enabled = groupProblems.isEmpty(),
                onClick = {
                  groups = MeshRouter.parseGroups(groups).joinToString(", ")
                  save { putString(MeshRouter.KEY_GROUPS, groups) }
                },
            ) {
              Text(stringResource(R.string.save))
            }
          }
          // The router for traffic that leaves the mesh. DHCP hands out whichever node answered
          // first, which need not be the base station with the uplink.
          val gatewayProblem = MeshRouter.gatewayProblem(gateway)
          FieldRow {
            OutlinedTextField(
                value = gateway,
                onValueChange = { gateway = it },
                label = { Text(stringResource(R.string.mesh_gateway)) },
                supportingText = {
                  Text(gatewayProblem ?: stringResource(R.string.mesh_gateway_help))
                },
                isError = gatewayProblem != null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.weight(1f),
            )
          }
          ButtonRow {
            Button(
                enabled = gatewayProblem == null,
                onClick = {
                  gateway = gateway.trim()
                  save { putString(MeshRouter.KEY_GATEWAY, gateway) }
                  com.openmanet.halow.MeshController.setGateway(gateway)
                },
            ) {
              Text(stringResource(R.string.save))
            }
          }
        }
      }

      item("offlineMap") {
        if (!showAdvanced) return@item
        Lists.SectionDivider()
        Lists.MutedHeader(stringResource(R.string.mesh_offline_map_header))
        Setting.Switch(
            R.string.mesh_offline_map,
            subtitle = stringResource(R.string.mesh_offline_map_subtitle),
            isOn = offlineMap,
            onToggle = {
              offlineMap = it
              MeshRouter.setOfflineMapEnabled(context, it)
            },
        )
        ButtonRow {
          OutlinedButton(
              onClick = {
                MeshRouter.wipeOfflineMap()
                offlineMapWiped = true
              }
          ) {
            Text(stringResource(R.string.mesh_offline_map_wipe))
          }
        }
        if (offlineMapWiped) {
          Text(
              stringResource(R.string.mesh_offline_map_wiped),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(horizontal = 16.dp),
          )
        }
      }

      item("rescue") {
        if (!showAdvanced) return@item
        Lists.SectionDivider()
        Lists.MutedHeader(stringResource(R.string.mesh_internet_header))
        Setting.Switch(
            R.string.mesh_rescue,
            subtitle = stringResource(R.string.mesh_rescue_subtitle),
            isOn = rescue,
            onToggle = {
              rescue = it
              save { putBoolean(MeshRouter.KEY_RESCUE, it) }
            },
        )
        if (linkMode == LinkMode.LONGWAVE) {
          Text(
              stringResource(R.string.mesh_uplink_header),
              style = MaterialTheme.typography.titleSmall,
              modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
          )
          FlowRow(
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              verticalArrangement = Arrangement.spacedBy(4.dp),
              modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
          ) {
            for (mode in MeshRouter.UplinkMode.entries) {
              FilterChip(
                  selected = uplink == mode,
                  onClick = {
                    uplink = mode
                    save { putString(MeshRouter.KEY_UPLINK, mode.key) }
                  },
                  label = {
                    Text(
                        stringResource(
                            when (mode) {
                              MeshRouter.UplinkMode.OFF -> R.string.mesh_uplink_off
                              MeshRouter.UplinkMode.AUTO -> R.string.mesh_uplink_auto
                              MeshRouter.UplinkMode.ALWAYS -> R.string.mesh_uplink_always
                            }
                        )
                    )
                  },
              )
            }
          }
          Text(
              stringResource(R.string.mesh_uplink_help),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.padding(horizontal = 16.dp),
          )
        }
      }

      item("alwaysOn") {
        if (!showAdvanced) return@item
        Lists.SectionDivider()
        Setting.Text(
            R.string.mesh_always_on,
            subtitle = stringResource(R.string.mesh_always_on_subtitle),
            onClick = { context.startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) },
        )
        Spacer(Modifier.size(24.dp))
      }
    }
  }

  devices?.let { list ->
    AlertDialog(
        onDismissRequest = { devices = null },
        title = { Text(stringResource(R.string.mesh_devices_title, list.size)) },
        text = {
          LazyColumn(Modifier.heightIn(max = 400.dp)) {
            items(list, key = { it.address }) { d ->
              Text(
                  "${d.address}   (${d.rttMs} ms)",
                  fontFamily = FontFamily.Monospace,
                  modifier =
                      Modifier.fillMaxWidth()
                          .clickable {
                            meshHost = d.address
                            prefs.edit().putString(MeshRouter.KEY_MESH_HOST, d.address).apply()
                            devices = null
                          }
                          .padding(vertical = 10.dp),
              )
            }
          }
        },
        confirmButton = {
          TextButton(onClick = { devices = null }) { Text(stringResource(R.string.ok)) }
        },
    )
  }

  wifiChoices?.let { list ->
    AlertDialog(
        onDismissRequest = { wifiChoices = null },
        title = { Text(stringResource(R.string.mesh_scan_title)) },
        text = {
          if (list.isEmpty()) {
            Text(stringResource(R.string.mesh_scan_empty))
          } else {
            LazyColumn(Modifier.heightIn(max = 400.dp)) {
              items(list, key = { it.ssid }) { w ->
                Text(
                    "${w.ssid}   ${w.security.uppercase()}",
                    modifier =
                        Modifier.fillMaxWidth()
                            .clickable {
                              // the list serves both modes: it fills in the field of the mode that opened it
                              if (linkMode == LinkMode.WIFI) {
                                wifiSsid = w.ssid
                              } else {
                                hotspotSsid = w.ssid
                                hotspotSec = w.security
                                if (w.security == "open") hotspotPass = ""
                              }
                              wifiChoices = null
                            }
                            .padding(vertical = 10.dp),
                )
              }
            }
          }
        },
        confirmButton = {
          TextButton(onClick = { wifiChoices = null }) { Text(stringResource(R.string.cancel)) }
        },
    )
  }
}

@Composable
internal fun linkModeLabel(mode: LinkMode) =
    stringResource(
        when (mode) {
          LinkMode.ETHERNET -> R.string.mesh_link_ethernet
          LinkMode.WIFI -> R.string.mesh_link_wifi
          LinkMode.HOTSPOT -> R.string.mesh_link_hotspot
          LinkMode.LONGWAVE -> R.string.mesh_link_longwave
        }
    )

@Composable
internal fun StatusRow(label: String, value: String, color: Color) {
  Row(
      verticalAlignment = Alignment.CenterVertically,
      modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
  ) {
    StatusDot(color)
    Spacer(Modifier.size(12.dp))
    Text(label, modifier = Modifier.weight(1f))
    Text(value, style = MaterialTheme.typography.bodyMedium)
  }
}

@Composable
internal fun ErrorText(text: String) {
  Text(
      text,
      color = MaterialTheme.colorScheme.error,
      style = MaterialTheme.typography.bodySmall,
      modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
  )
}

@Composable
internal fun FieldRow(content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
  Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) { content() }
}

@Composable
internal fun ButtonRow(
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit
) {
  Row(
      horizontalArrangement = Arrangement.spacedBy(8.dp),
      modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
  ) {
    content()
  }
}

private data class WifiChoice(val ssid: String, val security: String, val level: Int)

private fun hasLocationPermission(context: Context) =
    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
        PackageManager.PERMISSION_GRANTED

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
private fun scanWifi(context: Context): List<WifiChoice> {
  val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
  // startScan is throttled; the cached results from the last scan are usually fresh enough.
  wm.startScan()
  return wm.scanResults
      .filter { it.SSID.isNotBlank() }
      .groupBy { it.SSID }
      .map { (ssid, results) ->
        val best = results.maxBy { it.level }
        val caps = best.capabilities
        val sec =
            when {
              caps.contains("SAE") -> "wpa3"
              caps.contains("PSK") || caps.contains("WPA") -> "wpa2"
              else -> "open"
            }
        WifiChoice(ssid, sec, best.level)
      }
      .sortedByDescending { it.level }
}

@Suppress("DEPRECATION")
private fun currentSsid(context: Context): String? {
  if (!hasLocationPermission(context)) return null
  val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
  return wm.connectionInfo?.ssid?.removeSurrounding("\"")?.takeIf { it != WifiManager.UNKNOWN_SSID }
}
