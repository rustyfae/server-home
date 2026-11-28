package com.shubh.serverhome

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Server Home: a tiny Android TV launcher that doubles as a status dashboard
 * for a Termux-based home server.
 *
 * Plain android.app.Activity + framework Views on purpose: no AppCompat/Compose,
 * so the APK stays small and cold start is fast on 32-bit ARMv7 TV boxes.
 */
class MainActivity : Activity() {

    private data class Service(val name: String, val port: Int)

    private data class NetInfo(val iface: String?, val ip: String?)

    private data class Snapshot(
        val net: NetInfo,
        val ssid: String,
        val ramAvailMb: Long,
        val ramTotalMb: Long,
        val lowMemory: Boolean,
        val storageFreeGb: Double,
        val storageTotalGb: Double,
        val ports: Map<Int, Boolean>,
    )

    private val services = listOf(
        Service("SSH", 8022),
        Service("Python Hub", 5000),
        Service("FileBrowser", 8080),
        Service("Caddy", 8443),
    )

    // Main-thread scope tied to the Activity lifecycle (cancelled in onDestroy).
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var refreshJob: Job? = null
    private var clockJob: Job? = null

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val dateFmt = SimpleDateFormat("EEE, d MMM", Locale.getDefault())
    private val stampFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private lateinit var tvDevice: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvTime: TextView
    private lateinit var tvUptime: TextView
    private lateinit var tvIp: TextView
    private lateinit var tvSsid: TextView
    private lateinit var tvSsh: TextView
    private lateinit var tvRam: TextView
    private lateinit var tvRamDetail: TextView
    private lateinit var pbRam: ProgressBar
    private lateinit var tvStorage: TextView
    private lateinit var tvStorageDetail: TextView
    private lateinit var pbStorage: ProgressBar
    private lateinit var tvServicesSummary: TextView
    private lateinit var tvLastRefresh: TextView
    private lateinit var tvVersion: TextView
    private lateinit var btnTermux: Button
    private lateinit var btnSettings: Button
    private lateinit var btnRefresh: Button
    private val badges = HashMap<Int, TextView>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bindViews()
        buildServiceRows()
        setupButtons()
        tvDevice.text = "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}"
        tvVersion.text = "v${readVersionName()}"
        renderClock()
        maybeAskLocationPermission()
        btnTermux.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        startClock()
        startAutoRefresh()
    }

    override fun onPause() {
        // Stop polling while another app (Termux, Settings) is in front.
        refreshJob?.cancel()
        clockJob?.cancel()
        super.onPause()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    // Pressing HOME while already on the launcher: reset focus and refresh.
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        btnTermux.requestFocus()
        startAutoRefresh()
    }

    // This is the home screen: BACK must not close it.
    @Deprecated("Deprecated in Java")
    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        // Intentionally empty.
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_LOCATION) startAutoRefresh()
    }

    // ---------------------------------------------------------------- setup

    private fun bindViews() {
        tvDevice = findViewById(R.id.tvDevice)
        tvStatus = findViewById(R.id.tvStatus)
        tvTime = findViewById(R.id.tvTime)
        tvUptime = findViewById(R.id.tvUptime)
        tvIp = findViewById(R.id.tvIp)
        tvSsid = findViewById(R.id.tvSsid)
        tvSsh = findViewById(R.id.tvSsh)
        tvRam = findViewById(R.id.tvRam)
        tvRamDetail = findViewById(R.id.tvRamDetail)
        pbRam = findViewById(R.id.pbRam)
        tvStorage = findViewById(R.id.tvStorage)
        tvStorageDetail = findViewById(R.id.tvStorageDetail)
        pbStorage = findViewById(R.id.pbStorage)
        tvServicesSummary = findViewById(R.id.tvServicesSummary)
        tvLastRefresh = findViewById(R.id.tvLastRefresh)
        tvVersion = findViewById(R.id.tvVersion)
        btnTermux = findViewById(R.id.btnTermux)
        btnSettings = findViewById(R.id.btnSettings)
        btnRefresh = findViewById(R.id.btnRefresh)
    }

    private fun buildServiceRows() {
        val container = findViewById<LinearLayout>(R.id.servicesContainer)
        val inflater = layoutInflater
        for (s in services) {
            val row = inflater.inflate(R.layout.item_service, container, false)
            row.findViewById<TextView>(R.id.tvServiceName).text = s.name
            row.findViewById<TextView>(R.id.tvServicePort).text = ":${s.port}"
            badges[s.port] = row.findViewById(R.id.tvServiceBadge)
            container.addView(row)
        }
    }

    private fun setupButtons() {
        // Slight zoom on focus so the D-pad position is obvious even from across the room.
        val zoom = View.OnFocusChangeListener { v, hasFocus ->
            val s = if (hasFocus) 1.06f else 1f
            v.animate().scaleX(s).scaleY(s).setDuration(120).start()
        }
        listOf(btnTermux, btnSettings, btnRefresh).forEach { it.onFocusChangeListener = zoom }

        btnTermux.setOnClickListener { openTermux() }
        btnSettings.setOnClickListener { openSettings() }
        btnRefresh.setOnClickListener {
            tvLastRefresh.text = "Refreshing…"
            startAutoRefresh() // runs immediately and restarts the 5 s timer
        }
    }

    // ------------------------------------------------------------- actions

    private fun openTermux() {
        val pm = packageManager
        val intent = pm.getLaunchIntentForPackage(TERMUX_PKG)
            ?: pm.getLeanbackLaunchIntentForPackage(TERMUX_PKG)
        if (intent == null) {
            Toast.makeText(this, "Termux is not installed", Toast.LENGTH_LONG).show()
            return
        }
        try {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "Could not open Termux", Toast.LENGTH_LONG).show()
        }
    }

    private fun openSettings() {
        // Some TV ROMs strip the generic settings screen; fall back to Wi-Fi settings
        // so network can always be changed from the remote.
        val candidates = listOf(Settings.ACTION_SETTINGS, Settings.ACTION_WIFI_SETTINGS)
        for (action in candidates) {
            try {
                startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (ignored: ActivityNotFoundException) {
                // try next
            }
        }
        Toast.makeText(this, "No Settings app found", Toast.LENGTH_LONG).show()
    }

    private fun maybeAskLocationPermission() {
        if (hasLocationPermission()) return
        val prefs = getSharedPreferences("server_home", Context.MODE_PRIVATE)
        if (prefs.getBoolean("asked_location", false)) return // ask once, never nag
        prefs.edit().putBoolean("asked_location", true).apply()
        requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), REQ_LOCATION)
    }

    @Suppress("DEPRECATION")
    private fun readVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (e: PackageManager.NameNotFoundException) {
        "?"
    }

    // ------------------------------------------------------------- refresh

    /** Ticks exactly on each second boundary so the seconds never skip or stutter. */
    private fun startClock() {
        clockJob?.cancel()
        clockJob = scope.launch {
            while (isActive) {
                renderClock()
                delay(1000L - System.currentTimeMillis() % 1000L)
            }
        }
    }

    private fun startAutoRefresh() {
        refreshJob?.cancel()
        refreshJob = scope.launch {
            while (isActive) {
                refresh()
                delay(REFRESH_MS)
            }
        }
    }

    private suspend fun refresh() {
        val snap = withContext(Dispatchers.IO) { collectSnapshot() }
        render(snap)
    }

    private suspend fun collectSnapshot(): Snapshot = coroutineScope {
        // All four ports are probed in parallel, so worst case is ~200 ms total.
        val portChecks = services.map { s -> async { s.port to isPortOpen(s.port) } }

        val net = readNetwork()
        val ssid = readSsid(net.iface)

        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }

        var freeGb = 0.0
        var totalGb = 0.0
        try {
            val stat = StatFs(Environment.getDataDirectory().path) // "/data"
            freeGb = stat.availableBytes / GB
            totalGb = stat.totalBytes / GB
        } catch (ignored: IllegalArgumentException) {
            // Leave zeros; shown as "n/a".
        }

        Snapshot(
            net = net,
            ssid = ssid,
            ramAvailMb = mem.availMem / MB,
            ramTotalMb = mem.totalMem / MB,
            lowMemory = mem.lowMemory,
            storageFreeGb = freeGb,
            storageTotalGb = totalGb,
            ports = portChecks.awaitAll().toMap(),
        )
    }

    private fun isPortOpen(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(LOCALHOST, port), PORT_TIMEOUT_MS) }
        true
    } catch (ignored: IOException) {
        false
    }

    /** Prefers wired eth0, then wlan0, then any other non-loopback IPv4. */
    private fun readNetwork(): NetInfo {
        val found = LinkedHashMap<String, String>()
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return NetInfo(null, null)
            for (ni in ifaces.toList()) {
                if (!ni.isUp || ni.isLoopback) continue
                val v4 = ni.inetAddresses.toList()
                    .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                    ?: continue
                found[ni.name] = v4.hostAddress ?: continue
            }
        } catch (ignored: Exception) {
            return NetInfo(null, null)
        }
        for (name in listOf("eth0", "wlan0")) {
            found[name]?.let { return NetInfo(name, it) }
        }
        val any = found.entries.firstOrNull()
        return NetInfo(any?.key, any?.value)
    }

    /**
     * Android 9 rule: WifiInfo.getSSID() returns "<unknown ssid>" unless the app holds
     * a location permission AND system Location is switched on.
     */
    @Suppress("DEPRECATION")
    private fun readSsid(iface: String?): String {
        if (iface == "eth0") return "Ethernet (wired)"
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return "No Wi-Fi hardware"
        if (!wm.isWifiEnabled) return "Wi-Fi is off"
        val info = wm.connectionInfo ?: return "Not connected"
        if (info.supplicantState != SupplicantState.COMPLETED) return "Not connected"
        val ssid = info.ssid?.removeSurrounding("\"")
        if (ssid.isNullOrBlank() || ssid == "<unknown ssid>") {
            return when {
                !hasLocationPermission() -> "Hidden: grant Location permission"
                !isLocationOn() -> "Hidden: turn on Location"
                else -> "Unknown"
            }
        }
        return ssid
    }

    private fun hasLocationPermission(): Boolean =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun isLocationOn(): Boolean {
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return lm.isLocationEnabled // API 28+
    }

    // -------------------------------------------------------------- render

    private fun renderClock() {
        val now = Date()
        tvTime.text = timeFmt.format(now)
        tvUptime.text = "${dateFmt.format(now)}  ·  Up ${formatUptime(SystemClock.elapsedRealtime())}"
    }

    private fun render(s: Snapshot) {
        val online = s.net.ip != null
        val upCount = s.ports.values.count { it }

        tvStatus.text = if (online) "● ONLINE  $upCount/${services.size} UP" else "● OFFLINE"
        tvStatus.setBackgroundResource(
            when {
                !online -> R.drawable.badge_down
                upCount == services.size -> R.drawable.badge_up
                else -> R.drawable.badge_unknown
            }
        )

        // Network
        tvIp.text = s.net.ip?.let { "$it  (${s.net.iface})" } ?: "No IPv4 address"
        tvSsid.text = s.ssid
        tvSsh.text = "ssh -p 8022 $SSH_USER@${s.net.ip ?: "<IP>"}"

        // RAM
        // Big line = used, small line = available.
        if (s.ramTotalMb > 0) {
            val usedMb = s.ramTotalMb - s.ramAvailMb
            val usedPct = (usedMb * 100 / s.ramTotalMb).toInt()
            tvRam.text = "$usedMb / ${s.ramTotalMb} MB"
            pbRam.progress = usedPct
            tvRamDetail.text = "${s.ramAvailMb} MB available  ·  $usedPct% used" +
                if (s.lowMemory) "  ·  LOW MEMORY" else ""
            tvRamDetail.setTextColor(getColor(if (s.lowMemory) R.color.down_text else R.color.text_secondary))
        }

        // Storage
        if (s.storageTotalGb > 0) {
            val usedGb = s.storageTotalGb - s.storageFreeGb
            val usedPct = (usedGb / s.storageTotalGb * 100).toInt()
            tvStorage.text = String.format(Locale.US, "%.1f / %.1f GB", usedGb, s.storageTotalGb)
            pbStorage.progress = usedPct
            tvStorageDetail.text = String.format(Locale.US, "%.1f GB free  ·  %d%% used", s.storageFreeGb, usedPct)
        } else {
            tvStorage.text = "n/a"
        }

        // Services
        for (svc in services) {
            val badge = badges[svc.port] ?: continue
            val up = s.ports[svc.port] == true
            badge.text = if (up) "UP" else "DOWN"
            badge.setBackgroundResource(if (up) R.drawable.badge_up else R.drawable.badge_down)
        }
        tvServicesSummary.text = "$upCount of ${services.size} services running on 127.0.0.1"

        tvLastRefresh.text = "Updated ${stampFmt.format(Date())}  ·  auto-refresh every ${REFRESH_MS / 1000}s"
    }

    private fun formatUptime(ms: Long): String {
        val totalMin = ms / 60_000
        val days = totalMin / (60 * 24)
        val hours = (totalMin / 60) % 24
        val mins = totalMin % 60
        return "${days}d ${hours}h ${mins}m"
    }

    companion object {
        private const val TERMUX_PKG = "com.termux"
        private const val SSH_USER = "u0_a94"
        private const val LOCALHOST = "127.0.0.1"
        private const val PORT_TIMEOUT_MS = 200
        private const val REFRESH_MS = 5_000L
        private const val REQ_LOCATION = 42
        private const val MB = 1024L * 1024L
        private const val GB = 1024.0 * 1024.0 * 1024.0
    }
}
