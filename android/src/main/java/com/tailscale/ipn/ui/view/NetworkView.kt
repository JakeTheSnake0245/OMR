// SPDX-License-Identifier: GPL-2.0-or-later

package com.tailscale.ipn.ui.view

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.openmanet.halow.MeshController
import com.openmanet.halow.NodePosition
import com.openmanet.halow.core.mesh.LinkHealth
import com.openmanet.halow.core.mesh.LinkSource
import com.openmanet.halow.core.mesh.MeshLayout
import com.openmanet.halow.core.mesh.MeshLink
import com.openmanet.halow.core.mesh.MeshNode
import com.openmanet.halow.core.mesh.MeshTopology
import com.tailscale.ipn.R
import com.tailscale.ipn.ui.util.Lists

/** The Network tab: who is on the mesh and how good each link is, as a graph, a table or a map. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NetworkView(onOpenNode: () -> Unit) {
  val mesh by com.openmanet.halow.MeshNow.state.collectAsState()
  var view by rememberSaveable { mutableIntStateOf(0) }
  var selected by rememberSaveable { mutableStateOf<String?>(null) }
  val nodes = mesh.topology
  val picked = nodes.firstOrNull { it.radioMac == selected }
  val labels = listOf(R.string.net_graph, R.string.net_table, R.string.net_map)

  Scaffold(topBar = { Header(R.string.tab_network) }) { inner ->
    LazyColumn(modifier = Modifier.padding(inner), contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 16.dp)) {
      item("summary") {
        val reachable = nodes.count { it.health != LinkHealth.LOST }
        val lost = nodes.size - reachable
        SubtleText(
            when {
              nodes.isEmpty() -> stringResource(R.string.net_none)
              lost == 0 -> pluralStringResource(R.plurals.net_summary, reachable, reachable)
              else -> pluralStringResource(R.plurals.net_summary_lost, reachable, reachable, lost)
            }
        )
      }
      item("views") {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
          labels.forEachIndexed { i, l ->
            SegmentedButton(
                selected = view == i,
                onClick = { view = i },
                shape = SegmentedButtonDefaults.itemShape(i, labels.size),
            ) {
              Text(stringResource(l))
            }
          }
        }
      }
      when (view) {
        0 -> item("graph") { GraphPane(mesh, nodes, selected) { selected = if (selected == it) null else it } }
        1 ->
            itemsIndexed(nodes, key = { _, n -> n.radioMac }) { i, n ->
              if (i == 0) TableHeader()
              TableRow(n, n.radioMac == selected) { selected = if (selected == n.radioMac) null else n.radioMac }
            }
        else -> item("map") { MapPane(nodes, mesh.links) }
      }
      if (picked != null && view != 2) item("detail") { NodeDetail(picked, nodes, mesh.links, onOpenNode) }
      item("hint") { if (nodes.isNotEmpty()) SubtleText(stringResource(R.string.net_hint)) }
    }
  }
}

internal fun healthColor(h: LinkHealth): Color =
    when (h) {
      LinkHealth.GOOD -> statusGreen
      LinkHealth.FAIR -> statusAmber
      LinkHealth.POOR -> statusRed
      LinkHealth.LOST -> statusGrey
    }

@Composable
private fun GraphPane(mesh: MeshController.State, nodes: List<MeshNode>, selected: String?, onPick: (String) -> Unit) {
  val measurer = rememberTextMeasurer()
  val onSurface = MaterialTheme.colorScheme.onSurface
  val muted = MaterialTheme.colorScheme.onSurfaceVariant
  val ground = MaterialTheme.colorScheme.surfaceContainer
  val selfColor = MaterialTheme.colorScheme.primary
  val onSelf = MaterialTheme.colorScheme.onPrimary
  val links = mesh.links
  // each node keeps its place while the mesh stays as it is: positions depend on the links, with the ids in a fixed order
  val ids = remember(nodes.map { it.radioMac }) { nodes.map { it.radioMac }.sorted() }
  val pts = remember(ids, links) { MeshLayout.place(ids, links.map { it.a to it.b }, MeshTopology.SELF) }
  val selfLabel = stringResource(R.string.net_you)
  val viaMesh = stringResource(R.string.net_via)

  Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).background(ground, RoundedCornerShape(12.dp))) {
    Canvas(
        Modifier.fillMaxWidth().aspectRatio(1f).pointerInput(nodes, pts) {
          detectTapGestures { tap ->
            val c = Offset(size.width / 2f, size.height / 2f)
            val half = size.width / 2f * 0.78f
            fun spot(n: MeshNode) = pts[n.radioMac]?.let { Offset(c.x + (it.x * half).toFloat(), c.y + (it.y * half).toFloat()) } ?: c
            val hit = nodes.minByOrNull { (spot(it) - tap).getDistance() }
            if (hit != null && (spot(hit) - tap).getDistance() < 56.dp.toPx()) onPick(hit.radioMac)
          }
        }
    ) {
      val c = Offset(size.width / 2f, size.height / 2f)
      val half = size.width / 2f * 0.78f
      fun at(id: String): Offset = pts[id]?.let { Offset(c.x + (it.x * half).toFloat(), c.y + (it.y * half).toFloat()) } ?: c
      val small = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = muted)
      val name = TextStyle(fontSize = 11.sp, color = onSurface)
      // links first, so the nodes sit on top of them; with a node picked, the links that are not its own fade back
      links.forEach { l ->
        val a = at(l.a)
        val b = at(l.b)
        val faded = selected != null && !l.touches(selected)
        val col = healthColor(l.health).copy(alpha = if (faded) 0.3f else 1f)
        drawLine(
            col, a, b,
            strokeWidth = (if (l.source == LinkSource.MEASURED) 3.5.dp else 2.5.dp).toPx(),
            pathEffect = if (l.source == LinkSource.INFERRED) PathEffect.dashPathEffect(floatArrayOf(14f, 10f)) else null,
        )
      }
      // a link is labelled with its speed: this phone's own, and the links of the node picked
      links.forEach { l ->
        val own = l.touches(MeshTopology.SELF) && l.source == LinkSource.MEASURED
        val label =
            when {
              own -> nodes.firstOrNull { it.radioMac == l.other(MeshTopology.SELF) }?.link?.let { MeshTopology.speedText(it.airKbps) } ?: ""
              selected == null || !l.touches(selected) -> ""
              l.source == LinkSource.INFERRED -> viaMesh
              else -> l.kbps?.let { MeshTopology.speedText(it) } ?: ""
            }
        if (label.isNotEmpty()) {
          val a = at(l.a)
          val b = at(l.b)
          // this phone's own links are labelled nearer the other end, so two labels do not meet beside this node
          val t = if (l.touches(MeshTopology.SELF)) 0.68f else 0.5f
          val from = if (l.a == MeshTopology.SELF) a else b
          val to = if (l.a == MeshTopology.SELF) b else a
          text(measurer, label, Offset(from.x + (to.x - from.x) * t, from.y + (to.y - from.y) * t), small, centered = true, backing = ground)
        }
      }
      nodes.forEach { n ->
        val o = at(n.radioMac)
        val r = (if (n.radioMac == selected) 17.dp else 13.dp).toPx()
        drawCircle(healthColor(n.health), r, o)
        if (n.radioMac == selected) drawCircle(onSurface, r + 3.dp.toPx(), o, style = Stroke(2.dp.toPx()))
        // the name goes beside its circle, on the side away from the middle, so it rarely sits on a link
        val label = n.name + (if (n.isGateway) " ★" else "") + (if (n.health == LinkHealth.LOST) " · " + MeshTopology.agoText(n.silentMs) else "")
        if (o.x >= c.x) text(measurer, label, Offset(o.x + r + 8.dp.toPx(), o.y), name, centered = false, beside = true)
        else text(measurer, label, Offset(o.x - r - 8.dp.toPx(), o.y), name, centered = false, leftOf = true, beside = true)
      }
      drawCircle(selfColor, 20.dp.toPx(), c)
      val inside = measurer.measure(selfLabel, TextStyle(fontSize = 11.sp, color = onSelf), maxLines = 1)
      drawText(inside, topLeft = Offset(c.x - inside.size.width / 2f, c.y - inside.size.height / 2f))
    }
  }
}

private fun DrawScope.text(
    measurer: androidx.compose.ui.text.TextMeasurer,
    s: String,
    at: Offset,
    style: TextStyle,
    centered: Boolean,
    backing: Color? = null,
    /** Put the label to the left of [at] (ending there) instead of starting there, centred vertically on it. */
    leftOf: Boolean = false,
    beside: Boolean = false,
) {
  val layout = measurer.measure(s, style, maxLines = 1)
  val x =
      when {
        leftOf -> (at.x - layout.size.width).coerceAtLeast(0f)
        centered -> (at.x - layout.size.width / 2f).coerceIn(0f, size.width - layout.size.width)
        else -> at.x.coerceAtMost(size.width - layout.size.width)
      }
  val y = if (backing != null || beside) at.y - layout.size.height / 2f else at.y // centred on its point
  val top = Offset(x, y.coerceIn(0f, size.height - layout.size.height))
  if (backing != null) drawRect(backing, top - Offset(4f, 2f), androidx.compose.ui.geometry.Size(layout.size.width + 8f, layout.size.height + 4f))
  drawText(layout, topLeft = top)
}

