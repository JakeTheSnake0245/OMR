// SPDX-License-Identifier: GPL-2.0-or-later

package com.tailscale.ipn.ui.view

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState
import com.openmanet.halow.KeepAwake
import com.openmanet.halow.MeshController
import com.openmanet.halow.MeshNow
import com.openmanet.halow.MeshStatusText
import com.tailscale.ipn.R
import com.tailscale.ipn.mesh.MeshRouter
import com.tailscale.ipn.ui.util.Lists
import kotlinx.coroutines.delay

/** The four top-level places of the mesh app, each one tap from anywhere (see [MeshShell]). */
enum class MeshTab(val route: String, val label: Int, val icon: ImageVector) {
  STATUS("main", R.string.tab_status, TabIcons.status),
  NETWORK("network", R.string.tab_network, TabIcons.network),
  RADIO("radio", R.string.tab_radio, TabIcons.radio),
  TOOLS("tools", R.string.tab_tools, TabIcons.tools),
}

/**
 * The frame around the four top-level screens when the LongWave radio is the mesh link: a strip that says what the mesh is
 * doing on every screen, and a bar of four tabs. Every other screen (a node's web page, settings, the profile editor) is
 * shown without them.
 */
@Composable
fun MeshShell(navController: NavHostController, content: @Composable () -> Unit) {
  val entry by navController.currentBackStackEntryAsState()
  val route = entry?.destination?.route
  val tab = MeshTab.entries.firstOrNull { it.route == route }
  val link by MeshRouter.status.collectAsState()
  // the four tabs and the strip are the app's frame for every way of being on the mesh: the LongWave dongle, or a Wi-Fi or
  // Ethernet link to an OpenMANET node (Heltec HD01, Raspberry Pi)
  val longwave = link.linkMode == MeshRouter.LinkMode.LONGWAVE
  if (tab == null) {
    content()
    return
  }
  val mesh by MeshNow.state.collectAsState()
  Column(Modifier.fillMaxSize()) {
    MeshStatusStrip(mesh)
    // the strip took the status bar and the bar takes the navigation bar: the screens inside must not pad for them again
    Box(
        Modifier.weight(1f)
            .consumeWindowInsets(WindowInsets.statusBars)
            .consumeWindowInsets(WindowInsets.navigationBars)
    ) {
      content()
    }
    NavigationBar {
      MeshTab.entries.forEach { t ->
        NavigationBarItem(
            selected = t == tab,
            onClick = {
              if (t != tab)
                  navController.navigate(t.route) {
                    popUpTo("main") { inclusive = false }
                    launchSingleTop = true
                  }
            },
            icon = { Icon(t.icon, contentDescription = null, modifier = Modifier.size(22.dp)) },
            // the Radio tab is the dongle's; with a Wi-Fi or Ethernet link the same place holds the link settings
            label = {
              Text(
                  stringResource(if (t == MeshTab.RADIO && !longwave) R.string.tab_link else t.label),
                  maxLines = 1,
              )
            },
        )
      }
    }
  }
}

/** One line on every screen: a dot for how the mesh is, the plain-words status, the power, the phone's battery. */
@Composable
fun MeshStatusStrip(mesh: MeshController.State) {
  val context = LocalContext.current
  val text = MeshStatusText.describe(context, mesh)
  var battery by remember { mutableIntStateOf(-1) }
  LaunchedEffect(Unit) {
    while (true) {
      battery = batteryPercent(context)
      delay(30_000)
    }
  }
  Row(
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
      modifier =
          Modifier.fillMaxWidth()
              .background(MaterialTheme.colorScheme.surfaceContainer)
              .windowInsetsPadding(WindowInsets.statusBars)
              .padding(horizontal = 16.dp, vertical = 10.dp),
  ) {
    Box(Modifier.size(10.dp).background(meshKindColor(mesh.kind), CircleShape))
    Text(
        text.headline,
        style = MaterialTheme.typography.bodyMedium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.weight(1f),
    )
    mesh.txDbm?.let { StripChip("$it dBm") }
    if (battery >= 0) StripChip("$battery%")
  }
}

@Composable
private fun StripChip(text: String) {
  Text(
      text,
      fontFamily = FontFamily.Monospace,
      fontSize = 11.sp,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier =
          Modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(6.dp))
              .padding(horizontal = 6.dp, vertical = 2.dp),
  )
}

private fun batteryPercent(context: Context): Int {
  val i: Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
  val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
  val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
  return if (level >= 0 && scale > 0) level * 100 / scale else -1
}

