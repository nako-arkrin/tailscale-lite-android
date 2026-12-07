// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause
package com.tailscale.ipn

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.tailscale.ipn.mdm.MDMSettings
import com.tailscale.ipn.ui.localapi.Client
import com.tailscale.ipn.ui.model.Ipn
import com.tailscale.ipn.ui.model.Netmap
import com.tailscale.ipn.ui.notifier.FavoritesManager
import com.tailscale.ipn.ui.notifier.HealthNotifier
import com.tailscale.ipn.ui.notifier.Notifier
import com.tailscale.ipn.ui.viewModel.AppViewModel
import com.tailscale.ipn.ui.viewModel.AppViewModelFactory
import com.tailscale.ipn.util.HardwareKeyStore
import com.tailscale.ipn.util.NoSuchKeyException
import com.tailscale.ipn.util.ShareFileHelper
import com.tailscale.ipn.util.TSLog
import java.io.IOException
import java.lang.UnsupportedOperationException
import java.net.NetworkInterface
import java.security.GeneralSecurityException
import java.util.Collections
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import libtailscale.Libtailscale

class App : UninitializedApp(), libtailscale.AppContext, ViewModelStoreOwner {
  val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

  companion object {
    const val FILE_CHANNEL_ID = "tailscale-files"
    const val KEY_EXPIRY_CHANNEL_ID = "tailscale-key-expiry"
    const val KEY_EXPIRY_NOTIFICATION_ID = 3
    // Key to store the SAF URI in EncryptedSharedPreferences.
    private val PREF_KEY_SAF_URI = "saf_directory_uri"
    private const val TAG = "App"
    private val interfaceJson = Json { encodeDefaults = true }
    private lateinit var appInstance: App

    /**
     * Initializes the app (if necessary) and returns the singleton app instance. Always use this
     * function to obtain an App reference to make sure the app initializes.
     */
    @JvmStatic
    fun get(): App {
      appInstance.initOnce()
      return appInstance
    }
  }

  val dns = DnsConfig()
  private lateinit var connectivityManager: ConnectivityManager
  private lateinit var app: libtailscale.Application
  internal val liteSession = LiteSession(this)
  private val runningPreferenceLock = Mutex()
  override val viewModelStore: ViewModelStore
    get() = appViewModelStore

  private val appViewModelStore: ViewModelStore by lazy { ViewModelStore() }
  var healthNotifier: HealthNotifier? = null
  val favoritesManager by lazy {
    FavoritesManager(Notifier.state, Notifier.netmap, applicationScope)
  }

  private val legacyAppViewModel by lazy {
    ViewModelProvider(this, AppViewModelFactory(this, ShareFileHelper.observeTaildropPrompt()))
        .get(AppViewModel::class.java)
  }

  fun getAppScopedViewModel(): AppViewModel = legacyAppViewModel

  override fun getInstallSource(): String = AppSourceChecker.getInstallSource(this)

  override fun shouldUseGoogleDNSFallback(): Boolean = BuildConfig.USE_GOOGLE_DNS_FALLBACK

  override fun log(s: String, s1: String) {
    Log.d(s, s1)
  }

  fun getLibtailscaleApp(): libtailscale.Application {
    if (!isInitialized) {
      initOnce() // Calls the synchronized initialization logic
    }
    return app
  }

  override fun onCreate() {
    super.onCreate()
    appInstance = this
    setUnprotectedInstance(this)
    TSLog.init(this)
    createNotificationChannel(
        STATUS_CHANNEL_ID,
        getString(R.string.vpn_status),
        getString(R.string.optional_notifications_which_display_the_status_of_the_vpn_tunnel),
        NotificationManagerCompat.IMPORTANCE_LOW,
    )
  }

  override fun onTerminate() {
    super.onTerminate()
    liteSession.stop()
    notificationManager.cancelAll()
    applicationScope.cancel()
    viewModelStore.clear()
  }

  @Volatile private var isInitialized = false

  @Synchronized
  private fun initOnce() {
    if (isInitialized) {
      return
    }
    initializeApp()
    isInitialized = true
  }

