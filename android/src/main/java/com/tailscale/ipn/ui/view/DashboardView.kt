// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn.ui.view

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tailscale.ipn.R
import com.tailscale.ipn.mesh.MeshRouter
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.viewModel.MainViewModel

/**
 * OpenRoute's main screen: a one-line verdict, then one status tile per layer, from the radio up.
 * The local mesh is what matters in the field, so it comes first and does not depend on the
 * tailnet; the tailnet (its devices one tap away on [DevicesView]) is the reach on top. [banner]
 * sits above the tiles, for something the person can act on.
 */
@Composable
fun OpsDashboard(
    viewModel: MainViewModel,
    onNavigateToDevices: () -> Unit,
    onNavigateToMesh: () -> Unit,
    onNavigateToHaLow: () -> Unit,
    onNavigateToRadio: () -> Unit = {},
    banner: (@Composable () -> Unit)? = null,
) {
  val halow by com.openmanet.halow.HaLow.ui.collectAsState()
  val profiles by com.openmanet.halow.HaLowProfiles.profilesFlow.collectAsState()
  val netmap by viewModel.netmap.collectAsState()
  val mesh by MeshRouter.status.collectAsState()
  val meshHost by com.openmanet.halow.MeshController.state.collectAsState()
  val state by viewModel.ipnState.collectAsState()
  val reachingServer = state != Ipn.State.Running
  val longwave = mesh.linkMode == MeshRouter.LinkMode.LONGWAVE

  Column(
      modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    // A LongWave phone with a dongle but no network entered yet has nothing to join: say so, and
    // go straight to the radio settings. (The firmware is built in, so that is all it needs.)
    val needsNetwork =
        longwave && profiles.isEmpty() && halow.phase != com.openmanet.halow.HaLow.Phase.NO_DEVICE
    val (headline, summary, summaryColor) =
        if (needsNetwork)
            Triple(
                stringResource(R.string.dash_sum_setup),
                stringResource(R.string.dash_setup_detail),
                statusAmber,
            )
        else summaryFor(mesh, halow, meshHost, !reachingServer)
    SummaryCard(headline, summary, summaryColor)
    if (needsNetwork) SetupBanner(onNavigateToRadio)
    banner?.invoke()
    SectionLabel(stringResource(R.string.dash_links))

    if (longwave) {
      StatusTile(
          label = stringResource(R.string.dash_halow),
          value =
              stringResource(
                  when (halow.phase) {
                    com.openmanet.halow.HaLow.Phase.RUNNING -> R.string.dash_radio_ready
                    com.openmanet.halow.HaLow.Phase.BOOTING,
                    com.openmanet.halow.HaLow.Phase.READY,
                    com.openmanet.halow.HaLow.Phase.PROBING -> R.string.dash_radio_starting
                    com.openmanet.halow.HaLow.Phase.PERMISSION -> R.string.dash_radio_permission
                    com.openmanet.halow.HaLow.Phase.FAILED -> R.string.dash_radio_fault
                    com.openmanet.halow.HaLow.Phase.NO_DEVICE -> R.string.dash_radio_none
                  }
              ),
          detail =
              when (halow.phase) {
                com.openmanet.halow.HaLow.Phase.NO_DEVICE ->
                    stringResource(R.string.dash_radio_plug_in)
                com.openmanet.halow.HaLow.Phase.PERMISSION ->
                    stringResource(R.string.dash_radio_allow_usb)
                // "MM8108B2 (0x0809)": the chip name, without the hardware id after it.
                else -> halow.boot?.chip?.substringBefore(" (") ?: halow.headline
              },
          color = haLowColor(halow.phase),
          onClick = onNavigateToHaLow,
      )
    }

    // "Linked" means the mesh is actually joined, not merely that its address range is configured.
    val meshValue =
        when {
          !mesh.enabled -> R.string.dash_off
          needsNetwork -> R.string.dash_mesh_not_set_up
          mesh.linkUp && mesh.routes.isNotEmpty() && mesh.meshHostAlive == false ->
              R.string.dash_degraded
          mesh.linkUp && mesh.routes.isNotEmpty() -> R.string.dash_linked
          mesh.linkUp -> R.string.dash_link_up
          longwave -> R.string.dash_mesh_joining
          else -> R.string.dash_no_link
        }
    val resources = LocalContext.current.resources
    // The LongWave mesh says what it is doing in plain words (starting, looking, no peers found, connected to N)
    val plain =
        if (longwave && mesh.enabled && !needsNetwork)
            com.openmanet.halow.MeshStatusText.tile(LocalContext.current, meshHost)
        else null
    StatusTile(
        label = stringResource(R.string.dash_mesh),
        value = plain?.headline ?: stringResource(meshValue),
        detail =
            if (plain != null) plain.detail ?: ""
            else if (needsNetwork) stringResource(R.string.dash_mesh_setup_detail)
            else if (longwave && meshHost.address != null)
                listOfNotNull(
                        meshHost.address,
                        stringResource(R.string.dash_mesh_self_assigned).takeIf { meshHost.selfAssigned },
                        meshHost.peers.size
                            .takeIf { it > 0 }
                            ?.let { resources.getQuantityString(R.plurals.dash_sum_nodes, it, it) },
                    )
                    .joinToString(" · ")
            else if (mesh.routes.isNotEmpty())
                "${linkModeLabel(mesh.linkMode)} · ${mesh.routes.joinToString()}"
            else mesh.linkDetail.replaceFirstChar { it.uppercase() },
        color = if (plain != null) meshKindColor(meshHost.kind) else meshColor(mesh),
        onClick = onNavigateToMesh,
    )

    val peers = netmap?.Peers.orEmpty().filter { !it.isMullvadNode }
    val online = peers.count { it.Online == true }
    StatusTile(
        label = stringResource(R.string.dash_tailnet),
        value =
            stringResource(
                when {
                  !reachingServer -> R.string.dash_secure
                  state == Ipn.State.NeedsLogin -> R.string.dash_tailnet_signed_out
                  state == Ipn.State.Stopped -> R.string.dash_tailnet_off
                  else -> R.string.dash_offline
                }
            ),
        detail =
            when {
              !reachingServer -> stringResource(R.string.dash_devices_online, online, peers.size)
              state == Ipn.State.NeedsLogin || state == Ipn.State.Stopped ->
                  stringResource(R.string.dash_tailnet_local_ok)
              else -> stringResource(R.string.dash_last_known, peers.size)
            },
        color = if (reachingServer) statusAmber else statusGreen,
        onClick = onNavigateToDevices,
    )

    val internetDown = mesh.internet.startsWith("none") || mesh.internet.contains("no internet")
    StatusTile(
        label = stringResource(R.string.dash_internet),
        value =
            when {
              mesh.internet.isEmpty() -> stringResource(R.string.dash_device_default)
              internetDown -> stringResource(R.string.dash_down)
              else -> mesh.internet.substringBefore(" (")
            },
        detail =
            when {
              // the mesh gateway is the only way out and the tailnet still does not come up through it
              mesh.uplinkActive && state != Ipn.State.Running ->
                  stringResource(R.string.dash_gateway_no_tailnet)
              mesh.rescueActive -> stringResource(R.string.dash_rescue_active)
              mesh.internet == "none" -> stringResource(R.string.dash_no_internet)
              internetDown -> mesh.internet.replaceFirstChar { it.uppercase() }
              else -> stringResource(R.string.dash_internet_direct)
            },
        color =
            when {
              internetDown -> statusRed
              mesh.uplinkActive && state != Ipn.State.Running -> statusAmber
              mesh.rescueActive -> statusAmber
              else -> statusGreen
            },
        onClick = onNavigateToMesh,
    )
  }
}

