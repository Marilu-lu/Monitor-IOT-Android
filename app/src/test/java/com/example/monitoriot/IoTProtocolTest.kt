package com.example.monitoriot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class IoTProtocolTest {
    @Test
    fun acceptsValidSensorFrame() {
        assertEquals(SensorReading(24.8, 45.8), IoTProtocol.parseSensorFrame("SENS|24.8|45.8|OK"))
    }

    @Test
    fun rejectsMalformedOrOutOfRangeSensorFrames() {
        listOf(
            "SENS|24.8|45.8|OK|EXTRA",
            "SENS|24.8|45.8|ERROR",
            "SENS|NaN|45.8|OK",
            "SENS|24.8|100.1|OK",
            "SENS|-41|45.8|OK",
            "SENS|24.8|oops|OK"
        ).forEach { assertNull(IoTProtocol.parseSensorFrame(it)) }
    }

    @Test
    fun acceptsOnlyExactAlarmAcknowledgements() {
        assertEquals(false, IoTProtocol.parseAlarmAck("ACK|ALM:0"))
        assertEquals(true, IoTProtocol.parseAlarmAck("ACK|ALM:1"))
        assertNull(IoTProtocol.parseAlarmAck("ACK|ALM:10"))
        assertNull(IoTProtocol.parseAlarmAck("ACK|ALM:1|EXTRA"))
        assertNull(IoTProtocol.parseAlarmAck("ACK|LCD:CLEAR"))
    }
}