  private fun initializeApp() {
    app = Libtailscale.start(filesDir.absolutePath, filesDir.absolutePath, true, this)
    liteSession.start(app)
    connectivityManager = this.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    NetworkChangeCallback.monitorDnsChanges(connectivityManager, dns)
  }

  fun setWantRunning(wantRunning: Boolean, onSuccess: (() -> Unit)? = null) {
    applicationScope.launch(Dispatchers.Main.immediate) {
      val result = runningPreferenceLock.withLock {
        suspendCancellableCoroutine<Result<Ipn.Prefs>> { continuation ->
          Client(applicationScope).editPrefs(
              Ipn.MaskedPrefs().apply { WantRunning = wantRunning }
          ) {
            continuation.resume(it)
          }
        }
      }
      result.fold(
          onSuccess = { onSuccess?.invoke() },
          onFailure = { error ->
            TSLog.d("TAG", "Set want running: failed to update preferences: ${error.message}")
          },
      )
    }
  }

  internal fun setLiteVpnEnabled(enabled: Boolean) {
    rememberLiteVpnEnabled(enabled)
    if (!enabled) {
      setWantRunning(false)
      stopService(Intent(this, IPNService::class.java))
    }
  }

  internal fun watchLitePeers() = liteSession.watchPeers(app)

  // encryptToPref a byte array of data using the Jetpack Security
  // library and writes it to a global encrypted preference store.
  @Throws(IOException::class, GeneralSecurityException::class)
  override fun encryptToPref(prefKey: String?, plaintext: String?) {
    getEncryptedPrefs().edit().putString(prefKey, plaintext).commit()
  }

  // decryptFromPref decrypts a encrypted preference using the Jetpack Security
  // library and returns the plaintext.
  @Throws(IOException::class, GeneralSecurityException::class)
  override fun decryptFromPref(prefKey: String?): String? {
    return getEncryptedPrefs().getString(prefKey, null)
  }

  override fun getStateStoreKeysJSON(): String {
    val prefix = "statestore-"
    val keys =
        getEncryptedPrefs()
            .getAll()
            .keys
            .filter { it.startsWith(prefix) }
            .map { it.removePrefix(prefix) }
    return org.json.JSONArray(keys).toString()
  }

  @Throws(IOException::class, GeneralSecurityException::class)
  fun getEncryptedPrefs(): SharedPreferences {
    val key = MasterKey.Builder(this).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
    return EncryptedSharedPreferences.create(
        this,
        "secret_shared_prefs",
        key,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )
  }

  fun getStoredDirectoryUri(): Uri? {
    val uriString = getEncryptedPrefs().getString(PREF_KEY_SAF_URI, null)
    return uriString?.let { Uri.parse(it) }
  }

  /*
   * setAbleToStartVPN remembers whether or not we're able to start the VPN
   * by storing this in a shared preference. This allows us to check this
   * value without needing a fully initialized instance of the application.
   */
  internal fun rememberVpnSession(authenticated: Boolean) {
    setAbleToStartVPN(authenticated)
  }

  override fun getDeviceName(): String {
    // Try user-defined device name first
    android.provider.Settings.Global.getString(
            contentResolver,
            android.provider.Settings.Global.DEVICE_NAME,
        )
        ?.let {
          return it
        }

    // Otherwise fallback to manufacturer + model
    val manu = Build.MANUFACTURER
    var model = Build.MODEL
    // Strip manufacturer from model.
    val idx = model.lowercase(Locale.getDefault()).indexOf(manu.lowercase(Locale.getDefault()))
    if (idx != -1) {
      model = model.substring(idx + manu.length).trim()
    }
    return "$manu $model"
  }

  override fun getOSVersion(): String = Build.VERSION.RELEASE

  override fun getSDKInt(): Long = Build.VERSION.SDK_INT.toLong()

  override fun isChromeOS(): Boolean {
    return packageManager.hasSystemFeature("android.hardware.type.pc")
  }

  override fun isClientLoggingEnabled(): Boolean {
    return getIsClientLoggingEnabled()
  }

  @Serializable
  data class AddrJson(
      val ip: String,
      val prefixLen: Int,
  )

  @Serializable
  data class InterfaceJson(
      val name: String,
      val index: Int,
      val mtu: Int,
      val up: Boolean,
      val broadcast: Boolean,
      val loopback: Boolean,
      val pointToPoint: Boolean,
      val multicast: Boolean,
      val addrs: List<AddrJson>,
  )