/**
 * The one-line verdict for the top card: headline, a line of detail and its colour. It is about the
 * local mesh first, because that is what has to work in the field; the tailnet is only mentioned.
 */
@Composable
private fun summaryFor(
    mesh: MeshRouter.Status,
    halow: com.openmanet.halow.HaLow.UiState,
    meshHost: com.openmanet.halow.MeshController.State,
    tailnetUp: Boolean,
): Triple<String, String, Color> {
  val resources = LocalContext.current.resources
  val longwave = mesh.linkMode == MeshRouter.LinkMode.LONGWAVE
  val tailnet =
      stringResource(if (tailnetUp) R.string.dash_sum_tailnet_on else R.string.dash_sum_tailnet_off)
  val error = mesh.error
  // On LongWave "working" needs other nodes to be reachable: a phone alone on the air, even with an address, is not a mesh
  val working =
      mesh.enabled &&
          mesh.linkUp &&
          mesh.routes.isNotEmpty() &&
          mesh.meshHostAlive != false &&
          (!longwave || com.openmanet.halow.core.mesh.MeshLinkStatus.isConnected(meshHost.kind))
  val phase = halow.phase
  return when {
    !mesh.enabled ->
        Triple(
            stringResource(R.string.dash_sum_off),
            stringResource(R.string.dash_sum_off_detail),
            statusGrey,
        )
    error != null -> Triple(stringResource(R.string.dash_sum_attention), error, statusRed)
    working -> {
      val nodes = meshHost.nodes
      val parts =
          listOfNotNull(
              if (longwave && nodes > 0)
                  resources.getQuantityString(R.plurals.dash_sum_nodes, nodes, nodes)
              else null,
              tailnet,
          )
      Triple(stringResource(R.string.dash_sum_working), parts.joinToString(" · "), statusGreen)
    }
    longwave && phase == com.openmanet.halow.HaLow.Phase.NO_DEVICE ->
        Triple(
            stringResource(R.string.dash_sum_no_radio),
            stringResource(R.string.dash_radio_plug_in),
            statusGrey,
        )
    longwave && phase == com.openmanet.halow.HaLow.Phase.PERMISSION ->
        Triple(
            stringResource(R.string.dash_sum_permission),
            stringResource(R.string.dash_radio_allow_usb),
            statusAmber,
        )
    longwave && phase == com.openmanet.halow.HaLow.Phase.FAILED ->
        Triple(stringResource(R.string.dash_sum_radio_fault), halow.headline, statusRed)
    longwave && phase != com.openmanet.halow.HaLow.Phase.RUNNING ->
        Triple(stringResource(R.string.dash_sum_radio_starting), "", statusAmber)
    longwave && meshHost.kind == com.openmanet.halow.core.mesh.MeshLinkStatus.Kind.NO_PEERS ->
        Triple(
            stringResource(R.string.dash_sum_no_peers),
            stringResource(R.string.mesh_tile_no_peers_detail),
            statusAmber,
        )
    longwave && meshHost.kind == com.openmanet.halow.core.mesh.MeshLinkStatus.Kind.LOOKING ->
        Triple(
            stringResource(R.string.dash_sum_looking),
            stringResource(R.string.mesh_tile_looking_detail),
            statusAmber,
        )
    else -> Triple(stringResource(R.string.dash_sum_joining), tailnet, statusAmber)
  }
}

