package com.example.monitoriot

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.core.graphics.toColorInt
import androidx.core.view.WindowCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private lateinit var web: WebView
    private val sppUuid = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    // Serial RFCOMM handshakes: avoid starting both HC-05 connections at once.
    private val connectionExecutor = Executors.newSingleThreadExecutor()
    private val writeExecutor = Executors.newSingleThreadExecutor()
    private val connectionLock = Any()
    private val generations = mutableMapOf("sensor" to 0L, "actuator" to 0L)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val reconnectEnabled = mutableMapOf("sensor" to false, "actuator" to false)
    private val reconnectAttempts = mutableMapOf("sensor" to 0, "actuator" to 0)
    private val reconnectCallbacks = mutableMapOf<String, Runnable>()
    @Volatile private var destroyed = false
    @Volatile private var authenticated = false
    @Volatile private var sensorSocket: BluetoothSocket? = null
    @Volatile private var actuatorSocket: BluetoothSocket? = null
    @Volatile private var sensorPending: BluetoothSocket? = null
    @Volatile private var actuatorPending: BluetoothSocket? = null
    @Volatile private var sensorConnecting = false
    @Volatile private var actuatorConnecting = false
    @Volatile private var lastTemperature: Double? = null
    @Volatile private var lastHumidity: Double? = null
    private var permissionAction: (() -> Unit)? = null
    private val permissionRequest = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        val next = permissionAction; permissionAction = null
        if (ok) { if (authenticated && !destroyed) next?.invoke() } else status("Android no concedió permiso para conectar por Bluetooth.")
    }
    private val prefs by lazy { getSharedPreferences("monitor_iot_local", MODE_PRIVATE) }
    private val db by lazy { ReadingDb(this) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        web = findViewById(R.id.webView)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        // android_asset sigue disponible aunque se bloquee el acceso general a archivos.
        web.settings.allowFileAccess = false
        web.settings.blockNetworkLoads = true
        web.settings.allowContentAccess = false
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.toString() != LOCAL_PAGE
        }
        val root = findViewById<android.view.View>(R.id.root)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val padding = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            view.setPadding(padding.left, padding.top, padding.right, padding.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
        web.addJavascriptInterface(Bridge(), "Android")
        web.setBackgroundColor(Color.TRANSPARENT)
        db.migrateLocalAccount(
            prefs.getString("user", null),
            prefs.getString("salt", null),
            prefs.getString("hash", null)
        )
        if (db.hasAccount()) prefs.edit { remove("user"); remove("salt"); remove("hash") }
        val savedThreshold = prefs.getString("threshold", null)
        if (savedThreshold?.toDoubleOrNull()?.let { it in 15.0..35.0 } != true) {
            prefs.edit { putString("threshold", "22.0") }
        }
        web.loadUrl(LOCAL_PAGE)
        applyTheme(prefs.getString("theme", "system") ?: "system")
    }

    private fun needBt(action: () -> Unit) {
        if (Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) action()
        else {
            val previous = permissionAction
            permissionAction = { previous?.invoke(); action() }
            if (previous == null) permissionRequest.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }

    private fun connect(role: String) = needBt {
        synchronized(connectionLock) { enableReconnectLocked(role) }
        enqueueConnections(listOf(role))
    }

    private fun connectBoth() = needBt {
        synchronized(connectionLock) {
            enableReconnectLocked("sensor")
            enableReconnectLocked("actuator")
        }
        enqueueConnections(listOf("sensor", "actuator"))
    }

    private fun enableReconnectLocked(role: String) {
        reconnectEnabled[role] = true
        reconnectAttempts[role] = 0
        reconnectCallbacks.remove(role)?.let(mainHandler::removeCallbacks)
    }

    private fun clearReconnectLocked(role: String) {
        reconnectAttempts[role] = 0
        reconnectCallbacks.remove(role)?.let(mainHandler::removeCallbacks)
    }

    private fun disableReconnectLocked(role: String) {
        reconnectEnabled[role] = false
        reconnectAttempts[role] = 0
        reconnectCallbacks.remove(role)?.let(mainHandler::removeCallbacks)
    }

    private fun scheduleReconnect(role: String, generation: Long) {
        synchronized(connectionLock) {
            if (destroyed || !authenticated || reconnectEnabled[role] != true ||
                generations[role] != generation || reconnectCallbacks.containsKey(role) ||
                connecting(role) || socket(role)?.isConnected == true) return
            val attempt = reconnectAttempts[role] ?: 0
            reconnectAttempts[role] = attempt + 1
            val delay = ReconnectPolicy.delayForAttempt(attempt)
            val callback = Runnable {
                val shouldRetry = synchronized(connectionLock) {
                    reconnectCallbacks.remove(role)
                    !destroyed && authenticated && reconnectEnabled[role] == true &&
                        generations[role] == generation && !connecting(role) && socket(role)?.isConnected != true
                }
                if (shouldRetry) enqueueConnections(listOf(role))
            }
            reconnectCallbacks[role] = callback
            link(role, "connecting", "Enlace perdido. Reintento automático en ${delay / 1000} s.")
            mainHandler.postDelayed(callback, delay)
        }
    }

    private fun enqueueConnections(roles: List<String>) {
        synchronized(connectionLock) {
            if (destroyed || !authenticated) return
            for (role in roles) {
                if (socket(role)?.isConnected == true || connecting(role)) continue
                val generation = generations.getValue(role)
                setConnecting(role, true)
                link(role, "connecting", "Conectando…")
                connectionExecutor.execute { connectAuthorized(role, generation) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectAuthorized(role: String, generation: Long) {
        fun current() = !destroyed && authenticated && generations.getValue(role) == generation
        var candidate: BluetoothSocket? = null
        try {
            synchronized(connectionLock) { if (!current()) return }
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter
                ?: error("Este teléfono no tiene Bluetooth.")
            check(adapter.isEnabled) { "Activa Bluetooth en el teléfono." }
            val suffix = if (role == "sensor") EMITTER_SUFFIX else RECEIVER_SUFFIX
            val matches = adapter.bondedDevices.filter { it.address.endsWith(suffix, true) }
            check(matches.size == 1) { "Verifica que exista un único HC-05 emparejado con terminación $suffix." }
            val newSocket = matches.single().createRfcommSocketToServiceRecord(sppUuid)
            candidate = newSocket
            synchronized(connectionLock) {
                if (!current()) { newSocket.close(); return }
                setPending(role, newSocket)
            }
            newSocket.connect()
            synchronized(connectionLock) {
                if (!current()) { newSocket.close(); return }
                setPending(role, null)
                setSocket(role, newSocket)
                setConnecting(role, false)
                clearReconnectLocked(role)
                link(role, "connected", "Conectado")
                if (role == "actuator") {
                    val t = lastTemperature; val h = lastHumidity
                    if (t != null && h != null) {
                        val threshold = prefs.getString("threshold", "22.0")?.toDoubleOrNull() ?: 22.0
                        sendActuatorReading(t, h, t >= threshold)
                    }
                }
                Thread { readLoop(newSocket, role, generation) }.start()
            }
        } catch (e: Exception) {
            try { candidate?.close() } catch (_: Exception) { }
            var retry = false
            synchronized(connectionLock) {
                if (current()) {
                    setPending(role, null); setConnecting(role, false)
                    link(role, "error", "No se pudo conectar: ${e.message ?: "revisa alimentación y enlace"}")
                    retry = reconnectEnabled[role] == true
                }
            }
            if (retry) scheduleReconnect(role, generation)
        }
    }

    private fun readLoop(sock: BluetoothSocket, role: String, generation: Long) {
        try {
            BufferedReader(InputStreamReader(sock.inputStream, Charsets.UTF_8)).use { reader ->
                while (sock.isConnected) {
                    val line = reader.readLine() ?: break
                    synchronized(connectionLock) {
                        if (destroyed || !authenticated || socket(role) !== sock) return
                        if (role == "sensor" && line.trimStart().startsWith("SENS|")) {
                            val reading = IoTProtocol.parseSensorFrame(line)
                            if (reading != null) try {
                                val t = reading.temperature; val h = reading.humidity
                                lastTemperature = t; lastHumidity = h
                                val threshold = prefs.getString("threshold", "22.0")?.toDoubleOrNull() ?: 22.0
                                val state = if (t >= threshold) "ALERTA" else "OK"
                                db.add(t, h, state)
                                enqueueFirebaseSync()
                                reading(t, h, state)
                                sendActuatorReading(t, h, state == "ALERTA")
                            } catch (_: Exception) { status("No se pudo procesar o guardar la lectura.") }
                            else status("Llegó una lectura con formato no válido.")
                        } else if (role == "actuator" && line.trimStart().startsWith("ACK|")) {
                            val active = IoTProtocol.parseAlarmAck(line)
                            if (active != null) ack(active)
                            else status("Llegó una confirmación de alarma con formato no válido.")
                        } else status("${if (role == "sensor") "Emisor" else "Receptor"}: $line")
                    }
                }
            }
        } catch (_: Exception) { }
        finally {
            try { sock.close() } catch (_: Exception) { }
            var retry = false
            synchronized(connectionLock) {
                // Un lector anterior no debe borrar una conexión recién establecida.
                if (socket(role) === sock) {
                    setSocket(role, null)
                    if (role == "sensor") clearSensorReading()
                    link(role, "disconnected", "Desconectado")
                    retry = reconnectEnabled[role] == true && generations[role] == generation
                }
            }
            if (retry) scheduleReconnect(role, generation)
        }
    }

    private fun send(role: String, value: String, report: Boolean = true) {
        synchronized(connectionLock) {
            if (destroyed) return
            val sock = socket(role)
            if (sock == null || !sock.isConnected) {
                if (report) status("Conecta el ${if (role == "sensor") "emisor" else "receptor"} antes de enviar.")
                return
            }
            // Un único escritor conserva el orden y evita mezclar tramas RFCOMM.
            writeExecutor.execute {
                if (socket(role) !== sock || destroyed) return@execute
                try {
                    sock.outputStream.write((value.trim() + "\r\n").toByteArray(Charsets.UTF_8))
                    sock.outputStream.flush()
                    if (report) status("Orden enviada.")
                } catch (e: Exception) {
                    if (report) status("No se pudo enviar: ${e.message ?: "error Bluetooth"}")
                }
            }
        }
    }

    private fun clearSensorReading() {
        lastTemperature = null; lastHumidity = null
        send("actuator", "LCD_CLEAR", report = false)
        js("window.Monitor&&Monitor.clearReading()")
    }

    private fun disconnect(role: String) {
        synchronized(connectionLock) {
            disableReconnectLocked(role)
            generations[role] = generations.getValue(role) + 1
            if (role == "sensor") clearSensorReading()
            setConnecting(role, false)
            val active = socket(role); val inProgress = pending(role)
            setSocket(role, null); setPending(role, null)
            try { active?.close() } catch (_: Exception) { }
            try { inProgress?.close() } catch (_: Exception) { }
            link(role, "disconnected", "Desconectado")
        }
    }

    private fun socket(r: String) = if (r == "sensor") sensorSocket else actuatorSocket
    private fun setSocket(r: String, s: BluetoothSocket?) { if (r == "sensor") sensorSocket = s else actuatorSocket = s }
    private fun pending(r: String) = if (r == "sensor") sensorPending else actuatorPending
    private fun setPending(r: String, s: BluetoothSocket?) { if (r == "sensor") sensorPending = s else actuatorPending = s }
    private fun connecting(r: String) = if (r == "sensor") sensorConnecting else actuatorConnecting
    private fun setConnecting(r: String, v: Boolean) { if (r == "sensor") sensorConnecting = v else actuatorConnecting = v }

    private fun js(script: String) { runOnUiThread { if (!destroyed && ::web.isInitialized) web.evaluateJavascript(script, null) } }
    private fun status(msg: String) = js("window.Monitor&&Monitor.status(${JSONObject.quote(msg)})")
    private fun link(role: String, state: String, message: String) = js("window.Monitor&&Monitor.link(${JSONObject.quote(role)},${JSONObject.quote(state)},${JSONObject.quote(message)})")
    private fun reading(t: Double, h: Double, state: String) = js("window.Monitor&&Monitor.reading($t,$h,${JSONObject.quote(state)})")
    private fun ack(active: Boolean) = js("window.Monitor&&Monitor.ack(${active})")

    private fun sendActuatorReading(t: Double, h: Double, active: Boolean) {
        val row = String.format(Locale.US, "T:%.1fC H:%.1f%%", t, h)
        if (actuatorSocket?.isConnected == true) send("actuator", "ACT|LCD:$row|ALM:${if (active) 1 else 0}", report = false)
    }

    private fun enqueueFirebaseSync() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = OneTimeWorkRequestBuilder<FirebaseSyncWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(applicationContext).enqueueUniqueWork(
            FIREBASE_SYNC_WORK,
            ExistingWorkPolicy.KEEP,
            request
        )
    }

    private fun applyThreshold(value: Double) {
        synchronized(connectionLock) {
            val t = lastTemperature ?: return
            val h = lastHumidity ?: return
            val active = t >= value
            db.updateLatestStatus(active)
            enqueueFirebaseSync()
            reading(t, h, if (active) "ALERTA" else "OK")
            sendActuatorReading(t, h, active)
        }
    }

    private fun applyTheme(value: String) {
        val dark = when (value) {
            "dark" -> true
            "light" -> false
            else -> (resources.configuration.uiMode and 0x30) == 0x20
        }
        val barColor = (if (dark) "#171e2a" else "#ffffff").toColorInt()
        findViewById<android.view.View>(R.id.root).setBackgroundColor(barColor)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = if (Build.VERSION.SDK_INT >= 26) Color.TRANSPARENT else "#171e2a".toColorInt()
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.isAppearanceLightStatusBars = !dark
        controller.isAppearanceLightNavigationBars = !dark
        js("window.Monitor&&Monitor.setTheme(${JSONObject.quote(value)})")
    }

    private fun hash(password: String, salt: ByteArray): String = PasswordHash.derive(password, salt)

    inner class Bridge {
        @JavascriptInterface fun configured(): Boolean = synchronized(connectionLock) { !destroyed && db.hasAccount() }
        @JavascriptInterface fun createAccount(user: String, password: String): Boolean {
            if (user.trim().length < 2 || password.length < 6) return false
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val encodedSalt = android.util.Base64.encodeToString(salt, android.util.Base64.NO_WRAP)
            return try {
                val derived = hash(password, salt)
                synchronized(connectionLock) { !destroyed && db.createAccount(user.trim(), encodedSalt, derived) }
            }
            catch (_: java.security.GeneralSecurityException) { false }
        }
        @JavascriptInterface fun login(user: String, password: String): Boolean {
            authenticated = false
            val account = synchronized(connectionLock) { if (destroyed) null else db.account(user.trim()) } ?: return false
            val savedUser = account.first
            val salt = try { android.util.Base64.decode(account.second, android.util.Base64.NO_WRAP) } catch (_: Exception) { return false }
            authenticated = try {
                user.trim().equals(savedUser, true) && MessageDigest.isEqual(hash(password, salt).toByteArray(), account.third.toByteArray())
            } catch (_: java.security.GeneralSecurityException) { false }
            return authenticated
        }
        @JavascriptInterface fun getTheme() = prefs.getString("theme", "system") ?: "system"
        @JavascriptInterface fun setTheme(value: String) {
            if (value !in listOf("system", "light", "dark")) return
            runOnUiThread { if (!destroyed) { prefs.edit { putString("theme", value) }; applyTheme(value) } }
        }
        @JavascriptInterface fun connect(role: String) {
            if (role !in listOf("sensor", "actuator")) return
            runOnUiThread { if (authenticated && !destroyed) this@MainActivity.connect(role) }
        }
        @JavascriptInterface fun connectBoth() {
            runOnUiThread { if (authenticated && !destroyed) this@MainActivity.connectBoth() }
        }
        @JavascriptInterface fun disconnect(role: String) {
            if (authenticated && role in listOf("sensor", "actuator")) this@MainActivity.disconnect(role)
        }
        @JavascriptInterface fun disconnectBoth() {
            authenticated = false
            runOnUiThread {
                permissionAction = null
                this@MainActivity.disconnect("sensor")
                this@MainActivity.disconnect("actuator")
            }
        }
        @JavascriptInterface fun requestSensor() { if (authenticated) send("sensor", "GET_SENS") }
        @JavascriptInterface fun syncActuator() {
            if (!authenticated) return
            synchronized(connectionLock) {
                val t = lastTemperature; val h = lastHumidity
                if (t == null || h == null) { status("Primero conecta el sensor y espera una lectura."); return }
                val threshold = prefs.getString("threshold", "22.0")?.toDoubleOrNull() ?: 22.0
                sendActuatorReading(t, h, t >= threshold)
            }
        }
        @JavascriptInterface fun history(): String = synchronized(connectionLock) { if (authenticated && !destroyed) db.list().toString() else "[]" }
        @JavascriptInterface fun pendingSyncCount(): Int = synchronized(connectionLock) { if (authenticated && !destroyed) db.pendingSyncCount() else 0 }
        @JavascriptInterface fun firebaseConfigured(): Boolean = com.google.firebase.FirebaseApp.getApps(this@MainActivity).isNotEmpty()
        @JavascriptInterface fun clearHistory() { synchronized(connectionLock) { if (authenticated && !destroyed) db.clear() } }
        @JavascriptInterface fun saveThreshold(value: String) {
            if (!authenticated) return
            val parsed = value.toDoubleOrNull() ?: return
            if (parsed !in 15.0..35.0) return
            prefs.edit { putString("threshold", parsed.toString()) }
            applyThreshold(parsed)
        }
        @JavascriptInterface fun threshold(): String = prefs.getString("threshold", "22.0") ?: "22.0"
    }

    internal class ReadingDb(context: Context) : android.database.sqlite.SQLiteOpenHelper(context, "monitor_iot.db", null, 4) {
        override fun onCreate(db: android.database.sqlite.SQLiteDatabase) {
            db.execSQL("CREATE TABLE readings(id INTEGER PRIMARY KEY AUTOINCREMENT, timestamp INTEGER NOT NULL, temperature REAL NOT NULL, humidity REAL NOT NULL, status TEXT NOT NULL, sync_id TEXT NOT NULL UNIQUE, sync_state TEXT NOT NULL DEFAULT 'PENDING')")
            createAccountsTable(db)
        }
        override fun onUpgrade(db: android.database.sqlite.SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) createAccountsTable(db)
            if (oldVersion < 3) {
                createAccountsTable(db)
                db.execSQL("CREATE TABLE IF NOT EXISTS local_accounts(username TEXT PRIMARY KEY COLLATE NOCASE, salt TEXT NOT NULL, password_hash TEXT NOT NULL)")
                db.execSQL("INSERT OR IGNORE INTO local_accounts(username,salt,password_hash) SELECT username,salt,password_hash FROM local_account WHERE id=1")
            }
            if (oldVersion < 4) {
                db.execSQL("ALTER TABLE readings ADD COLUMN sync_id TEXT")
                db.execSQL("ALTER TABLE readings ADD COLUMN sync_state TEXT NOT NULL DEFAULT 'SYNCED'")
                db.rawQuery("SELECT id FROM readings WHERE sync_id IS NULL", null).use { c ->
                    while (c.moveToNext()) {
                        db.execSQL("UPDATE readings SET sync_id=? WHERE id=?", arrayOf(UUID.randomUUID().toString(), c.getLong(0)))
                    }
                }
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS idx_readings_sync_id ON readings(sync_id)")
            }
        }
        private fun createAccountsTable(db: android.database.sqlite.SQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS local_account(id INTEGER PRIMARY KEY CHECK(id = 1), username TEXT NOT NULL, salt TEXT NOT NULL, password_hash TEXT NOT NULL)")
        }
        fun migrateLocalAccount(username: String?, salt: String?, passwordHash: String?) {
            writableDatabase.execSQL("CREATE TABLE IF NOT EXISTS local_accounts(username TEXT PRIMARY KEY COLLATE NOCASE, salt TEXT NOT NULL, password_hash TEXT NOT NULL)")
            if (!username.isNullOrBlank() && !salt.isNullOrBlank() && !passwordHash.isNullOrBlank()) {
                createAccount(username, salt, passwordHash)
            }
        }
        fun hasAccount(): Boolean = readableDatabase.rawQuery("SELECT 1 FROM local_accounts LIMIT 1", null).use { it.moveToFirst() }
        fun account(username: String): Triple<String, String, String>? {
            readableDatabase.rawQuery("SELECT username,salt,password_hash FROM local_accounts WHERE username=? COLLATE NOCASE", arrayOf(username)).use { c ->
                if (c.moveToFirst()) return Triple(c.getString(0), c.getString(1), c.getString(2))
            }
            return null
        }
        fun createAccount(username: String, salt: String, passwordHash: String): Boolean {
            return try {
                writableDatabase.execSQL("INSERT INTO local_accounts(username,salt,password_hash) VALUES(?,?,?)", arrayOf(username, salt, passwordHash))
                true
            } catch (_: android.database.sqlite.SQLiteConstraintException) { false }
        }
        fun add(t: Double, h: Double, state: String) {
            writableDatabase.execSQL("INSERT INTO readings(timestamp,temperature,humidity,status,sync_id,sync_state) VALUES(?,?,?,?,?,'PENDING')", arrayOf(System.currentTimeMillis(), t, h, state, UUID.randomUUID().toString()))
        }
        fun updateLatestStatus(alert: Boolean) {
            writableDatabase.execSQL("UPDATE readings SET status=?, sync_state='PENDING' WHERE id=(SELECT id FROM readings ORDER BY timestamp DESC, id DESC LIMIT 1)", arrayOf(if (alert) "ALERTA" else "OK"))
        }
        data class PendingReading(val id: Long, val syncId: String, val timestamp: Long, val temperature: Double, val humidity: Double, val status: String)
        fun pendingSync(limit: Int): List<PendingReading> {
            val items = mutableListOf<PendingReading>()
            readableDatabase.rawQuery("SELECT id,sync_id,timestamp,temperature,humidity,status FROM readings WHERE sync_state='PENDING' ORDER BY id ASC LIMIT ?", arrayOf(limit.toString())).use { c ->
                while (c.moveToNext()) items += PendingReading(c.getLong(0), c.getString(1), c.getLong(2), c.getDouble(3), c.getDouble(4), c.getString(5))
            }
            return items
        }
        fun pendingSyncCount(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM readings WHERE sync_state='PENDING'", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        fun markSynced(id: Long) { writableDatabase.execSQL("UPDATE readings SET sync_state='SYNCED' WHERE id=?", arrayOf(id)) }
        fun list(): JSONArray {
            val result = JSONArray(); readableDatabase.rawQuery("SELECT timestamp,temperature,humidity,status FROM readings ORDER BY timestamp DESC, id DESC", null).use { c ->
                while (c.moveToNext()) result.put(JSONObject().put("timestamp", c.getLong(0)).put("temperature", c.getDouble(1)).put("humidity", c.getDouble(2)).put("status", c.getString(3)))
            }; return result
        }
        fun clear() { writableDatabase.delete("readings", null, null) }
    }

    override fun onDestroy() {
        synchronized(connectionLock) {
            destroyed = true
            authenticated = false
            permissionAction = null
            disconnect("sensor"); disconnect("actuator")
            connectionExecutor.shutdownNow(); writeExecutor.shutdownNow()
            db.close()
        }
        if (::web.isInitialized) {
            web.removeJavascriptInterface("Android")
            (web.parent as? android.view.ViewGroup)?.removeView(web)
            web.destroy()
        }
        super.onDestroy()
    }
    companion object {
        private const val LOCAL_PAGE = "file:///android_asset/index.html"
        private const val EMITTER_SUFFIX = ":26:E2"
        private const val RECEIVER_SUFFIX = ":26:39"
        private const val FIREBASE_SYNC_WORK = "firebase-reading-sync"
    }
}