  override fun getInterfacesAsJson(): String {
    val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
    val out = ArrayList<InterfaceJson>(interfaces.size)

    for (nif in interfaces) {
      try {
        val addrs = ArrayList<AddrJson>()
        for (ia in nif.interfaceAddresses) {
          val addr = ia.address ?: continue
          // hostAddress is stable and avoids InterfaceAddress.toString() formatting risks.
          val host = addr.hostAddress ?: continue
          addrs.add(AddrJson(ip = host, prefixLen = ia.networkPrefixLength.toInt()))
        }

        out.add(
            InterfaceJson(
                name = nif.name,
                index = nif.index,
                mtu = nif.mtu,
                up = nif.isUp,
                broadcast = nif.supportsMulticast(),
                loopback = nif.isLoopback,
                pointToPoint = nif.isPointToPoint,
                multicast = nif.supportsMulticast(),
                addrs = addrs,
            )
        )
      } catch (_: Exception) {
        continue
      }
    }

    // Avoid pretty printing to keep payload small.
    return interfaceJson.encodeToString(out)
  }

  @Throws(
      IOException::class,
      GeneralSecurityException::class,
      MDMSettings.NoSuchKeyException::class,
  )
  override fun getSyspolicyBooleanValue(key: String): Boolean {
    return getSyspolicyStringValue(key) == "true"
  }

  @Throws(
      IOException::class,
      GeneralSecurityException::class,
      MDMSettings.NoSuchKeyException::class,
  )
  override fun getSyspolicyStringValue(key: String): String {
    val setting = MDMSettings.allSettingsByKey[key]?.flow?.value
    if (setting?.isSet != true) {
      throw MDMSettings.NoSuchKeyException()
    }
    return setting.value?.toString() ?: ""
  }

  @Throws(
      IOException::class,
      GeneralSecurityException::class,
      MDMSettings.NoSuchKeyException::class,
  )
  override fun getSyspolicyStringArrayJSONValue(key: String): String {
    val setting = MDMSettings.allSettingsByKey[key]?.flow?.value
    if (setting?.isSet != true) {
      throw MDMSettings.NoSuchKeyException()
    }
    try {
      val list = setting.value as? List<*>
      return Json.encodeToString(list)
    } catch (e: Exception) {
      TSLog.d("MDM", "$key value cannot be serialized to JSON. Throwing NoSuchKeyException.")
      throw MDMSettings.NoSuchKeyException()
    }
  }

  fun notifyPolicyChanged() {
    app.notifyPolicyChanged()
  }

  override fun hardwareAttestationKeySupported(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
    } else {
      false
    }
  }

  private lateinit var keyStore: HardwareKeyStore

  private fun getKeyStore(): HardwareKeyStore {
    if (hardwareAttestationKeySupported()) {
      return HardwareKeyStore()
    } else {
      throw UnsupportedOperationException()
    }
  }

  override fun hardwareAttestationKeyCreate(): String {
    return getKeyStore().createKey()
  }

  @Throws(NoSuchKeyException::class)
  override fun hardwareAttestationKeyRelease(id: String) {
    return getKeyStore().releaseKey(id)
  }

  @Throws(NoSuchKeyException::class)
  override fun hardwareAttestationKeySign(id: String, data: ByteArray): ByteArray {
    return getKeyStore().sign(id, data)
  }

  @Throws(NoSuchKeyException::class)
  override fun hardwareAttestationKeyPublic(id: String): ByteArray {
    return getKeyStore().public(id)
  }

  @Throws(NoSuchKeyException::class)
  override fun hardwareAttestationKeyLoad(id: String) {
    return getKeyStore().load(id)
  }

  override fun bindSocketToNetwork(fd: Int): Boolean {
    val net =
        NetworkChangeCallback.cachedDefaultNetwork
            ?: run {
              TSLog.d(TAG, "bindSocketToActiveNetwork: no cached default network; noop")
              return false
            }

    val iface = NetworkChangeCallback.cachedDefaultInterfaceName

    TSLog.d(
        TAG,
        "bindSocketToActiveNetwork: binding fd=$fd to net=$net iface=$iface",
    )

    return try {
      android.os.ParcelFileDescriptor.fromFd(fd).use { pfd -> net.bindSocket(pfd.fileDescriptor) }
      true
    } catch (e: Exception) {
      TSLog.w(
          TAG,
          "bindSocketToActiveNetwork: bind failed fd=$fd net=$net iface=$iface: $e",
      )
      false
    }
  }

  override fun getUserCACertsPEM(): ByteArray {
    val ks = java.security.KeyStore.getInstance("AndroidCAStore")
    ks.load(null)
    val sb = StringBuilder()
    val encoder = android.util.Base64.NO_WRAP
    for (alias in ks.aliases()) {
      if (!alias.startsWith("user:")) continue
      val cert = ks.getCertificate(alias) ?: continue
      val pem = android.util.Base64.encodeToString(cert.encoded, encoder)
      sb.append("-----BEGIN CERTIFICATE-----\n")
      pem.chunked(64).forEach { sb.append(it).append('\n') }
      sb.append("-----END CERTIFICATE-----\n")
    }
    return sb.toString().toByteArray(Charsets.UTF_8)
  }
}