@Composable
private fun TableHeader() {
  Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
    val h = MaterialTheme.typography.labelSmall
    val c = MaterialTheme.colorScheme.onSurfaceVariant
    Text(stringResource(R.string.net_col_node), style = h, color = c, modifier = Modifier.weight(1f))
    Text(stringResource(R.string.net_col_hops), style = h, color = c, modifier = Modifier.size(width = 44.dp, height = 16.dp))
    Text(stringResource(R.string.net_col_link), style = h, color = c, modifier = Modifier.size(width = 84.dp, height = 16.dp))
    Text(stringResource(R.string.net_col_seen), style = h, color = c, modifier = Modifier.size(width = 52.dp, height = 16.dp))
  }
}

@Composable
private fun TableRow(n: MeshNode, selected: Boolean, onClick: () -> Unit) {
  Row(
      verticalAlignment = Alignment.CenterVertically,
      modifier =
          Modifier.fillMaxWidth()
              .background(if (selected) MaterialTheme.colorScheme.surfaceContainerHighest else Color.Transparent)
              .clickable(onClick = onClick)
              .padding(horizontal = 16.dp, vertical = 10.dp),
  ) {
    Box(Modifier.size(10.dp).background(healthColor(n.health), CircleShape))
    Spacer(Modifier.size(10.dp))
    Column(Modifier.weight(1f)) {
      Text(n.name + if (n.isGateway) "  ★" else "", style = MaterialTheme.typography.bodyMedium, maxLines = 1)
      n.address?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
    }
    val mono = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
    Text(if (n.hops > 1) "2+" else "1", style = mono, modifier = Modifier.size(width = 44.dp, height = 18.dp))
    Text(
        if (n.health == LinkHealth.LOST) "—" else n.link?.let { "MCS${it.mcs}" } ?: "·",
        style = mono,
        modifier = Modifier.size(width = 84.dp, height = 18.dp),
    )
    Text(MeshTopology.agoText(n.silentMs), style = mono, modifier = Modifier.size(width = 52.dp, height = 18.dp))
  }
}

