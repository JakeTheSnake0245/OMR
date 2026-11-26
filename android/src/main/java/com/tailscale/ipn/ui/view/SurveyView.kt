// SPDX-License-Identifier: GPL-2.0-or-later

package com.tailscale.ipn.ui.view

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.openmanet.halow.HaLow
import com.openmanet.halow.HaLowProfiles
import com.openmanet.halow.MeshController
import com.openmanet.halow.core.mesh.SurveyAnalysis
import com.tailscale.ipn.R
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The survey: the radio listens on each channel in turn and the screen says what it heard, to answer "why can't I find any
 * peers". The mesh pauses while it listens (about 40 seconds) and is started again afterwards whatever happens. Nothing is
 * transmitted.
 */
@Composable
fun SurveyView(onBack: () -> Unit) {
  val scope = rememberCoroutineScope()
  val profiles by HaLowProfiles.profilesFlow.collectAsState()
  val activeId by HaLowProfiles.activeFlow.collectAsState()
  val active = profiles.firstOrNull { it.id == activeId }
  val radio by HaLow.ui.collectAsState()
  var phase by rememberSaveable { mutableIntStateOf(0) } // 0 ready, 1 listening, 2 done, 3 failed
  var done by remember { mutableIntStateOf(0) }
  var total by remember { mutableIntStateOf(1) }
  var channel by remember { mutableIntStateOf(0) }
  var scans by remember { mutableStateOf<List<SurveyAnalysis.ChannelScan>>(emptyList()) }
  var applied by rememberSaveable { mutableStateOf(false) }
  val radioReady = radio.phase == HaLow.Phase.RUNNING

  Scaffold(topBar = { Header(R.string.survey_title, onBack = onBack) }) { inner ->
    Column(
        Modifier.padding(inner).verticalScroll(rememberScrollState()).padding(16.dp).fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(stringResource(R.string.survey_intro))
      when {
        active == null -> Text(stringResource(R.string.survey_no_network), color = MaterialTheme.colorScheme.error)
        phase == 1 -> {
          Text(stringResource(R.string.survey_listening, channel, done, total), style = MaterialTheme.typography.titleMedium)
          LinearProgressIndicator(progress = { done / total.toFloat() }, modifier = Modifier.fillMaxWidth())
          Text(stringResource(R.string.survey_pause_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        else -> {
          Button(
              enabled = radioReady,
              modifier = Modifier.fillMaxWidth(),
              onClick = {
                applied = false
                phase = 1
                done = 0
                scope.launch {
                  var result: List<SurveyAnalysis.ChannelScan>? = null
                  try {
                    MeshController.stop()
                    delay(2000) // the mesh lets go of the radio
                    result = HaLow.survey(active.country, active.opBwMhz, 2500) { n, all, ch -> done = n; total = all; channel = ch }
                  } finally {
                    // the mesh comes back whatever happened, even if this screen was left
                    withContext(NonCancellable) { MeshController.start() }
                  }
                  if (result != null) { scans = result; phase = 2 } else phase = 3
                }
              },
          ) { Text(stringResource(if (phase == 0) R.string.survey_start else R.string.survey_again)) }
          if (!radioReady) Text(stringResource(R.string.survey_radio_first), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
          if (phase == 0) Text(stringResource(R.string.survey_pause_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
      }
      if (phase == 3) Text(stringResource(R.string.survey_failed), color = MaterialTheme.colorScheme.error)
      if (phase == 2 && active != null) {
        val finding = SurveyAnalysis.diagnose(scans, active.meshId, active.channel)
        FindingCard(finding, active.meshId, active.channel)
        if (finding is SurveyAnalysis.Finding.Elsewhere) {
          val n = finding.network
          if (applied) Text(stringResource(R.string.survey_applied, n.channel), color = statusGreen)
          else
              Button(
                  modifier = Modifier.fillMaxWidth(),
                  onClick = {
                    val p = active.copy(channel = n.channel)
                    if (p.validate().isEmpty()) {
                      HaLowProfiles.save(p)
                      MeshController.applyProfileChange()
                      applied = true
                    }
                  },
              ) { Text(stringResource(R.string.survey_use_channel, n.channel)) }
        }
        // a node close by is also heard on the channels beside its own: when the network was found on its own channel,
        // those leaked copies are not listed as networks
        val nets =
            SurveyAnalysis.networks(scans, active.channel).filter {
              finding !is SurveyAnalysis.Finding.OnYourChannel || it.meshId != active.meshId || it.channel == active.channel
            }
        if (nets.isNotEmpty()) {
          Text(stringResource(R.string.survey_heard), style = MaterialTheme.typography.titleSmall)
          Text(stringResource(R.string.survey_spill_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
          Column(Modifier.clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainer).padding(horizontal = 14.dp, vertical = 6.dp)) {
            nets.forEach { n ->
              Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(n.meshId, style = MaterialTheme.typography.bodyMedium)
                Text(
                    stringResource(R.string.survey_row, n.channel, n.nodes, n.strongestRssi),
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun FindingCard(f: SurveyAnalysis.Finding, meshId: String, channel: Int) {
  val (title, body, ok) =
      when (f) {
        is SurveyAnalysis.Finding.OnYourChannel ->
            Triple(
                stringResource(R.string.survey_f_here, meshId, f.network.channel),
                stringResource(R.string.survey_f_here_body, f.network.nodes, f.network.strongestRssi),
                true,
            )
        is SurveyAnalysis.Finding.Elsewhere ->
            Triple(
                stringResource(R.string.survey_f_else, meshId, f.network.channel),
                stringResource(R.string.survey_f_else_body, channel, f.network.nodes, f.network.strongestRssi),
                false,
            )
        is SurveyAnalysis.Finding.OthersOnly ->
            Triple(stringResource(R.string.survey_f_others, meshId), stringResource(R.string.survey_f_others_body), false)
        is SurveyAnalysis.Finding.ActivityOnly ->
            Triple(
                stringResource(R.string.survey_f_activity),
                stringResource(R.string.survey_f_activity_body, f.channels.joinToString(", ")),
                false,
            )
        SurveyAnalysis.Finding.Nothing ->
            Triple(stringResource(R.string.survey_f_nothing), stringResource(R.string.survey_f_nothing_body), false)
      }
  Column(
      Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainer).padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    Text(title, style = MaterialTheme.typography.titleMedium, color = if (ok) statusGreen else statusAmber)
    Text(body, style = MaterialTheme.typography.bodyMedium)
  }
}