/**
 * UninitializedApp contains all of the methods of App that can be used without having to initialize
 * the Go backend. This is useful when you want to access functions on the App without creating side
 * effects from starting the Go backend (such as launching the VPN).
 */
open class UninitializedApp : Application() {
  companion object {
    const val TAG = "UninitializedApp"
    const val STATUS_NOTIFICATION_ID = 1
    const val STATUS_EXIT_NODE_FAILURE_NOTIFICATION_ID = 2
    const val STATUS_CHANNEL_ID = "tailscale-status"
    // Key for shared preference that tracks whether or not we're able to start
    // the VPN (i.e. we're logged in and machine is authorized).
    private const val ABLE_TO_START_VPN_KEY = "ableToStartVPN"
    private const val LITE_VPN_ENABLED_KEY = "liteVpnEnabled"

    // The value is 'disallowedApps' as it used to represent
    // only disallowed applications. This has been changed
    // and allowing/disallowing is based on ALLOW_SELECTED_APPS_KEY
    //
    // The value is kept the same to not reset everyone's configuration
    private const val SELECTED_APPS_KEY = "disallowedApps"
    private const val ALLOW_SELECTED_APPS_KEY = "allowSelectedApps"

    private const val IS_CLIENT_LOGGING_ENABLED_KEY = "isClientLoggingEnabled"
    // File for shared preferences that are not encrypted.
    private const val UNENCRYPTED_PREFERENCES = "unencrypted"
    private lateinit var appInstance: UninitializedApp
    lateinit var notificationManager: NotificationManagerCompat

    @JvmStatic
    fun get(): UninitializedApp {
      return appInstance
    }

    /**
     * Return the name of the active (but not the selected/prior one) exit node based on the
     * provided [Ipn.Prefs] and [Netmap.NetworkMap].
     *
     * @return The name of the exit node or `null` if there isn't one.
     */
    fun getExitNodeName(prefs: Ipn.Prefs?, netmap: Netmap.NetworkMap?): String? {
      return prefs?.activeExitNodeID?.let { exitNodeID ->
        netmap?.Peers?.find { it.StableID == exitNodeID }?.exitNodeName
      }
    }
  }

  protected fun setUnprotectedInstance(instance: UninitializedApp) {
    appInstance = instance
  }

  protected fun setAbleToStartVPN(rdy: Boolean) {
    getUnencryptedPrefs().edit().putBoolean(ABLE_TO_START_VPN_KEY, rdy).apply()
  }

  /** This function can be called without initializing the App. */
  fun isAbleToStartVPN(): Boolean {
    return liteShouldResumeVpn(
        getUnencryptedPrefs().getBoolean(ABLE_TO_START_VPN_KEY, false),
        liteVpnEnabled.value,
    )
  }

  private val mutableLiteVpnEnabled by lazy {
    MutableStateFlow(getUnencryptedPrefs().getBoolean(LITE_VPN_ENABLED_KEY, true))
  }
  internal val liteVpnEnabled by lazy { mutableLiteVpnEnabled.asStateFlow() }

