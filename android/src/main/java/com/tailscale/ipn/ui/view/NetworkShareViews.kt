// SPDX-License-Identifier: GPL-2.0-or-later

package com.tailscale.ipn.ui.view

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.openmanet.halow.NetworkInvite
import com.openmanet.halow.core.profile.MeshProfile
import com.openmanet.halow.core.profile.NetworkShare
import com.tailscale.ipn.R

/** A QR code as a bitmap: dark on light, whatever the app's theme is, because scanners expect that. */
internal fun qrBitmap(text: String, px: Int = 600): Bitmap {
  val hints = mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 1)
  val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, px, px, hints)
  val pixels = IntArray(px * px) { i -> if (m.get(i % px, i / px)) AndroidColor.BLACK else AndroidColor.WHITE }
  return Bitmap.createBitmap(pixels, px, px, Bitmap.Config.ARGB_8888)
}

/** Shows the QR that lets another phone join this network. It holds the password, so it is only shown when asked for. */
@Composable
fun ShareNetworkDialog(profile: MeshProfile, password: String, onDismiss: () -> Unit) {
  val bitmap = remember(profile.id, password) { qrBitmap(NetworkShare.encode(profile, password)) }
  AlertDialog(
      onDismissRequest = onDismiss,
      title = { Text(stringResource(R.string.share_title, profile.name)) },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
          Image(
              bitmap = bitmap.asImageBitmap(),
              contentDescription = stringResource(R.string.share_qr_desc),
              modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Color.White).padding(8.dp),
          )
          Text(stringResource(R.string.share_how), style = MaterialTheme.typography.bodyMedium)
          Text(
              stringResource(R.string.share_warning),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.error,
          )
        }
      },
      confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.share_hide)) } },
  )
}

/** Asks before joining a network from a link or QR; says what is wrong with one that cannot be used. */
@Composable
fun NetworkInviteDialog() {
  val pending by NetworkInvite.pending.collectAsState()
  var error by remember { mutableStateOf<String?>(null) }
  when (val r = pending) {
    null -> {}
    is NetworkShare.Result.Invalid ->
        AlertDialog(
            onDismissRequest = { NetworkInvite.dismiss() },
            title = { Text(stringResource(R.string.invite_bad_title)) },
            text = { Text(r.reason) },
            confirmButton = { TextButton(onClick = { NetworkInvite.dismiss() }) { Text(stringResource(R.string.invite_ok)) } },
        )
    is NetworkShare.Result.Network -> {
      val p = r.profile
      AlertDialog(
          onDismissRequest = { NetworkInvite.dismiss(); error = null },
          title = { Text(stringResource(R.string.invite_title, p.name)) },
          text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
              Text(stringResource(R.string.invite_detail, p.meshId, p.country, p.channel, p.opBwMhz))
              Text(stringResource(R.string.invite_note), style = MaterialTheme.typography.bodySmall)
              error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
          },
          confirmButton = {
            TextButton(onClick = { error = NetworkInvite.accept() }) { Text(stringResource(R.string.invite_join)) }
          },
          dismissButton = {
            TextButton(onClick = { NetworkInvite.dismiss(); error = null }) { Text(stringResource(R.string.invite_cancel)) }
          },
      )
    }
    else -> {}
  }
}