/** The Tools tab: the screens that are used now and then, in one list. */
@Composable
fun ToolsView(
    onSurvey: () -> Unit,
    onNodeGui: () -> Unit,
    onMeshSettings: () -> Unit,
    onHaLow: () -> Unit,
    onSettings: () -> Unit,
) {
  // the survey and the dongle page are the LongWave radio's; a Wi-Fi or Ethernet link has neither
  val longwave = MeshRouter.status.collectAsState().value.linkMode == MeshRouter.LinkMode.LONGWAVE
  Scaffold(topBar = { Header(R.string.tab_tools) }) { inner ->
    LazyColumn(modifier = Modifier.padding(inner)) {
      item("tools") {
        Lists.MutedHeader(stringResource(R.string.tools_header_mesh))
        if (longwave) NavRow(stringResource(R.string.tools_survey), stringResource(R.string.tools_survey_sub), onSurvey)
        NavRow(stringResource(R.string.tools_mesh_settings), stringResource(R.string.tools_mesh_settings_sub), onMeshSettings)
        if (longwave) NavRow(stringResource(R.string.halow_title), stringResource(R.string.tools_dongle_sub), onHaLow)
        NavRow(stringResource(R.string.halow_nodes_title), stringResource(R.string.halow_nodes_subtitle), onNodeGui)
        KeepRunningSection()
        Lists.MutedHeader(stringResource(R.string.tools_header_app))
        NavRow(stringResource(R.string.tools_app_settings), stringResource(R.string.tools_app_settings_sub), onSettings)
      }
    }
  }
}

/**
 * Staying connected with the screen off: the CPU wake lock switch and the two battery settings that put an app to sleep
 * (Android's battery optimisation, and the phone maker's own limit, e.g. Samsung's "Unrestricted").
 */
@Composable
private fun KeepRunningSection() {
  val context = LocalContext.current
  val on by KeepAwake.enabled.collectAsState()
  val held by KeepAwake.held.collectAsState()
  var exempt by remember { androidx.compose.runtime.mutableStateOf(KeepAwake.isExempt(context)) }
  LaunchedEffect(Unit) {
    while (true) {
      exempt = KeepAwake.isExempt(context)
      delay(2_000)
    }
  }
  Lists.MutedHeader(stringResource(R.string.tools_header_keep))
  Setting.Switch(
      R.string.keep_awake,
      subtitle = stringResource(if (held) R.string.keep_awake_held else if (on) R.string.keep_awake_on else R.string.keep_awake_off),
      isOn = on,
      onToggle = { KeepAwake.setEnabled(context, it) },
  )
  NavRow(
      stringResource(R.string.keep_battery),
      stringResource(if (exempt) R.string.keep_battery_ok else R.string.keep_battery_no),
  ) {
    if (exempt) KeepAwake.openAppSettings(context) else KeepAwake.requestExemption(context)
  }
  NavRow(stringResource(R.string.keep_app_settings), stringResource(R.string.keep_app_settings_sub)) {
    KeepAwake.openAppSettings(context)
  }
}

/** The tab icons, drawn as vectors (the app has only the core icon set). */
private object TabIcons {
  private fun icon(name: String, build: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit): ImageVector =
      ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Round,
            pathFillType = PathFillType.NonZero,
            pathBuilder = build,
        )
      }.build()

  val status = icon("status") {
    moveTo(3f, 12f); horizontalLineTo(7f); lineTo(10f, 5f); lineTo(14f, 19f); lineTo(17f, 12f); horizontalLineTo(21f)
  }
  val network = icon("network") {
    moveTo(8f, 7f); lineTo(16f, 8f); moveTo(7f, 8f); lineTo(11f, 16f); moveTo(17f, 10f); lineTo(13f, 16f)
    moveTo(8.5f, 6f); arcToRelative(2.5f, 2.5f, 0f, true, false, -5f, 0f); arcToRelative(2.5f, 2.5f, 0f, true, false, 5f, 0f)
    moveTo(20.5f, 8f); arcToRelative(2.5f, 2.5f, 0f, true, false, -5f, 0f); arcToRelative(2.5f, 2.5f, 0f, true, false, 5f, 0f)
    moveTo(14.5f, 18f); arcToRelative(2.5f, 2.5f, 0f, true, false, -5f, 0f); arcToRelative(2.5f, 2.5f, 0f, true, false, 5f, 0f)
  }
  val radio = icon("radio") {
    moveTo(4f, 9f); curveTo(9f, 3f, 15f, 3f, 20f, 9f)
    moveTo(7f, 13f); curveTo(10f, 9.5f, 14f, 9.5f, 17f, 13f)
    moveTo(10f, 17f); curveTo(11.5f, 15.5f, 12.5f, 15.5f, 14f, 17f)
  }
  val tools = icon("tools") {
    moveTo(4f, 7f); horizontalLineTo(20f); moveTo(4f, 12f); horizontalLineTo(20f); moveTo(4f, 17f); horizontalLineTo(20f)
  }
}