@Composable
private fun NodeDetail(n: MeshNode, nodes: List<MeshNode>, links: List<MeshLink>, onOpen: () -> Unit) {
  val you = stringResource(R.string.net_you)
  fun nameOf(id: String) = if (id == MeshTopology.SELF) you else nodes.firstOrNull { it.radioMac == id }?.name ?: id
  val hears = links.filter { it.touches(n.radioMac) }.map { nameOf(it.other(n.radioMac)) }.sorted()
  val through = n.via?.let { v -> nodes.firstOrNull { it.radioMac.equals(v, ignoreCase = true) }?.name }
  Column(
      Modifier.fillMaxWidth().padding(16.dp).background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(12.dp)).padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    Text(n.name, style = MaterialTheme.typography.titleMedium)
    val health =
        when (n.health) {
          LinkHealth.GOOD -> R.string.net_h_good
          LinkHealth.FAIR -> R.string.net_h_fair
          LinkHealth.POOR -> R.string.net_h_poor
          LinkHealth.LOST -> R.string.net_h_lost
        }
    Text(stringResource(health), color = healthColor(n.health), style = MaterialTheme.typography.bodyMedium)
    DetailLine(R.string.net_d_address, n.address ?: stringResource(R.string.net_d_unknown))
    DetailLine(
        R.string.net_d_path,
        when {
          n.hops <= 1 -> stringResource(R.string.net_d_direct)
          through != null -> stringResource(R.string.net_d_via, through)
          else -> stringResource(R.string.net_d_through)
        },
    )
    DetailLine(R.string.net_d_hears, if (hears.isEmpty()) stringResource(R.string.net_d_hears_none) else hears.joinToString(", "))
    n.link?.takeIf { n.health != LinkHealth.LOST }?.let { l ->
      DetailLine(R.string.net_d_speed, MeshTopology.linkText(l))
      l.deliveryPercent?.let { DetailLine(R.string.net_d_delivery, "$it%") }
    }
    DetailLine(R.string.net_d_heard, MeshTopology.agoText(n.silentMs))
    n.position?.let { DetailLine(R.string.net_d_position, "%.5f, %.5f".format(java.util.Locale.US, it.latitude, it.longitude)) }
    if (n.address != null)
        Text(
            stringResource(R.string.net_open_web),
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.clickable(onClick = onOpen).padding(top = 6.dp),
        )
  }
}

