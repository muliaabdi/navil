package com.bandnav.android.service

import com.bandnav.android.model.BandPairingKey

/**
 * Pure parser/validator for Xiaomi Mi Band 9 `encryptKey` (32-hex) and optional MAC address.
 * Never logs or uploads raw keys.
 */
object MiFitnessKeyStore {
    private val keyRegex = Regex("""\b([A-Fa-f0-9]{32})\b""")
    private val namedKeyRegex = Regex(
        """(?:encryptKey|encrypt_key|authKey|auth_key|token)[^A-Fa-f0-9]{0,12}([A-Fa-f0-9]{32})""",
        RegexOption.IGNORE_CASE
    )
    private val macRegex = Regex("""\b([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})\b""")

    fun parse(rawInput: String, sourceLabel: String = "Manual Input"): Result<BandPairingKey> {
        val text = rawInput.trim()
        if (text.isEmpty()) {
            return Result.failure(IllegalArgumentException("Key is empty."))
        }

        val keyHex = namedKeyRegex.find(text)?.groupValues?.get(1)
            ?: keyRegex.find(text)?.groupValues?.get(1)
            ?: return Result.failure(
                IllegalArgumentException("Invalid format: 32 hex characters required (encryptKey).")
            )

        val mac = macRegex.find(text)?.groupValues?.get(1)?.uppercase()
        val name = when {
            text.contains("Smart Band 9", ignoreCase = true) -> "Xiaomi Smart Band 9"
            text.contains("Mi Band 9", ignoreCase = true) -> "Xiaomi Mi Band 9"
            else -> "Xiaomi Wearable"
        }

        return Result.success(
            BandPairingKey(
                keyHex = keyHex.lowercase(),
                macAddress = mac,
                deviceName = name,
                sourceLabel = sourceLabel
            )
        )
    }
}
