package com.example.monitoriot

import org.junit.Assert.assertEquals
import org.junit.Test

class PasswordHashTest {
    @Test
    fun legacyAndNativeMatchKnownVectors() {
        val salt = "salt".toByteArray()
        val vectors = mapOf(
            "password" to "b77d7003dbed5d2b1f2b7fd03480004a49b12ef613eb01ccd79a51be683fb6a9",
            "contraseña🔒" to "451001a489b4b2181635cf32b828613d5bdb8eab4cf29da73f37adaf1fb825d9"
        )
        for ((password, expected) in vectors) {
            assertEquals(expected, PasswordHash.derive(password, salt))
            assertEquals(expected, PasswordHash.deriveLegacy(password, salt).joinToString("") { "%02x".format(it) })
        }
    }
}
