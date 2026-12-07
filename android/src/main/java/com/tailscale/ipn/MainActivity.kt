// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package com.tailscale.ipn

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.VpnService
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.tailscale.ipn.ui.dataSource.LoginActionsDataSourceImpl
import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.IpnState
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
  private val app by lazy { App.get() }
  private lateinit var status: TextView
  private lateinit var offlineWarning: TextView
  private lateinit var details: TextView
  private lateinit var qr: ImageView
  private lateinit var action: Button
  private lateinit var logoutAction: Button
  private lateinit var vpnSwitch: Switch
  private lateinit var peersView: TextView
  private var qrUrl: String? = null
  private var waitingForPermission = false
  private var mayRequestPermission = true
  private var vpnStarted = false
  private var loginRequested = false
  private var loginFailed = false
  private var loginTimeout: Job? = null
  private var loggedOutHere = false
  private var loggingOut = false
  private var logoutFailed = false

  private val vpnPermission =
      registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        waitingForPermission = false
        if (VpnService.prepare(this) != null) app.setLiteVpnEnabled(false)
        render()
      }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    waitingForPermission = savedInstanceState?.getBoolean("waitingForPermission") ?: false
    mayRequestPermission = savedInstanceState?.getBoolean("mayRequestPermission") ?: true
    loggedOutHere = savedInstanceState?.getBoolean("loggedOutHere") ?: false
    buildScreen()
    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.RESUMED) {
        launch {
          combine(
                  app.liteSession.snapshot,
                  app.liteSession.vpnActive,
                  NetworkChangeCallback.networkAvailable,
                  app.liteVpnEnabled,
              ) { _, _, _, _ ->
                Unit
              }
              .collect { render() }
        }
        launch {
          app.liteSession.snapshot
              .map { it.state.hasLiteSession() }
              .distinctUntilChanged()
              .collectLatest { signedIn ->
                renderPeers(emptyList())
                if (signedIn) {
                  app.watchLitePeers().collect { renderPeers(it.values) }
                }
              }
        }
      }
    }
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    outState.putBoolean("waitingForPermission", waitingForPermission)
    outState.putBoolean("mayRequestPermission", mayRequestPermission)
    outState.putBoolean("loggedOutHere", loggedOutHere)
  }

  private fun render() {
    val (state, url, self) = app.liteSession.snapshot.value
    val signedIn = state.hasLiteSession()
    vpnSwitch.visibility = if (signedIn) View.VISIBLE else View.GONE
    vpnSwitch.isEnabled = !waitingForPermission && !loggingOut
    vpnSwitch.isChecked = app.liteVpnEnabled.value
    logoutAction.visibility = if (signedIn) View.VISIBLE else View.GONE
    logoutAction.isEnabled = !loggingOut
    details.text = ""
    showQr(if (state == Ipn.State.NeedsLogin) url else null)
    offlineWarning.visibility =
        if (liteShowsOfflineWarning(state, NetworkChangeCallback.networkAvailable.value))
            View.VISIBLE
        else View.GONE

    if (signedIn) {
      loginRequested = false
      loginFailed = false
      loginTimeout?.cancel()
      details.text = deviceDetails(self)
      action.visibility = View.GONE
      if (!app.liteVpnEnabled.value) {
        vpnStarted = false
        status.setText(if (logoutFailed) R.string.logout_failed else R.string.not_connected)
        return
      }
      val permission = VpnService.prepare(this)
      if (permission != null) {
        vpnStarted = false
        status.setText(if (logoutFailed) R.string.logout_failed else R.string.vpn_permission_needed)
        if (mayRequestPermission && !waitingForPermission && !loggingOut) {
          requestVpnPermission(permission)
        }
        return
      }
      if (!vpnStarted && !loggingOut) {
        vpnStarted = true
        app.startVPN()
      }
      status.setText(
          if (logoutFailed) R.string.logout_failed
          else liteStatusMessage(state, app.liteSession.vpnActive.value),
      )
    } else if (state == Ipn.State.NeedsLogin) {
      vpnStarted = false
      status.setText(
          when {
            url != null -> R.string.lite_scan_qr
            loginFailed -> R.string.lite_qr_retry
            loggedOutHere -> R.string.please_login
            else -> R.string.lite_waiting_for_qr
          },
      )
      if (url != null) {
        loginTimeout?.cancel()
        details.text = url
        action.visibility = View.GONE
      } else if (loginFailed || loggedOutHere) {
        showAction(R.string.lite_sign_in) { startLogin() }
      } else if (!loginRequested && !loggingOut) {
        startLogin()
      } else {
        action.visibility = View.GONE
      }
    } else {
      status.setText(liteStatusMessage(state, false))
      action.visibility = View.GONE
    }
  }

  private fun requestVpnPermission(permission: Intent) {
    mayRequestPermission = false
    waitingForPermission = true
    try {
      vpnPermission.launch(permission)
    } catch (_: ActivityNotFoundException) {
      waitingForPermission = false
      app.setLiteVpnEnabled(false)
    }
  }

  private fun startLogin() {
    loginRequested = true
    loggedOutHere = false
    loginFailed = false
    status.setText(R.string.lite_waiting_for_qr)
    action.visibility = View.GONE
    LoginActionsDataSourceImpl(startForegroundService = false).login(app.applicationScope) { result
      ->
      if (result.isFailure) {
        lifecycleScope.launch { handleLoginTimeout() }
      }
    }
    loginTimeout?.cancel()
    loginTimeout = lifecycleScope.launch {
      delay(25_000)
      handleLoginTimeout()
    }
  }

  private fun handleLoginTimeout() {
    val (state, url) = app.liteSession.snapshot.value
    if (state == Ipn.State.NeedsLogin && url == null) {
      loginFailed = true
      render()
    }
  }

  private fun logout() {
    loggingOut = true
    logoutFailed = false
    loggedOutHere = true
    action.isEnabled = false
    logoutAction.isEnabled = false
    Client(app.applicationScope).logout { result ->
      if (result.isSuccess) {
        app.rememberVpnSession(false)
        app.liteSession.clearLoginUrl()
        app.stopService(Intent(app, IPNService::class.java))
      }
      lifecycleScope.launch {
        loggingOut = false
        logoutFailed = result.isFailure
        loggedOutHere = result.isSuccess
        render()
      }
    }
  }

  private fun showQr(url: String?) {
    if (qrUrl != url) {
      qrUrl = url
      qr.setImageBitmap(url?.let(::qrBitmap))
    }
    qr.visibility = if (url == null) View.GONE else View.VISIBLE
  }

  private fun qrBitmap(url: String): Bitmap {
    val size = 320
    val matrix = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, size, size)
    val pixels =
        IntArray(size * size) { index ->
          if (matrix[index % size, index / size]) Color.BLACK else Color.WHITE
        }
    return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
  }

  private fun showAction(label: Int, enabled: Boolean = true, onClick: () -> Unit) {
    action.setText(label)
    action.isEnabled = enabled
    action.setOnClickListener { onClick() }
    action.visibility = View.VISIBLE
  }

  private fun renderPeers(peers: Collection<LitePeer>) {
    peersView.visibility = if (peers.isEmpty()) View.GONE else View.VISIBLE
    peersView.text =
        peers
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
            .joinToString("\n") { getString(R.string.lite_peer_row, it.name, it.address) }
            .let { if (it.isEmpty()) it else getString(R.string.lite_peer_list, it) }
  }

  private fun buildScreen() {
    val content =
        LinearLayout(this).apply {
          gravity = Gravity.CENTER_HORIZONTAL
          orientation = LinearLayout.VERTICAL
          setPadding(dp(16), dp(24), dp(16), dp(24))
        }
    status =
        TextView(this).apply {
          gravity = Gravity.CENTER
          textSize = 24f
          setText(R.string.lite_starting)
        }
    offlineWarning =
        TextView(this).apply {
          gravity = Gravity.CENTER
          textSize = 17f
          accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
          visibility = View.GONE
          setText(R.string.lite_offline)
        }
    qr =
        ImageView(this).apply {
          contentDescription = getString(R.string.lite_scan_qr)
          scaleType = ImageView.ScaleType.FIT_CENTER
          visibility = View.GONE
        }
    details =
        TextView(this).apply {
          gravity = Gravity.CENTER
          textSize = 17f
          setTextIsSelectable(true)
        }
    action = Button(this).apply { visibility = View.GONE }
    vpnSwitch =
        Switch(this).apply {
          setText(R.string.lite_vpn_switch)
          setSwitchPadding(dp(12))
          visibility = View.GONE
          setOnCheckedChangeListener { _, checked ->
            if (checked == app.liteVpnEnabled.value) return@setOnCheckedChangeListener
            if (checked) mayRequestPermission = true
            app.setLiteVpnEnabled(checked)
            render()
          }
        }
    peersView =
        TextView(this).apply {
          textSize = 17f
          setPadding(0, dp(16), 0, 0)
          setTextIsSelectable(true)
          visibility = View.GONE
        }
    logoutAction =
        Button(this).apply {
          setText(R.string.log_out)
          setOnClickListener { logout() }
          visibility = View.GONE
        }
    val screen = resources.configuration
    val qrSize = dp(liteQrSizeDp(screen.screenWidthDp, screen.screenHeightDp))
    content.addView(status, MATCH_PARENT, WRAP_CONTENT)
    content.addView(offlineWarning, MATCH_PARENT, WRAP_CONTENT)
    content.addView(qr, LinearLayout.LayoutParams(qrSize, qrSize).apply { topMargin = dp(12) })
    content.addView(details, MATCH_PARENT, WRAP_CONTENT)
    content.addView(vpnSwitch, WRAP_CONTENT, WRAP_CONTENT)
    content.addView(action, WRAP_CONTENT, WRAP_CONTENT)
    content.addView(logoutAction, WRAP_CONTENT, WRAP_CONTENT)
    content.addView(peersView, WRAP_CONTENT, WRAP_CONTENT)
    setContentView(
        ScrollView(this).apply {
          isFillViewport = true
          addView(content)
        }
    )
  }

  private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}

internal fun liteQrSizeDp(width: Int, height: Int): Int =
    minOf(320, width - 32, height * 3 / 5).coerceAtLeast(1)

internal fun liteShowsOfflineWarning(state: Ipn.State, networkAvailable: Boolean): Boolean =
    state == Ipn.State.NeedsLogin && !networkAvailable

internal fun deviceDetails(status: IpnState.Status?): String {
  val device = status?.Self ?: return ""
  val name = device.DNSName.trimEnd('.').ifEmpty { device.HostName }
  return (listOf(name) + (status.TailscaleIPs ?: device.TailscaleIPs.orEmpty()))
      .filter(String::isNotBlank)
      .joinToString("\n")
}

internal fun liteStatusMessage(state: Ipn.State, active: Boolean): Int =
    when (state) {
      Ipn.State.NoState -> R.string.lite_starting
      Ipn.State.NeedsLogin -> R.string.please_login
      Ipn.State.NeedsMachineAuth -> R.string.lite_approval_pending
      Ipn.State.Starting -> R.string.lite_connecting
      Ipn.State.Running -> if (active) R.string.connected else R.string.lite_connecting
      else -> R.string.not_connected
    }