  protected fun rememberLiteVpnEnabled(enabled: Boolean) {
    getUnencryptedPrefs().edit().putBoolean(LITE_VPN_ENABLED_KEY, enabled).apply()
    mutableLiteVpnEnabled.value = enabled
  }

  private fun getUnencryptedPrefs(): SharedPreferences {
    return getSharedPreferences(UNENCRYPTED_PREFERENCES, MODE_PRIVATE)
  }

  /**
   * Starts IPNService as a foreground service without creating a VPN tunnel. This prevents Android
   * from freezing the process and restricting network access during interactive login while the
   * user completes auth in the browser.
   */
  fun startForegroundForLogin() {
    val intent =
        Intent(this, IPNService::class.java).apply {
          action = IPNService.ACTION_START_FOREGROUND_ONLY
        }
    try {
      startForegroundService(intent)
    } catch (e: Exception) {
      TSLog.e(TAG, "startForegroundForLogin hit exception: $e")
    }
  }

  fun startVPN() {
    val intent = Intent(this, IPNService::class.java).apply { action = IPNService.ACTION_START_VPN }
    // FLAG_UPDATE_CURRENT ensures that if the intent is already pending, the existing intent will
    // be updated rather than creating multiple redundant instances.
    val pendingIntent =
        PendingIntent.getForegroundService(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE, // FLAG_IMMUTABLE for Android 12+
        )
    try {
      pendingIntent.send()
    } catch (foregroundServiceStartException: IllegalStateException) {
      TSLog.e(
          TAG,
          "startVPN hit ForegroundServiceStartNotAllowedException: $foregroundServiceStartException",
      )
    } catch (securityException: SecurityException) {
      TSLog.e(TAG, "startVPN hit SecurityException: $securityException")
    } catch (e: Exception) {
      TSLog.e(TAG, "startVPN hit exception: $e")
    }
  }

  fun stopVPN() {
    val intent = Intent(this, IPNService::class.java).apply { action = IPNService.ACTION_STOP_VPN }
    try {
      startService(intent)
    } catch (illegalStateException: IllegalStateException) {
      TSLog.e(TAG, "stopVPN hit IllegalStateException in startService(): $illegalStateException")
    } catch (e: Exception) {
      TSLog.e(TAG, "stopVPN hit exception in startService(): $e")
    }
  }

  fun restartVPN() {
    val intent =
        Intent(this, IPNService::class.java).apply { action = IPNService.ACTION_RESTART_VPN }
    try {
      startService(intent)
    } catch (illegalStateException: IllegalStateException) {
      TSLog.e(TAG, "restartVPN hit IllegalStateException in startService(): $illegalStateException")
    } catch (e: Exception) {
      TSLog.e(TAG, "restartVPN hit exception in startService(): $e")
    }
  }

  fun createNotificationChannel(id: String, name: String, description: String, importance: Int) {
    val channel = NotificationChannel(id, name, importance)
    channel.description = description
    notificationManager = NotificationManagerCompat.from(this)
    notificationManager.createNotificationChannel(channel)
  }

  fun notifyStatus(
      vpnRunning: Boolean,
      hideDisconnectAction: Boolean,
      exitNodeName: String? = null,
  ) {
    notifyStatus(buildStatusNotification(vpnRunning, hideDisconnectAction, exitNodeName))
  }

  fun notifyStatus(notification: Notification) {
    if (
        ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
    ) {
      // TODO: Consider calling
      //    ActivityCompat#requestPermissions
      // here to request the missing permissions, and then overriding
      //   public void onRequestPermissionsResult(int requestCode, String[] permissions,
      //                                          int[] grantResults)
      // to handle the case where the user grants the permission. See the documentation
      // for ActivityCompat#requestPermissions for more details.
      return
    }
    notificationManager.notify(STATUS_NOTIFICATION_ID, notification)
  }

