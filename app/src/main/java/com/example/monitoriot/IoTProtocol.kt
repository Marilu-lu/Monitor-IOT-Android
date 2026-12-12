package com.example.monitoriot

data class SensorReading(val temperature: Double, val humidity: Double)

/** Strict parsing for the text protocol shared by the two Arduino nodes and the APK. */
object IoTProtocol {
    fun parseSensorFrame(frame: String): SensorReading? {
        val fields = frame.trim().split('|')
        if (fields.size != 4 || fields[0] != "SENS" || fields[3] != "OK") return null

        val temperature = fields[1].toDoubleOrNull() ?: return null
        val humidity = fields[2].toDoubleOrNull() ?: return null
        if (!temperature.isFinite() || temperature !in -40.0..80.0) return null
        if (!humidity.isFinite() || humidity !in 0.0..100.0) return null

        return SensorReading(temperature, humidity)
    }

    fun parseAlarmAck(frame: String): Boolean? = when (frame.trim()) {
        "ACK|ALM:0" -> false
        "ACK|ALM:1" -> true
        else -> null
    }
}
