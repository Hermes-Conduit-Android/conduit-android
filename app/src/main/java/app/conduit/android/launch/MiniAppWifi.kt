package app.conduit.android.launch

import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.ScanResult
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Wi-Fi for one open mini app, from `hermes.device.wifi`, `wifiDirect` and
 * `wifiSuggest`: the network the phone is on and the ones it last saw, Wi-Fi
 * Direct peers and groups, and networks the app suggests the phone may join.
 * The user allows each for the app first; Android then asks for its own
 * nearby-devices permission (Android 13 and newer), and location, which
 * listing networks still needs.
 */
// Every call here is reached only after MiniAppDevice asked the user and then
// Android for nearby devices (NEARBY_WIFI_DEVICES on Android 13 and newer) and
// location.
@SuppressLint("MissingPermission")
internal class MiniAppWifi(
    private val activity: Activity,
    /** The network names this mini app suggested: Android keeps Conduit's suggestions as one list, so Conduit keeps each app's own. */
    private val suggested: () -> List<String> = { emptyList() },
    private val saveSuggested: (List<String>) -> Unit = {},
) {
    private val main = Handler(Looper.getMainLooper())

    /** How to end the Wi-Fi Direct call now waiting, while the app is on screen. */
    private var pendingCancel: ((String) -> Unit)? = null

    /** Ends a Wi-Fi Direct call still waiting, telling the page [reason]. */
    fun cancelPending(reason: String) {
        val cancel = synchronized(this) { pendingCancel.also { pendingCancel = null } }
        cancel?.invoke(reason)
    }

    private fun hold(cancel: (String) -> Unit) {
        synchronized(this) { pendingCancel = cancel }
    }

    private fun release(cancel: (String) -> Unit) {
        synchronized(this) { if (pendingCancel === cancel) pendingCancel = null }
    }

    suspend fun wifi(options: JSONObject): JSONObject = withContext(Dispatchers.Default) {
        val manager = wifiManager() ?: throw MiniAppRefusal(tr("This phone has no Wi-Fi."))
        when (options.optString("op").ifEmpty { STATE }) {
            STATE -> state(manager)
            "scan" -> scan(manager)
            else -> throw MiniAppRefusal(tr("Ask for state or scan."))
        }
    }

    suspend fun wifiDirect(options: JSONObject): JSONObject = withContext(Dispatchers.Main) {
        val op = options.optString("op").ifEmpty { "peers" }
        if (op == "state") return@withContext JSONObject().put("enabled", wifiManager()?.isWifiEnabled ?: false)
        val address = if (op == "connect") address(options) else null
        val manager = runCatching { activity.applicationContext.getSystemService(WifiP2pManager::class.java) }.getOrNull()
            ?: throw MiniAppRefusal(tr("This phone can't use Wi-Fi Direct."))
        val channel = runCatching { manager.initialize(activity.applicationContext, Looper.getMainLooper(), null) }.getOrNull()
            ?: throw MiniAppRefusal(tr("This phone can't use Wi-Fi Direct."))
        when (op) {
            "peers" -> JSONObject().put("items", JSONArray(peers(manager, channel).map(::peer)))
            "group" -> groupJson(group(manager, channel))
            "discover" -> discover(manager, channel, options.optInt("timeoutMs", 4000).coerceIn(500, 10_000))
            "connect" -> connect(manager, channel, address.orEmpty())
            "disconnect" -> {
                runCatching { manager.cancelConnect(channel, null) }
                action(manager) { done -> manager.removeGroup(channel, done) }
                JSONObject().put("connected", false)
            }
            else -> throw MiniAppRefusal(tr("Ask for state, peers, group, discover, connect or disconnect."))
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    suspend fun wifiSuggest(options: JSONObject): JSONObject = withContext(Dispatchers.Default) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            throw MiniAppRefusal(tr("Suggesting Wi-Fi networks needs Android 11 or newer."))
        }
        val manager = wifiManager() ?: throw MiniAppRefusal(tr("This phone has no Wi-Fi."))
        when (options.optString("op").ifEmpty { "list" }) {
            "add" -> suggestAdd(manager, options)
            "remove" -> suggestRemove(manager, options)
            "list" -> suggestList(manager)
            else -> throw MiniAppRefusal(tr("Ask to add, remove or list."))
        }
    }

    // ---- Wi-Fi ----

    private fun wifiManager(): WifiManager? = activity.applicationContext.getSystemService(WifiManager::class.java)

    private fun state(manager: WifiManager): JSONObject {
        val info = runCatching { manager.connectionInfo }.getOrNull()
        val connected = info?.takeIf { it.networkId != INVALID_NETWORK && it.networkId != -1 }?.let(::connected)
        return JSONObject().put("enabled", manager.isWifiEnabled).put("connected", connected ?: JSONObject.NULL)
    }

    private fun connected(info: WifiInfo): JSONObject {
        val ssid = info.ssid?.trim('"')?.takeIf { it.isNotEmpty() && it != UNKNOWN_SSID }
        val bssid = info.bssid?.takeIf { it.isNotEmpty() && it != PLACEHOLDER_BSSID }
        val ip = info.ipAddress.takeIf { it != 0 }?.let {
            "${it and 0xff}.${it shr 8 and 0xff}.${it shr 16 and 0xff}.${it shr 24 and 0xff}"
        }
        return JSONObject()
            .put("ssid", ssid ?: JSONObject.NULL)
            .put("bssid", bssid ?: JSONObject.NULL)
            .put("rssi", info.rssi)
            .put("signal", signal(info.rssi))
            .put("frequency", info.frequency)
            .put("linkSpeed", info.linkSpeed)
            .put("ip", ip ?: JSONObject.NULL)
    }

    private fun scan(manager: WifiManager): JSONObject {
        val results = try {
            manager.scanResults
        } catch (_: SecurityException) {
            throw MiniAppRefusal(tr("Conduit needs permission to see Wi-Fi networks for this. You can allow it in Settings."))
        }.orEmpty()
        val items = JSONArray()
        results.filter { it.SSID?.isNotEmpty() == true }.sortedByDescending { it.level }.take(MAX_NETWORKS).forEach { network ->
            items.put(networkJson(network))
        }
        return JSONObject().put("items", items)
    }

    // ---- Wi-Fi Direct ----

    private suspend fun peers(manager: WifiP2pManager, channel: WifiP2pManager.Channel): List<WifiP2pDevice> =
        suspendCancellableCoroutine { answer ->
            var ended = false
            lateinit var cancel: (String) -> Unit
            fun finish(problem: String?, list: WifiP2pDeviceList?) {
                if (ended) return
                ended = true
                release(cancel)
                if (!answer.isActive) return
                if (problem != null) answer.resumeWithException(MiniAppRefusal(problem))
                else answer.resume(list?.deviceList?.toList().orEmpty())
            }
            cancel = { reason -> finish(reason, null) }
            hold(cancel)
            runCatching { manager.requestPeers(channel) { finish(null, it) } }.onFailure { finish(null, null) }
            main.postDelayed({ finish(null, null) }, WAIT_MS)
        }

    private suspend fun group(manager: WifiP2pManager, channel: WifiP2pManager.Channel): WifiP2pGroup? =
        suspendCancellableCoroutine { answer ->
            var ended = false
            lateinit var cancel: (String) -> Unit
            fun finish(problem: String?, info: WifiP2pGroup?) {
                if (ended) return
                ended = true
                release(cancel)
                if (!answer.isActive) return
                if (problem != null) answer.resumeWithException(MiniAppRefusal(problem))
                else answer.resume(info)
            }
            cancel = { reason -> finish(reason, null) }
            hold(cancel)
            runCatching { manager.requestGroupInfo(channel) { finish(null, it) } }.onFailure { finish(null, null) }
            main.postDelayed({ finish(null, null) }, WAIT_MS)
        }

    private suspend fun discover(manager: WifiP2pManager, channel: WifiP2pManager.Channel, timeoutMs: Int): JSONObject =
        suspendCancellableCoroutine { answer ->
            val found = LinkedHashMap<String, WifiP2pDevice>()
            lateinit var wait: Runnable
            var ended = false
            lateinit var receiver: BroadcastReceiver
            lateinit var cancel: (String) -> Unit

            fun finish(problem: String?) {
                if (ended) return
                ended = true
                release(cancel)
                main.removeCallbacks(wait)
                runCatching { activity.unregisterReceiver(receiver) }
                runCatching { manager.stopPeerDiscovery(channel, null) }
                if (!answer.isActive) return
                if (problem != null) answer.resumeWithException(MiniAppRefusal(problem))
                else answer.resume(JSONObject().put("items", JSONArray(found.values.map(::peer))))
            }

            wait = Runnable { finish(null) }
            cancel = { reason -> finish(reason) }
            hold(cancel)

            receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    when (intent.action) {
                        WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> runCatching {
                            manager.requestPeers(channel) { list ->
                                list?.deviceList?.forEach { device ->
                                    val address = device.deviceAddress.orEmpty()
                                    if (address.isNotEmpty()) found[address] = device
                                }
                            }
                        }
                        WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                            if (intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) != WifiP2pManager.WIFI_P2P_STATE_ENABLED) {
                                finish(tr("Wi-Fi Direct is off. Turn Wi-Fi on and try again."))
                            }
                        }
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            }
            val registered = runCatching {
                ContextCompat.registerReceiver(activity, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            }.isSuccess
            if (!registered) {
                ended = true
                release(cancel)
                answer.resume(JSONObject().put("items", JSONArray()))
                return@suspendCancellableCoroutine
            }
            answer.invokeOnCancellation { finish(null) }
            main.postDelayed(wait, timeoutMs.toLong())
            runCatching {
                manager.discoverPeers(channel, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() = Unit
                    override fun onFailure(reason: Int) = finish(directFailure(reason))
                })
            }.onFailure { finish(directFailure(WifiP2pManager.ERROR)) }
        }

    private fun address(options: JSONObject): String {
        val address = options.optString("address").trim()
        if (!MAC_ADDRESS.matches(address)) throw MiniAppRefusal(tr("Give the address of a nearby device, like aa:bb:cc:dd:ee:ff."))
        return address
    }

    private suspend fun connect(manager: WifiP2pManager, channel: WifiP2pManager.Channel, address: String): JSONObject {
        val config = WifiP2pConfig().apply {
            deviceAddress = address
            wps.setup = WpsInfo.PBC
        }
        action(manager) { done -> manager.connect(channel, config, done) }
        return JSONObject().put("address", address)
    }

    /** Runs a Wi-Fi Direct action and waits for Android to accept it; a failure is told to the page. */
    private suspend fun action(manager: WifiP2pManager, block: (WifiP2pManager.ActionListener) -> Unit) {
        val reason = suspendCancellableCoroutine<Int?> { answer ->
            var ended = false
            lateinit var cancel: (String) -> Unit
            fun finish(problem: String?, value: Int?) {
                if (ended) return
                ended = true
                release(cancel)
                if (!answer.isActive) return
                if (problem != null) answer.resumeWithException(MiniAppRefusal(problem))
                else answer.resume(value)
            }
            cancel = { text -> finish(text, WifiP2pManager.ERROR) }
            hold(cancel)
            runCatching {
                block(object : WifiP2pManager.ActionListener {
                    override fun onSuccess() = finish(null, null)
                    override fun onFailure(reason: Int) = finish(null, reason)
                })
            }.onFailure { finish(null, WifiP2pManager.ERROR) }
            main.postDelayed({ finish(null, WifiP2pManager.ERROR) }, WAIT_MS)
        }
        if (reason != null) throw MiniAppRefusal(directFailure(reason))
    }

    // ---- Suggestions ----

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun suggestion(options: JSONObject): WifiNetworkSuggestion {
        val ssid = options.optString("ssid")
        if (ssid.isEmpty() || ssid.length > MAX_SSID) throw MiniAppRefusal(tr("Give the network's name."))
        val passphrase = options.optString("passphrase")
        if (passphrase.isEmpty() && !options.optBoolean("open")) {
            throw MiniAppRefusal(tr("Give the network's password, or say it is open."))
        }
        if (passphrase.isNotEmpty() && passphrase.length !in 8..63) {
            throw MiniAppRefusal(tr("A Wi-Fi password is 8 to 63 characters."))
        }
        return try {
            val builder = WifiNetworkSuggestion.Builder().setSsid(ssid)
            when {
                passphrase.isEmpty() -> Unit
                options.optBoolean("wpa3") -> builder.setWpa3Passphrase(passphrase)
                else -> builder.setWpa2Passphrase(passphrase)
            }
            builder.build()
        } catch (_: IllegalArgumentException) {
            throw MiniAppRefusal(tr("A Wi-Fi password is 8 to 63 plain letters and numbers."))
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun suggestAdd(manager: WifiManager, options: JSONObject): JSONObject {
        val suggestion = suggestion(options)
        val status = runCatching { manager.addNetworkSuggestions(listOf(suggestion)) }
            .getOrElse { throw MiniAppRefusal(suggestionFailed) }
        if (status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) {
            saveSuggested((suggested() + suggestion.ssid.orEmpty()).distinct())
            return JSONObject().put("added", true)
        }
        throw MiniAppRefusal(suggestionFailure(status))
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun suggestRemove(manager: WifiManager, options: JSONObject): JSONObject {
        val ssid = options.optString("ssid")
        if (ssid.isEmpty()) throw MiniAppRefusal(tr("Give the network's name."))
        // Only what this mini app suggested: Android's list belongs to Conduit as a whole.
        val mine = suggested()
        if (ssid !in mine) throw MiniAppRefusal(tr("This app hasn't suggested that network."))
        // Android matches a suggestion by its whole detail (security too), so remove the one it has stored.
        val stored = runCatching { manager.networkSuggestions }.getOrNull().orEmpty().firstOrNull { it.ssid == ssid }
        if (stored == null) {
            saveSuggested(mine - ssid)
            throw MiniAppRefusal(tr("This app hasn't suggested that network."))
        }
        val status = runCatching { manager.removeNetworkSuggestions(listOf(stored)) }
            .getOrElse { throw MiniAppRefusal(suggestionFailed) }
        if (status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS) {
            saveSuggested(mine - ssid)
            return JSONObject().put("removed", true)
        }
        throw MiniAppRefusal(suggestionFailure(status))
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun suggestList(manager: WifiManager): JSONObject {
        val items = JSONArray()
        val mine = suggested().toSet()
        val known = runCatching { manager.networkSuggestions }.getOrNull().orEmpty().filter { it.ssid in mine }
        known.forEach { items.put(JSONObject().put("ssid", it.ssid.orEmpty()).put("secured", it.passphrase != null)) }
        return JSONObject().put("items", items)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun suggestionFailure(status: Int): String = when (status) {
        WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_APP_DISALLOWED ->
            tr("Wi-Fi suggestions are off for Conduit. Turn them on for this app in your phone's Wi-Fi settings, then try again.")
        WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_RESTRICTED_BY_ADMIN -> tr("Your phone doesn't allow Wi-Fi suggestions.")
        WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_DUPLICATE -> tr("This app already suggested that network.")
        WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_EXCEEDS_MAX_PER_APP -> tr("This app has suggested as many networks as the phone allows.")
        WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_INVALID, WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_REMOVE_INVALID ->
            tr("The phone didn't accept that network's details.")
        else -> tr("The phone couldn't do that with Wi-Fi suggestions.")
    }

    private val suggestionFailed by lazy { tr("The phone couldn't do that with Wi-Fi suggestions.") }

    private fun directFailure(reason: Int): String = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> tr("This phone can't use Wi-Fi Direct.")
        WifiP2pManager.BUSY -> tr("Wi-Fi Direct is busy. Try again.")
        WifiP2pManager.ERROR -> tr("Wi-Fi Direct failed. Check Wi-Fi is on and try again.")
        else -> tr("Wi-Fi Direct couldn't do that.")
    }

    companion object {
        const val STATE = "state"
        const val MAX_NETWORKS = 50
        const val MAX_SSID = 32
        private const val WAIT_MS = 5000L
        private const val INVALID_NETWORK = -1
        private const val PLACEHOLDER_BSSID = "02:00:00:00:00:00"
        private val UNKNOWN_SSID = "<unknown ssid>"
        private val MAC_ADDRESS = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

        /** Signal strength as bars: 0 to 4, from the received power in dBm. */
        internal fun signal(rssi: Int): Int = when {
            rssi >= -55 -> 4
            rssi >= -66 -> 3
            rssi >= -77 -> 2
            rssi >= -88 -> 1
            else -> 0
        }

        /** Whether a scanned network asks for a password. */
        internal fun secured(capabilities: String?): Boolean {
            val text = capabilities.orEmpty()
            return text.contains("WEP") || text.contains("WPA") || text.contains("SAE") || text.contains("EAP") || text.contains("OWE")
        }

        internal fun networkJson(network: ScanResult): JSONObject = JSONObject()
            .put("ssid", network.SSID.orEmpty())
            .put("bssid", network.BSSID ?: JSONObject.NULL)
            .put("signal", signal(network.level))
            .put("rssi", network.level)
            .put("frequency", network.frequency)
            .put("secured", secured(network.capabilities))
            .put("capabilities", network.capabilities.orEmpty())

        internal fun peer(device: WifiP2pDevice): JSONObject = JSONObject()
            .put("name", device.deviceName.orEmpty())
            .put("address", device.deviceAddress.orEmpty())
            .put("status", when (device.status) {
                WifiP2pDevice.AVAILABLE -> "available"
                WifiP2pDevice.INVITED -> "invited"
                WifiP2pDevice.CONNECTED -> "connected"
                WifiP2pDevice.FAILED -> "failed"
                WifiP2pDevice.UNAVAILABLE -> "unavailable"
                else -> "unknown"
            })

        internal fun groupJson(group: WifiP2pGroup?): JSONObject {
            if (group == null) return JSONObject().put("exists", false)
            val clients = JSONArray()
            group.clientList?.forEach { clients.put(peer(it)) }
            return JSONObject()
                .put("exists", true)
                .put("name", group.networkName.orEmpty())
                .put("passphrase", group.passphrase.orEmpty())
                .put("owner", group.owner?.let(::peer) ?: JSONObject.NULL)
                .put("isGroupOwner", group.isGroupOwner)
                .put("clients", clients)
        }
    }
}
