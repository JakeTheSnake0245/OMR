// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow

import com.tailscale.ipn.mesh.MeshRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/**
 * The mesh as the status strip and the Network tab show it, whichever way this phone is on it: through the LongWave dongle
 * ([MeshController], the phone is a node) or through a Wi-Fi or Ethernet link to an OpenMANET node ([ClientMesh], the phone is
 * its client). The screens read one state and do not need to know which.
 */
object MeshNow {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

  val state: StateFlow<MeshController.State> =
      combine(MeshRouter.status, MeshController.state, ClientMesh.state) { link, longwave, client ->
            if (link.linkMode == MeshRouter.LinkMode.LONGWAVE) longwave else client
          }
          .stateIn(scope, SharingStarted.Eagerly, MeshController.State())
}