@Composable
private fun DetailLine(label: Int, value: String) {
  Row {
    Text(stringResource(label), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(width = 88.dp, height = 18.dp))
    Text(value, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
  }
}

/** The map: nodes at the positions they publish, north up, with a scale bar. No map tiles; a plot of where everyone is. */
@Composable
private fun MapPane(nodes: List<MeshNode>, links: List<MeshLink>) {
  val measurer = rememberTextMeasurer()
  val onSurface = MaterialTheme.colorScheme.onSurface
  val muted = MaterialTheme.colorScheme.onSurfaceVariant
  val ground = MaterialTheme.colorScheme.surfaceContainer
  val grid = MaterialTheme.colorScheme.outlineVariant
  val selfColor = MaterialTheme.colorScheme.primary
  val self = NodePosition.current()
  val plot = remember(self, nodes) { MeshLayout.map(self, nodes.map { it.position }) }
  val youLabel = stringResource(R.string.net_you)
  val north = stringResource(R.string.net_north)

  if (plot == null) {
    SubtleText(stringResource(R.string.net_map_empty))
    return
  }
  val shown = nodes.count { it.position != null }
  SubtleText(stringResource(R.string.net_map_count, shown, nodes.size))
  Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).background(ground, RoundedCornerShape(12.dp))) {
    Canvas(Modifier.fillMaxWidth().aspectRatio(1f)) {
      val half = size.width / 2f
      val c = Offset(half, size.height / 2f)
      fun at(p: MeshLayout.Pt) = Offset(c.x + (p.x * half).toFloat(), c.y + (p.y * half).toFloat())
      for (g in -2..2) { // a faint grid
        drawLine(grid, Offset(c.x + g * half / 2.5f, 0f), Offset(c.x + g * half / 2.5f, size.height), 1f)
        drawLine(grid, Offset(0f, c.y + g * half / 2.5f), Offset(size.width, c.y + g * half / 2.5f), 1f)
      }
      val name = TextStyle(fontSize = 11.sp, color = onSurface)
      // every link whose two ends both have a position
      fun spot(id: String): MeshLayout.Pt? =
          if (id == MeshTopology.SELF) plot.self else nodes.indexOfFirst { it.radioMac == id }.takeIf { it >= 0 }?.let { plot.nodes[it] }
      links.forEach { l ->
        val a = spot(l.a) ?: return@forEach
        val b = spot(l.b) ?: return@forEach
        drawLine(healthColor(l.health), at(a), at(b), strokeWidth = 2.dp.toPx(), pathEffect = if (l.source == LinkSource.INFERRED) PathEffect.dashPathEffect(floatArrayOf(12f, 9f)) else null)
      }
      nodes.forEachIndexed { i, n ->
        val p = plot.nodes[i] ?: return@forEachIndexed
        val o = at(p)
        drawCircle(healthColor(n.health), 9.dp.toPx(), o)
        text(measurer, n.name, Offset(o.x, o.y + 12.dp.toPx()), name, centered = true)
      }
      plot.self?.let {
        val o = at(it)
        drawCircle(selfColor, 11.dp.toPx(), o)
        text(measurer, youLabel, Offset(o.x, o.y + 14.dp.toPx()), name, centered = true)
      }
      // scale bar and north arrow
      val bar = (plot.scaleShare * size.width).toFloat()
      val y = size.height - 18.dp.toPx()
      drawLine(muted, Offset(14.dp.toPx(), y), Offset(14.dp.toPx() + bar, y), 2.dp.toPx())
      text(measurer, MeshLayout.distanceText(plot.scaleMeters), Offset(14.dp.toPx(), y - 16.dp.toPx()), TextStyle(fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = muted), centered = false)
      text(measurer, north, Offset(size.width - 28.dp.toPx(), 10.dp.toPx()), TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = muted), centered = false)
    }
  }
}
