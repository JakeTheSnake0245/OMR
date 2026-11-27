// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow

import android.content.Context
import com.openmanet.halow.core.mesh.MeshLinkStatus.Kind
import com.tailscale.ipn.R

/**
 * The mesh's state in plain words for the person holding the phone, instead of the radio's own vocabulary ("beaconing").
 * It reads [MeshController.State.kind] (see MeshLinkStatus) so the Radio settings page, the Mesh page and the dashboard all say
 * the same thing: whether the phone is off, starting up, looking for other nodes, can't find any, or connected (to how many).
 */
object MeshStatusText {
  /** A sentence-sized [headline] and, where it helps, a [detail] that says what to do or what the address is. */
  class Text(val headline: String, val detail: String?)

  fun describe(context: Context, st: MeshController.State): Text {
    val res = context.resources
    val network = st.profile.orEmpty()
    return when (st.kind) {
      Kind.OFF -> Text(res.getString(R.string.mesh_st_off), res.getString(R.string.mesh_st_off_detail))
      Kind.FAILED -> Text(res.getString(R.string.mesh_st_failed), st.detail)
      Kind.STARTING ->
          Text(res.getString(R.string.mesh_st_starting), res.getString(R.string.mesh_st_starting_detail, network))
      Kind.LOOKING ->
          Text(res.getString(R.string.mesh_st_looking), res.getString(R.string.mesh_st_looking_detail, network))
      Kind.NO_PEERS ->
          Text(res.getString(R.string.mesh_st_no_peers), res.getString(R.string.mesh_st_no_peers_detail, network))
      Kind.LINKING ->
          Text(res.getString(R.string.mesh_st_linking), res.getString(R.string.mesh_st_linking_detail))
      Kind.GETTING_ADDRESS ->
          Text(
              res.getQuantityString(R.plurals.mesh_st_getting_address, st.nodes, st.nodes),
              res.getString(R.string.mesh_st_getting_address_detail),
          )
      Kind.CONNECTED ->
          Text(
              res.getQuantityString(R.plurals.mesh_st_connected, st.nodes, st.nodes),
              st.address?.let { res.getString(R.string.mesh_st_connected_detail, it) },
          )
      Kind.CONNECTED_OWN_ADDRESS ->
          Text(
              res.getQuantityString(R.plurals.mesh_st_connected, st.nodes, st.nodes),
              st.address?.let { res.getString(R.string.mesh_st_own_address_detail, it) },
          )
    }
  }

  /** The dashboard tile: one short word for the state, and a short line under it. */
  fun tile(context: Context, st: MeshController.State): Text {
    val res = context.resources
    val nodes = res.getQuantityString(R.plurals.mesh_tile_nodes, st.nodes, st.nodes)
    return when (st.kind) {
      Kind.OFF -> Text(res.getString(R.string.mesh_tile_off), null)
      Kind.FAILED -> Text(res.getString(R.string.mesh_tile_failed), st.detail)
      Kind.STARTING -> Text(res.getString(R.string.mesh_tile_starting), res.getString(R.string.mesh_tile_starting_detail))
      Kind.LOOKING -> Text(res.getString(R.string.mesh_tile_looking), res.getString(R.string.mesh_tile_looking_detail))
      Kind.NO_PEERS -> Text(res.getString(R.string.mesh_tile_no_peers), res.getString(R.string.mesh_tile_no_peers_detail))
      Kind.LINKING -> Text(res.getString(R.string.mesh_tile_linking), res.getString(R.string.mesh_tile_linking_detail))
      Kind.GETTING_ADDRESS -> Text(res.getString(R.string.mesh_tile_linking), "$nodes · ${res.getString(R.string.mesh_tile_getting_address)}")
      // (how many nodes is in the strip on every screen and in the summary above the tiles: not repeated in the tile)
      Kind.CONNECTED -> Text(res.getString(R.string.mesh_tile_connected), st.address)
      Kind.CONNECTED_OWN_ADDRESS ->
          Text(
              res.getString(R.string.mesh_tile_connected),
              listOfNotNull(st.address, res.getString(R.string.dash_mesh_self_assigned), nodes).joinToString(" · "),
          )
    }
  }
}