  fun buildStatusNotification(
      vpnRunning: Boolean,
      hideDisconnectAction: Boolean,
      exitNodeName: String? = null,
  ): Notification {
    val title = getString(if (vpnRunning) R.string.connected else R.string.not_connected)
    val message =
        if (vpnRunning && exitNodeName != null) {
          getString(R.string.using_exit_node, exitNodeName)
        } else null
    val icon = if (vpnRunning) R.drawable.ic_notification else R.drawable.ic_notification_disabled
    val action =
        if (vpnRunning) IPNReceiver.INTENT_DISCONNECT_VPN else IPNReceiver.INTENT_CONNECT_VPN
    val actionLabel = getString(if (vpnRunning) R.string.disconnect else R.string.connect)
    val buttonIntent = Intent(this, IPNReceiver::class.java).apply { this.action = action }
    val pendingButtonIntent: PendingIntent =
        PendingIntent.getBroadcast(
            this,
            0,
            buttonIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    val intent =
        Intent(this, MainActivity::class.java).apply {
          flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
    val pendingIntent: PendingIntent =
        PendingIntent.getActivity(
            this,
            1,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    val builder =
        NotificationCompat.Builder(this, STATUS_CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle(title)
            .setContentText(message)
            .setAutoCancel(!vpnRunning)
            .setOnlyAlertOnce(!vpnRunning)
            .setOngoing(false)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pendingIntent)
    if (!vpnRunning || !hideDisconnectAction) {
      builder.addAction(
          NotificationCompat.Action.Builder(0, actionLabel, pendingButtonIntent).build()
      )
    }
    return builder.build()
  }

  fun getIsClientLoggingEnabled(): Boolean {

    // Force client logging to be enabled, when the device is managed by MDM
    // Later this could become a dedicated MDMSetting / restriction.
    if (MDMSettings.isMDMConfigured) {
      return true
    }

    return getUnencryptedPrefs().getBoolean(IS_CLIENT_LOGGING_ENABLED_KEY, true)
  }

  fun updateIsClientLoggingEnabled(value: Boolean) {
    getUnencryptedPrefs().edit().putBoolean(IS_CLIENT_LOGGING_ENABLED_KEY, value).apply()
    App.get().getLibtailscaleApp().setClientLoggingEnabled(getIsClientLoggingEnabled())
  }

  fun updateUserSelectedPackages(packageNames: List<String>) {
    if (packageNames.any { it.isEmpty() }) {
      TSLog.e(TAG, "updateUserSelectedPackage called with empty packageName(s)")
      return
    }

    getUnencryptedPrefs().edit().putStringSet(SELECTED_APPS_KEY, packageNames.toSet()).apply()

    this.restartVPN()
  }

  fun switchUserSelectedPackages() {
    getUnencryptedPrefs()
        .edit()
        .putBoolean(ALLOW_SELECTED_APPS_KEY, !allowSelectedPackages())
        .apply()
    getUnencryptedPrefs().edit().putStringSet(SELECTED_APPS_KEY, setOf()).apply()

    this.restartVPN()
  }

  fun selectedPackageNames(): List<String> {
    return getUnencryptedPrefs().getStringSet(SELECTED_APPS_KEY, emptySet())?.toList()
        ?: emptyList()
  }

  fun allowSelectedPackages(): Boolean {
    return getUnencryptedPrefs().getBoolean(ALLOW_SELECTED_APPS_KEY, false)
  }

  val builtInDisallowedPackageNames: List<String> =
      listOf(
          // RCS/Jibe https://github.com/tailscale/tailscale/issues/2322
          "com.google.android.apps.messaging",
          // Android Auto https://github.com/tailscale/tailscale/issues/3828
          "com.google.android.projection.gearhead",
          // GoPro https://github.com/tailscale/tailscale/issues/2554
          "com.gopro.smarty",
          // Sonos https://github.com/tailscale/tailscale/issues/2548
          "com.sonos.acr",
          "com.sonos.acr2",
          // Google Chromecast https://github.com/tailscale/tailscale/issues/3636
          "com.google.android.apps.chromecast.app",
          // Voicemail https://github.com/tailscale/tailscale/issues/13199
          "com.samsung.attvvm",
          "com.att.mobile.android.vvm",
          "com.tmobile.vvm.application",
          "com.metropcs.service.vvm",
          "com.mizmowireless.vvm",
          "com.vna.service.vvm",
          "com.dish.vvm",
          "com.comcast.modesto.vvm.client",
          // Android Connectivity Service https://github.com/tailscale/tailscale/issues/14128
          "com.google.android.apps.scone",
      )
}
