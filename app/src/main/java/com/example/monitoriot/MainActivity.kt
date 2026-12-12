package com.example.monitoriot

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class MainActivity : AppCompatActivity() {
    private lateinit var web: WebView
    private val sppUuid = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    // Serial RFCOMM handshakes: avoid starting both HC-05 connections at once.
    private val connectionExecutor = Executors.newSingleThreadExecutor()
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
        if (ok) next?.invoke() else status("Android no concedió permiso para conectar por Bluetooth.")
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
        web.settings.allowFileAccess = true // Necesario para cargar el HTML empaquetado en assets.
        web.settings.allowContentAccess = false
        web.webChromeClient = WebChromeClient()
        web.webViewClient = WebViewClient()
        web.addJavascriptInterface(Bridge(), "Android")
        web.setBackgroundColor(Color.TRANSPARENT)
        db.migrateLocalAccount(
            prefs.getString("user", null),
            prefs.getString("salt", null),
            prefs.getString("hash", null)
        )
        if (db.hasAccount()) prefs.edit { remove("user"); remove("salt"); remove("hash") }
        val savedThreshold = prefs.getString("threshold", null)
        if (savedThreshold == null || savedThreshold == "28.0" || (savedThreshold.toDoubleOrNull() ?: 22.0) !in 15.0..35.0) {
            prefs.edit { putString("threshold", "22.0") }
        }
        web.loadUrl("file:///android_asset/index.html")
        applyTheme(prefs.getString("theme", "system") ?: "system")
    }

    private fun needBt(action: () -> Unit) {
        if (Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) action()
        else { permissionAction = action; permissionRequest.launch(Manifest.permission.BLUETOOTH_CONNECT) }
    }

    private fun connect(role: String) = needBt {
        connectionExecutor.execute { connectAuthorized(role) }
    }

    private fun connectBoth() = needBt {
        connectionExecutor.execute {
            connectAuthorized("sensor")
            connectAuthorized("actuator")
            status("Intentos de conexión al emisor y al receptor finalizados.")
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectAuthorized(role: String) {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) { link(role, "error", "Este teléfono no tiene Bluetooth."); return }
        val suffix = if (role == "sensor") EMITTER_SUFFIX else RECEIVER_SUFFIX
        val device: BluetoothDevice? = try { adapter.bondedDevices.firstOrNull { it.address.endsWith(suffix, true) } }
        catch (_: SecurityException) { null }
        if (device == null) { link(role, "error", "No aparece emparejado el HC-05 ${if (role == "sensor") "emisor" else "receptor"} (${suffix})."); return }
        if (socket(role)?.isConnected == true) { link(role, "connected", "Conectado"); return }
        if (connecting(role)) return
        setConnecting(role, true); link(role, "connecting", "Conectando…")
        var candidate: BluetoothSocket? = null
        try {
            candidate = device.createRfcommSocketToServiceRecord(sppUuid)
            setPending(role, candidate)
            candidate.connect()
            setPending(role, null)
            val connectedSocket = candidate ?: throw IllegalStateException("No se creó el socket Bluetooth")
            setSocket(role, connectedSocket)
            setConnecting(role, false)
            link(role, "connected", "Conectado")
            if (role == "actuator") {
                val t = lastTemperature; val h = lastHumidity
                if (t != null && h != null) {
                    val threshold = prefs.getString("threshold", "22.0")?.toDoubleOrNull() ?: 22.0
                    sendActuatorReading(t, h, t >= threshold)
                }
            }
            Thread { readLoop(connectedSocket, role) }.start()
        } catch (e: Exception) {
            try { candidate?.close() } catch (_: Exception) { }
            setPending(role, null); setConnecting(role, false)
            link(role, "error", "No se pudo conectar: ${e.message ?: "revisa alimentación y enlace"}")
        }
    }

    private fun readLoop(sock: BluetoothSocket, role: String) {
        try {
            BufferedReader(InputStreamReader(sock.inputStream, Charsets.UTF_8)).use { reader ->
                while (sock.isConnected) {
                    val line = reader.readLine() ?: break
                    if (role == "sensor" && line.trimStart().startsWith("SENS|")) {
                        val reading = IoTProtocol.parseSensorFrame(line)
                        if (reading != null) try {
                            val t = reading.temperature; val h = reading.humidity
                            lastTemperature = t; lastHumidity = h
                            val threshold = prefs.getString("threshold", "22.0")?.toDoubleOrNull() ?: 22.0
                            val state = if (t >= threshold) "ALERTA" else "OK"
                            db.add(t, h, state)
                            reading(t, h, state)
                            sendActuatorReading(t, h, state == "ALERTA")
                        } catch (_: Exception) { status("Llegó una lectura con formato no válido.") }
                    } else if (role == "actuator" && line.trimStart().startsWith("ACK|")) {
                        val active = IoTProtocol.parseAlarmAck(line)
                        if (active != null) ack(active)
                        else status("Llegó una confirmación de alarma con formato no válido.")
                    } else status("${if (role == "sensor") "Emisor" else "Receptor"}: $line")
                }
            }
        } catch (_: Exception) { }
        finally {
            try { sock.close() } catch (_: Exception) { }
            if (socket(role) === sock) setSocket(role, null)
            if (role == "sensor") {
                lastTemperature = null; lastHumidity = null
                send("actuator", "LCD_CLEAR")
                js("window.Monitor&&Monitor.clearReading()")
            }
            link(role, "disconnected", "Desconectado")
        }
    }

    private fun send(role: String, value: String, report: Boolean = true) {
        val sock = socket(role)
        if (sock == null || !sock.isConnected) { if (report) status("Conecta el ${if (role == "sensor") "emisor" else "receptor"} antes de enviar."); return }
        Thread {
            try { sock.outputStream.write((value.trim() + "\r\n").toByteArray(Charsets.UTF_8)); sock.outputStream.flush(); if (report) status("Orden enviada.") }
            catch (e: Exception) { if (report) status("No se pudo enviar: ${e.message ?: "error Bluetooth"}") }
        }.start()
    }

    private fun disconnect(role: String) {
        if (role == "sensor") {
            send("actuator", "LCD_CLEAR")
            lastTemperature = null; lastHumidity = null
            js("window.Monitor&&Monitor.clearReading()")
        }
        setConnecting(role, false)
        try { socket(role)?.close() } catch (_: Exception) { }
        try { pending(role)?.close() } catch (_: Exception) { }
        setSocket(role, null); setPending(role, null)
        link(role, "disconnected", "Desconectado")
    }

    private fun socket(r: String) = if (r == "sensor") sensorSocket else actuatorSocket
    private fun setSocket(r: String, s: BluetoothSocket?) { if (r == "sensor") sensorSocket = s else actuatorSocket = s }
    private fun pending(r: String) = if (r == "sensor") sensorPending else actuatorPending
    private fun setPending(r: String, s: BluetoothSocket?) { if (r == "sensor") sensorPending = s else actuatorPending = s }
    private fun connecting(r: String) = if (r == "sensor") sensorConnecting else actuatorConnecting
    private fun setConnecting(r: String, v: Boolean) { if (r == "sensor") sensorConnecting = v else actuatorConnecting = v }

    private fun js(script: String) { runOnUiThread { if (::web.isInitialized) web.evaluateJavascript(script, null) } }
    private fun status(msg: String) = js("window.Monitor&&Monitor.status(${JSONObject.quote(msg)})")
    private fun link(role: String, state: String, message: String) = js("window.Monitor&&Monitor.link(${JSONObject.quote(role)},${JSONObject.quote(state)},${JSONObject.quote(message)})")
    private fun reading(t: Double, h: Double, state: String) = js("window.Monitor&&Monitor.reading($t,$h,${JSONObject.quote(state)})")
    private fun ack(active: Boolean) = js("window.Monitor&&Monitor.ack(${active})")

    private fun sendActuatorReading(t: Double, h: Double, active: Boolean) {
        val row = String.format(Locale.US, "T:%.1fC H:%.1f%%", t, h)
        if (actuatorSocket?.isConnected == true) send("actuator", "ACT|LCD:$row|ALM:${if (active) 1 else 0}", report = false)
    }

    private fun applyThreshold(value: Double) {
        val t = lastTemperature ?: return
        val h = lastHumidity ?: return
        val active = t >= value
        db.updateLatestStatus(active)
        reading(t, h, if (active) "ALERTA" else "OK")
        sendActuatorReading(t, h, active)
    }

    private fun applyTheme(value: String) {
        val dark = when (value) { "dark" -> true; "light" -> false; else -> (resources.configuration.uiMode and 0x30) == 0x20 }
        window.statusBarColor = Color.parseColor(if (dark) "#171e2a" else "#ffffff")
        window.navigationBarColor = Color.parseColor(if (dark) "#171e2a" else "#ffffff")
        if (Build.VERSION.SDK_INT >= 23) window.decorView.systemUiVisibility = if (dark) 0 else android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        js("window.Monitor&&Monitor.setTheme(${JSONObject.quote(value)})")
    }

    private fun hash(password: String, salt: ByteArray): String {
        val spec = PBEKeySpec(password.toCharArray(), salt, 120_000, 256)
        val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        spec.clearPassword(); return bytes.joinToString("") { "%02x".format(it) }
    }

    inner class Bridge {
        @JavascriptInterface fun configured(): Boolean = db.hasAccount()
        @JavascriptInterface fun createAccount(user: String, password: String): Boolean {
            if (user.trim().length < 2 || password.length < 6) return false
            val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
            val encodedSalt = android.util.Base64.encodeToString(salt, android.util.Base64.NO_WRAP)
            return db.createAccount(user.trim(), encodedSalt, hash(password, salt))
        }
        @JavascriptInterface fun login(user: String, password: String): Boolean {
            val account = db.account(user.trim()) ?: return false
            val savedUser = account.first
            val salt = try { android.util.Base64.decode(account.second, android.util.Base64.NO_WRAP) } catch (_: Exception) { return false }
            return user.trim().equals(savedUser, true) && MessageDigest.isEqual(hash(password, salt).toByteArray(), account.third.toByteArray())
        }
        @JavascriptInterface fun getTheme() = prefs.getString("theme", "system") ?: "system"
        @JavascriptInterface fun setTheme(value: String) { prefs.edit { putString("theme", value) }; applyTheme(value) }
        @JavascriptInterface fun connect(role: String) { this@MainActivity.connect(if (role == "sensor") "sensor" else "actuator") }
        @JavascriptInterface fun connectBoth() { this@MainActivity.connectBoth() }
        @JavascriptInterface fun disconnect(role: String) { this@MainActivity.disconnect(if (role == "sensor") "sensor" else "actuator") }
        @JavascriptInterface fun disconnectBoth() { disconnect("sensor"); disconnect("actuator") }
        @JavascriptInterface fun requestSensor() { send("sensor", "GET_SENS") }
        @JavascriptInterface fun syncActuator() {
            val t = lastTemperature; val h = lastHumidity
            if (t == null || h == null) { status("Primero conecta el sensor y espera una lectura."); return }
            val threshold = prefs.getString("threshold", "22.0")?.toDoubleOrNull() ?: 22.0
            sendActuatorReading(t, h, t >= threshold)
        }
        @JavascriptInterface fun history(): String = db.list().toString()
        @JavascriptInterface fun clearHistory() { db.clear() }
        @JavascriptInterface fun saveThreshold(value: String) {
            val parsed = value.toDoubleOrNull() ?: return
            if (parsed !in 15.0..35.0) return
            prefs.edit { putString("threshold", parsed.toString()) }
            applyThreshold(parsed)
        }
        @JavascriptInterface fun threshold(): String = prefs.getString("threshold", "22.0") ?: "22.0"
    }

    private class ReadingDb(context: Context) : android.database.sqlite.SQLiteOpenHelper(context, "monitor_iot.db", null, 3) {
        override fun onCreate(db: android.database.sqlite.SQLiteDatabase) {
            db.execSQL("CREATE TABLE readings(id INTEGER PRIMARY KEY AUTOINCREMENT, timestamp INTEGER NOT NULL, temperature REAL NOT NULL, humidity REAL NOT NULL, status TEXT NOT NULL)")
            createAccountsTable(db)
        }
        override fun onUpgrade(db: android.database.sqlite.SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) createAccountsTable(db)
            if (oldVersion < 3) {
                createAccountsTable(db)
                db.execSQL("CREATE TABLE IF NOT EXISTS local_accounts(username TEXT PRIMARY KEY COLLATE NOCASE, salt TEXT NOT NULL, password_hash TEXT NOT NULL)")
                db.execSQL("INSERT OR IGNORE INTO local_accounts(username,salt,password_hash) SELECT username,salt,password_hash FROM local_account WHERE id=1")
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
            writableDatabase.execSQL("INSERT INTO readings(timestamp,temperature,humidity,status) VALUES(?,?,?,?)", arrayOf(System.currentTimeMillis(), t, h, state))
        }
        fun updateLatestStatus(alert: Boolean) {
            writableDatabase.execSQL("UPDATE readings SET status=? WHERE id=(SELECT id FROM readings ORDER BY timestamp DESC LIMIT 1)", arrayOf(if (alert) "ALERTA" else "OK"))
        }
        fun list(): JSONArray {
            val result = JSONArray(); readableDatabase.rawQuery("SELECT timestamp,temperature,humidity,status FROM readings ORDER BY timestamp DESC", null).use { c ->
                while (c.moveToNext()) result.put(JSONObject().put("timestamp", c.getLong(0)).put("temperature", c.getDouble(1)).put("humidity", c.getDouble(2)).put("status", c.getString(3)))
            }; return result
        }
        fun clear() { writableDatabase.delete("readings", null, null) }
    }

    override fun onDestroy() { disconnect("sensor"); disconnect("actuator"); connectionExecutor.shutdownNow(); db.close(); super.onDestroy() }
    companion object { private const val EMITTER_SUFFIX = ":26:E2"; private const val RECEIVER_SUFFIX = ":26:39" }
}
