// SPDX-License-Identifier: GPL-2.0-or-later

package com.tailscale.ipn.ui.view

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.openmanet.halow.HaLowLog
import com.openmanet.halow.Node
import com.openmanet.halow.NodeProxyHost
import com.openmanet.halow.NodeStore
import com.tailscale.ipn.R
import com.tailscale.ipn.mesh.MeshRouter
import com.tailscale.ipn.ui.theme.listItem
import com.tailscale.ipn.ui.util.Lists
import java.util.UUID

/**
 * The "Node web GUI" page: a saved list of OpenMANET nodes (Heltec HT-HD01 etc.). Opening one shows
 * that node's own web interface inside the app, over the mesh link (see [HaLowNodeWebView]).
 */
@Composable
fun HaLowNodesView(onBack: () -> Unit, onOpen: (String) -> Unit) {
  val context = LocalContext.current
  val nodes = remember { mutableStateListOf<Node>().apply { addAll(NodeStore.list(context)) } }
  val mesh by MeshRouter.status.collectAsState()
  var editing by remember { mutableStateOf<Node?>(null) }
  var isNew by remember { mutableStateOf(false) }

  fun persist() = NodeStore.save(context, nodes.toList())

  Scaffold(topBar = { Header(R.string.halow_nodes_title, onBack = onBack) }) { innerPadding ->
    LazyColumn(modifier = Modifier.padding(innerPadding)) {
      item("link") {
        Lists.MutedHeader(stringResource(R.string.halow_nodes_link_header))
        StatusRow(
            stringResource(R.string.halow_nodes_link),
            if (mesh.linkUp) mesh.linkDetail else stringResource(R.string.halow_nodes_no_link),
            if (mesh.linkUp) statusGreen else statusAmber,
        )
        SubtleText(stringResource(R.string.halow_nodes_help))
      }
      item("nodes-header") {
        Lists.SectionDivider()
        Lists.MutedHeader(stringResource(R.string.halow_nodes_header))
      }
      items(nodes.toList(), key = { it.id }) { n ->
        ListItem(
            colors = MaterialTheme.colorScheme.listItem,
            headlineContent = { Text(n.name, style = MaterialTheme.typography.bodyMedium) },
            supportingContent = {
              Text(
                  n.url + if (n.https && n.allowSelfSigned) "  ·  self-signed OK" else "",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            },
            trailingContent = {
              TextButton(
                  onClick = {
                    editing = n
                    isNew = false
                  }
              ) {
                Text(stringResource(R.string.halow_edit))
              }
            },
            modifier = Modifier.clickable { onOpen(n.id) },
        )
      }
      item("add") {
        ButtonRow {
          Button(
              onClick = {
                editing = Node(id = UUID.randomUUID().toString(), name = "", host = "10.41.0.")
                isNew = true
              }
          ) {
            Text(stringResource(R.string.halow_nodes_add))
          }
        }
      }
    }
  }

  editing?.let { start ->
    var name by remember(start.id) { mutableStateOf(start.name) }
    var host by remember(start.id) { mutableStateOf(start.host) }
    var https by remember(start.id) { mutableStateOf(start.https) }
    var port by remember(start.id) { mutableStateOf(start.port.toString()) }
    var selfSigned by remember(start.id) { mutableStateOf(start.allowSelfSigned) }
    var error by remember(start.id) { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = { editing = null },
        title = {
          Text(stringResource(if (isNew) R.string.halow_nodes_add else R.string.halow_edit))
        },
        text = {
          Column {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.halow_nodes_name)) },
                singleLine = true,
            )
            OutlinedTextField(
                value = host,
                onValueChange = { host = it.trim() },
                label = { Text(stringResource(R.string.halow_nodes_host)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            Row(modifier = Modifier.padding(vertical = 8.dp)) {
              FilterChip(
                  selected = !https,
                  onClick = {
                    https = false
                    if (port == "443") port = "80"
                  },
                  label = { Text("HTTP") },
                  modifier = Modifier.padding(end = 8.dp),
              )
              FilterChip(
                  selected = https,
                  onClick = {
                    https = true
                    if (port == "80") port = "443"
                  },
                  label = { Text("HTTPS") },
              )
            }
            OutlinedTextField(
                value = port,
                onValueChange = { port = it.filter(Char::isDigit).take(5) },
                label = { Text(stringResource(R.string.halow_nodes_port)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            if (https) {
              Row(modifier = Modifier.padding(top = 8.dp)) {
                FilterChip(
                    selected = selfSigned,
                    onClick = { selfSigned = !selfSigned },
                    label = { Text(stringResource(R.string.halow_nodes_selfsigned)) },
                )
              }
            }
            error?.let { ErrorText(it) }
          }
        },
        confirmButton = {
          TextButton(
              onClick = {
                val p = port.toIntOrNull() ?: 0
                val problem = Node.validate(name, host, p)
                if (problem != null) {
                  error = problem
                } else {
                  val n =
                      start.copy(
                          name = name.trim(),
                          host = host,
                          https = https,
                          port = p,
                          allowSelfSigned = https && selfSigned,
                      )
                  val i = nodes.indexOfFirst { it.id == n.id }
                  if (i >= 0) nodes[i] = n else nodes.add(n)
                  persist()
                  editing = null
                }
              }
          ) {
            Text(stringResource(R.string.save))
          }
        },
        dismissButton = {
          Row {
            if (!isNew) {
              TextButton(
                  onClick = {
                    nodes.removeAll { it.id == start.id }
                    persist()
                    editing = null
                  }
              ) {
                Text(stringResource(R.string.halow_delete), color = MaterialTheme.colorScheme.error)
              }
            }
            TextButton(onClick = { editing = null }) { Text(stringResource(R.string.cancel)) }
          }
        },
    )
  }
}

/**
 * Shows one node's web GUI. The WebView only ever talks to the loopback proxy ([NodeProxyHost]),
 * which forwards to that node over the mesh link. Cookies are shared by every loopback port, so
 * they are wiped on entry and exit to keep one node's session from ever being offered to another.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun HaLowNodeWebView(nodeId: String, onBack: () -> Unit) {
  val context = LocalContext.current
  val node = remember(nodeId) { NodeStore.find(context, nodeId) }

  if (node == null) {
    Scaffold(topBar = { Header(R.string.halow_nodes_title, onBack = onBack) }) { inner ->
      Column(Modifier.padding(inner)) { ErrorText(stringResource(R.string.halow_nodes_missing)) }
    }
    return
  }

  val session = remember(nodeId) { NodeProxyHost.open(node) }
  var webView by remember { mutableStateOf<WebView?>(null) }
  var title by remember { mutableStateOf(node.name) }
  var loading by remember { mutableStateOf(true) }

  DisposableEffect(nodeId) {
    CookieManager.getInstance().removeAllCookies(null)
    onDispose {
      webView?.destroy()
      CookieManager.getInstance().removeAllCookies(null)
      CookieManager.getInstance().flush()
      NodeProxyHost.close()
    }
  }

  BackHandler(enabled = webView?.canGoBack() == true) { webView?.goBack() }

  Scaffold(
      topBar = {
        Header(
            title = {
              Text(
                  title,
                  style = MaterialTheme.typography.titleLarge,
                  color = MaterialTheme.colorScheme.onSurface,
              )
            },
            actions = {
              TextButton(onClick = { webView?.reload() }) {
                Text(stringResource(R.string.halow_reload))
              }
            },
            onBack = onBack,
        )
      }
  ) { inner ->
    Column(Modifier.padding(inner).fillMaxSize()) {
      if (!session.viaMesh) SubtleText(stringResource(R.string.halow_nodes_default_net))
      if (loading) SubtleText(stringResource(R.string.halow_nodes_loading, node.url))
      AndroidView(
          modifier = Modifier.fillMaxSize(),
          factory = { ctx ->
            WebView(ctx).apply {
              settings.javaScriptEnabled = true // LuCI needs it
              settings.domStorageEnabled = true
              settings.allowFileAccess = false
              settings.allowContentAccess = false
              settings.javaScriptCanOpenWindowsAutomatically = false
              settings.setSupportMultipleWindows(false)
              settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
              settings.cacheMode = WebSettings.LOAD_NO_CACHE
              settings.builtInZoomControls = true
              settings.displayZoomControls = false
              settings.useWideViewPort = true
              settings.loadWithOverviewMode = true
              webViewClient =
                  object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView,
                        request: WebResourceRequest,
                    ): Boolean {
                      // Stay on this node's loopback origin; never wander off to other hosts/apps.
                      val u = request.url
                      val ok = u.host == "127.0.0.1" && u.port == session.proxy.port
                      if (!ok) HaLowLog.line("nodegui: blocked navigation to ${u.host}")
                      return !ok
                    }

                    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                      loading = true
                    }

                    override fun onPageFinished(view: WebView, url: String?) {
                      loading = false
                      view.title?.takeIf { it.isNotBlank() }?.let { title = it }
                    }
                  }
              webView = this
              loadUrl(session.proxy.entryUrl)
            }
          },
      )
    }
  }
}