/** The big card at the top of the main screen: how things are, in one sentence. */
@Composable
private fun SummaryCard(headline: String, detail: String, color: Color) {
  val shape = RoundedCornerShape(16.dp)
  Row(
      modifier =
          Modifier.fillMaxWidth()
              .clip(shape)
              .background(color.copy(alpha = 0.14f))
              .border(1.dp, color.copy(alpha = 0.55f), shape)
              .padding(horizontal = 18.dp, vertical = 20.dp),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.size(14.dp).clip(RoundedCornerShape(50)).background(color))
    Spacer(Modifier.width(14.dp))
    Column {
      Text(
          text = headline,
          style = MaterialTheme.typography.titleLarge,
          fontWeight = FontWeight.SemiBold,
          color = MaterialTheme.colorScheme.onSurface,
      )
      if (detail.isNotEmpty()) {
        Spacer(Modifier.height(4.dp))
        Text(
            text = detail,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}

/**
 * Shown above the tiles while the tailnet is signed out or switched off: the mesh does not need
 * it, so this is an offer, not a gate. [onCustomServer], when given, adds a link to sign in to a
 * server of your own (Headscale) instead of the default one.
 */
@Composable
fun TailnetBanner(
    needsLogin: Boolean,
    onAction: () -> Unit,
    onCustomServer: (() -> Unit)? = null,
) {
  val shape = RoundedCornerShape(12.dp)
  Column(
      modifier =
          Modifier.fillMaxWidth()
              .clip(shape)
              .background(MaterialTheme.colorScheme.surfaceContainerHighest)
              .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
              .padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Text(
        text =
            stringResource(
                if (needsLogin) R.string.dash_banner_login_title else R.string.dash_banner_off_title
            ),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
    )
    Text(
        text = stringResource(R.string.dash_banner_body),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
      Button(onClick = onAction) {
        Text(stringResource(if (needsLogin) R.string.log_in else R.string.connect))
      }
      if (onCustomServer != null) {
        androidx.compose.material3.TextButton(onClick = onCustomServer) {
          Text(stringResource(R.string.dash_banner_custom_server))
        }
      }
    }
  }
}

/**
 * First run with a dongle: the radio needs a network to join. The firmware is already in the app,
 * so this is the one thing left to enter.
 */
@Composable
fun SetupBanner(onSetUp: () -> Unit) {
  val shape = RoundedCornerShape(12.dp)
  Column(
      modifier =
          Modifier.fillMaxWidth()
              .clip(shape)
              .background(MaterialTheme.colorScheme.surfaceContainerHighest)
              .border(1.dp, statusAmber.copy(alpha = 0.7f), shape)
              .padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Text(
        text = stringResource(R.string.dash_setup_title),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
    )
    Text(
        text = stringResource(R.string.dash_setup_body),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Button(onClick = onSetUp) { Text(stringResource(R.string.dash_setup_button)) }
  }
}

/**
 * Shown when Android's VPN permission has not been granted yet: apps reach the mesh only through
 * the VPN, so the mesh is no use to them until it is. Asking never connects the tailnet.
 */
@Composable
fun VpnPermissionBanner(onAllow: () -> Unit) {
  val shape = RoundedCornerShape(12.dp)
  Column(
      modifier =
          Modifier.fillMaxWidth()
              .clip(shape)
              .background(MaterialTheme.colorScheme.surfaceContainerHighest)
              .border(1.dp, statusAmber.copy(alpha = 0.7f), shape)
              .padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Text(
        text = stringResource(R.string.dash_banner_vpn_title),
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
    )
    Text(
        text = stringResource(R.string.dash_banner_vpn_body),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Button(onClick = onAllow) { Text(stringResource(R.string.dash_banner_vpn_button)) }
  }
}

@Composable
private fun SectionLabel(text: String) {
  Text(
      text = text.uppercase(),
      style = MaterialTheme.typography.labelMedium,
      letterSpacing = 1.5.sp,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.padding(top = 4.dp, start = 4.dp),
  )
}

/** A status panel: colored edge, small caps label, a one-word state and a detail line. */
@Composable
fun StatusTile(
    label: String,
    value: String,
    detail: String,
    color: Color,
    onClick: (() -> Unit)? = null,
) {
  val shape = RoundedCornerShape(10.dp)
  Row(
      modifier =
          Modifier.fillMaxWidth()
              .height(IntrinsicSize.Min)
              .clip(shape)
              .background(MaterialTheme.colorScheme.surfaceContainerHighest)
              .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
              .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.width(5.dp).fillMaxHeight().background(color))
    Column(modifier = Modifier.weight(1f).padding(horizontal = 16.dp, vertical = 14.dp)) {
      Text(
          text = label.uppercase(),
          style = MaterialTheme.typography.labelSmall,
          letterSpacing = 1.5.sp,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Spacer(Modifier.height(2.dp))
      Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).clip(RoundedCornerShape(50)).background(color))
        Spacer(Modifier.width(8.dp))
        Text(
            text = value.uppercase(),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.sp,
            color = MaterialTheme.colorScheme.onSurface,
        )
      }
      Spacer(Modifier.height(2.dp))
      Text(
          text = detail,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
      )
    }
    if (onClick != null) {
      Icon(
          Icons.AutoMirrored.Filled.KeyboardArrowRight,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(end = 12.dp),
      )
    }
  }
}

/** The tailnet device list, moved off the main screen. Addresses are not shown in the list. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DevicesView(
    viewModel: MainViewModel,
    onNavigateToPeerDetails: (com.tailscale.ipn.ui.model.Tailcfg.Node) -> Unit,
    onNavigateToSearch: () -> Unit,
    onBack: () -> Unit,
) {
  Scaffold(topBar = { Header(titleRes = R.string.dash_devices_title, onBack = onBack) }) {
      innerPadding ->
    Box(modifier = Modifier.padding(innerPadding)) {
      PeerList(
          viewModel = viewModel,
          onNavigateToPeerDetails = onNavigateToPeerDetails,
          onSearchBarClick = onNavigateToSearch,
          onSearch = { viewModel.searchPeers(it) },
      )
    }
  }
}
