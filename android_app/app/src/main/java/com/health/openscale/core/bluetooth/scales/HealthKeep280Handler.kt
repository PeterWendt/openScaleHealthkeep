/*
 * openScale
 * Copyright (C) 2026 openScale contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.health.openscale.core.bluetooth.scales

import com.health.openscale.R
import com.health.openscale.core.data.MeasurementType
import com.health.openscale.core.bluetooth.data.ScaleMeasurement
import com.health.openscale.core.bluetooth.data.ScaleUser
import com.health.openscale.core.bluetooth.libs.StandardImpedanceLib
import com.health.openscale.core.service.ScannedDeviceInfo
import java.util.Date
import java.util.Locale
import java.util.UUID
import com.health.openscale.core.data.Bpm
import com.health.openscale.core.data.Kg
import com.health.openscale.core.data.Ohm
import com.health.openscale.core.data.Percent

/** Decoded final measurement of a Healthkeep 280 `0xA3` message. */
data class HealthKeepFinalMeasurement(
    val weightKg: Float,
    val heartRateBpm: Int,
    /** Whole-body impedance at ~50 kHz in ohm (foot-to-foot path). */
    val impedanceOhm: Float,
    /** Whole-body impedance at ~5 kHz in ohm, if segmental data is present. */
    val impedanceLowOhm: Float?,
)

/**
 * Healthkeep 280 / `healthkeep.smart_scale` body composition scale.
 *
 * Service 0xFFB0:
 *   0xFFB1 – command/profile write (App → Scale)
 *   0xFFB2 – live weight NOTIFY  (`0xA2`)
 *   0xFFB3 – status/final INDICATE (`0xA1`, `0xA0`, `0xA3`)
 *
 * Every 20-byte PDU is framed as:
 *   [0] message sequence, [1] payload length N, [2] fragment index,
 *   [3..18] message data chunk (command + payload, zero padded),
 *   [19] checksum = sum(bytes[3..18]) & 0x1F.
 * A message is `command + N payload bytes` and may span several PDUs; the final
 * measurement of this scale uses two PDUs (16 + 11 data bytes).
 *
 * Full `0xA3` payload (N = 26): marker 0x19, weight BE24 grams at [1..3],
 * heart rate at [4], word A BE16 whole ohm at [5..6], four limb impedances
 * BE16÷10 ohm at [7..14], word B BE16 whole ohm at [15..16], four limb
 * impedances BE16÷10 ohm at [17..24], trailing 0x00. Limb order is arm, arm,
 * leg, leg per frequency; frequency 1 ≈ 5 kHz, frequency 2 ≈ 50 kHz.
 * Whole-body (foot-to-foot) impedance = word A/B + the two leg impedances.
 *
 * A short `0xA3` variant (N = 8, single PDU) carries only marker, weight,
 * heart rate and one impedance word in whole ohms; see HealthKeep280HandlerTest.
 *
 * The scale does not send ready-made body composition. openScale derives it
 * with StandardImpedanceLib from the 50 kHz whole-body impedance and publishes
 * weight/impedance only when the estimate is implausible.
 */
class HealthKeep280Handler : ScaleDeviceHandler() {
    companion object {
        private val SUPPORT_CAPS = setOf(
            DeviceCapability.LIVE_WEIGHT_STREAM,
            DeviceCapability.BODY_COMPOSITION
        )
        private val SUPPORT = DeviceSupport(
            id = "healthkeep.smart_scale",
            displayName = "Healthkeep Smart Scale",
            capabilities = SUPPORT_CAPS,
            implemented = SUPPORT_CAPS,
            linkMode = LinkMode.CONNECT_GATT
        )

        /** Command byte marking the final measurement indication (weight + heart rate + impedance). */
        const val CMD_FINAL_MEASUREMENT = 0xA3

        /** Shortest live notification frame that carries a weight. */
        const val MIN_LIVE_FRAME_LEN = 9

        /** Shortest final indication frame that carries the full measurement. */
        const val MIN_FINAL_FRAME_LEN = 11

        private const val PDU_SIZE = 20
        private const val DATA_START = 3
        private const val DATA_END = 18 // inclusive
        private const val CHECKSUM_INDEX = 19

        /** Whole-body impedances outside this range are not fed to StandardImpedanceLib. */
        private const val MIN_PLAUSIBLE_IMPEDANCE = 300.0f
        private const val MAX_PLAUSIBLE_IMPEDANCE = 1000.0f

        /** Command byte at index 3 of an indication frame. */
        fun commandOf(frame: ByteArray): Int = frame[3].toInt() and 0xFF

        /** Status byte at index 4 of a live frame; 0x01 and 0x02 mean a weighing is in progress. */
        fun liveStatusOf(frame: ByteArray): Int = frame[4].toInt() and 0xFF

        /** Big-endian 24-bit weight in grams at bytes[6..8] of a live notification frame. */
        fun liveWeightKg(frame: ByteArray): Float = weightKgAt(frame, 6)

        /** Big-endian 24-bit weight in grams at bytes[5..7] of a final indication frame. */
        fun finalWeightKg(frame: ByteArray): Float = weightKgAt(frame, 5)

        /** Heart rate in bpm at byte[8] of a final indication frame; 0 means not measured. */
        fun finalHeartRateBpm(frame: ByteArray): Int = frame[8].toInt() and 0xFF

        /** Big-endian impedance at bytes[9..10] of a final indication frame, in ohms. */
        fun finalImpedanceOhm(frame: ByteArray): Int =
            ((frame[9].toInt() and 0xFF) shl 8) or (frame[10].toInt() and 0xFF)

        /** Message data chunk of a PDU (command + payload, zero padded). */
        fun pduData(pdu: ByteArray): ByteArray =
            pdu.copyOfRange(DATA_START, CHECKSUM_INDEX)

        /** PDU checksum: sum of data bytes (including padding) & 0x1F. */
        fun pduChecksum(pdu: ByteArray): Int {
            var sum = 0
            for (i in DATA_START..DATA_END) sum += pdu[i].toInt() and 0xFF
            return sum and 0x1F
        }

        fun pduChecksumValid(pdu: ByteArray): Boolean =
            pdu.size == PDU_SIZE && pduChecksum(pdu) == (pdu[CHECKSUM_INDEX].toInt() and 0xFF)

        /**
         * Parses a reassembled `0xA3` message (command byte + payload).
         * Returns null for other commands or truncated messages.
         */
        fun parseFinalMessage(message: ByteArray): HealthKeepFinalMeasurement? {
            if (message.size < 8 || (message[0].toInt() and 0xFF) != CMD_FINAL_MEASUREMENT) return null
            val payload = message.copyOfRange(1, message.size)
            if (payload.size < 7) return null

            val weightKg = readBE24(payload, 1) / 1000.0f
            val heartRate = payload[4].toInt() and 0xFF
            val impedanceWord = readBE16(payload, 5)

            if (payload.size >= 26) {
                // Full variant with segmental impedances at two frequencies.
                val wordB = readBE16(payload, 15)
                val legLow1 = readBE16(payload, 11) / 10.0
                val legLow2 = readBE16(payload, 13) / 10.0
                val legHigh1 = readBE16(payload, 21) / 10.0
                val legHigh2 = readBE16(payload, 23) / 10.0
                val impedanceLow = impedanceWord + legLow1 + legLow2
                val impedanceHigh = wordB + legHigh1 + legHigh2
                return HealthKeepFinalMeasurement(
                    weightKg = weightKg,
                    heartRateBpm = heartRate,
                    impedanceOhm = impedanceHigh.toFloat(),
                    impedanceLowOhm = impedanceLow.toFloat(),
                )
            }

            // Short variant: a single impedance word in whole ohms.
            return HealthKeepFinalMeasurement(
                weightKg = weightKg,
                heartRateBpm = heartRate,
                impedanceOhm = impedanceWord.toFloat(),
                impedanceLowOhm = null,
            )
        }

        private fun weightKgAt(frame: ByteArray, offset: Int): Float {
            val grams = ((frame[offset].toInt() and 0xFF) shl 16) or
                    ((frame[offset + 1].toInt() and 0xFF) shl 8) or
                    (frame[offset + 2].toInt() and 0xFF)
            return grams / 1000.0f
        }

        private fun readBE16(data: ByteArray, offset: Int): Int =
            ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

        private fun readBE24(data: ByteArray, offset: Int): Int =
            ((data[offset].toInt() and 0xFF) shl 16) or
                    ((data[offset + 1].toInt() and 0xFF) shl 8) or
                    (data[offset + 2].toInt() and 0xFF)
    }

    override val models = listOf(SUPPORT)

    private val SERVICE_UUID: UUID = uuid16(0xFFB0)
    private val WRITE_CHAR: UUID = uuid16(0xFFB1)
    private val NOTIFY_CHAR: UUID = uuid16(0xFFB2)
    private val INDICATE_CHAR: UUID = uuid16(0xFFB3)

    // Reassembly state for multi-PDU messages.
    private var rxCounter = -1
    private var rxExpected = 0
    private var rxBuffer = ByteArray(0)

    override fun supportFor(device: ScannedDeviceInfo): DeviceSupport? {
        val name = device.name.trim().uppercase(Locale.US)

        if (name.startsWith("HEALTHKEEP")) {
            return SUPPORT
        }

        return null
    }

    override fun onConnected(user: ScaleUser) {
        logI("Starting connection sequence for Healthkeep scale.")

        setNotifyOn(SERVICE_UUID, NOTIFY_CHAR)
        setNotifyOn(SERVICE_UUID, INDICATE_CHAR)

        val sex = if (user.gender.isMale()) 0x01 else 0x02
        val age = user.age
        val height = user.bodyHeight.toInt()

        val payload = byteArrayOf(
            0xAC.toByte(), 0x02.toByte(), 0xFB.toByte(),
            sex.toByte(), age.toByte(), height.toByte(),
            0xCC.toByte(), 0x00.toByte()
        )

        var checksum = 0
        for (i in 0..6) {
            checksum += payload[i].toInt() and 0xFF
        }
        payload[7] = (checksum and 0xFF).toByte()

        writeTo(SERVICE_UUID, WRITE_CHAR, payload, withResponse = true)
        userInfo(R.string.bt_info_step_on_scale)
    }

    override fun onNotification(characteristic: UUID, data: ByteArray, user: ScaleUser) {
        if (data.isEmpty()) return

        // 1. Live weight streaming: show the current value without storing a record per frame.
        if (characteristic == NOTIFY_CHAR && data.size >= MIN_LIVE_FRAME_LEN) {
            if (data.size == PDU_SIZE && !pduChecksumValid(data)) {
                logD("Ignoring live frame with invalid checksum")
                return
            }
            val status = liveStatusOf(data)

            if (status == 0x01 || status == 0x02) {
                userInfo(R.string.bluetooth_scale_info_measuring_weight, liveWeightKg(data))
            }
            return
        }

        // 2. Final measurement with BIA and impedance (indicated on FFB3).
        if (characteristic == INDICATE_CHAR) {
            onIndication(data, user)
        }
    }

    private fun onIndication(data: ByteArray, user: ScaleUser) {
        if (data.size != PDU_SIZE || !pduChecksumValid(data)) {
            logD("Ignoring indication with invalid checksum or length")
            return
        }

        val counter = data[0].toInt() and 0xFF
        val length = data[1].toInt() and 0xFF
        val fragment = data[2].toInt() and 0xFF

        if (fragment == 0) {
            rxCounter = -1
            rxExpected = 0
            rxBuffer = ByteArray(0)
            if (commandOf(data) != CMD_FINAL_MEASUREMENT) return

            val expected = 1 + length // command byte + payload
            val chunk = pduData(data)
            if (expected <= chunk.size) {
                handleFinalMessage(chunk.copyOf(expected), user)
            } else {
                rxCounter = counter
                rxExpected = expected
                rxBuffer = chunk
            }
            return
        }

        // Continuation fragment of a multi-PDU message.
        if (rxBuffer.isEmpty() || counter != rxCounter) return
        val needed = rxExpected - rxBuffer.size
        val chunk = pduData(data)
        rxBuffer += chunk.copyOf(minOf(needed, chunk.size))
        if (rxBuffer.size >= rxExpected) {
            val message = rxBuffer.copyOf(rxExpected)
            rxCounter = -1
            rxExpected = 0
            rxBuffer = ByteArray(0)
            handleFinalMessage(message, user)
        }
    }

    private fun handleFinalMessage(message: ByteArray, user: ScaleUser) {
        val result = parseFinalMessage(message) ?: return
        logI("Publishing final measurement: ${result.weightKg} kg, Impedance: ${result.impedanceOhm} Ohm, HR: ${result.heartRateBpm} bpm")

        val measurement = ScaleMeasurement().apply {
            this.userId = user.id
            this[MeasurementType.WEIGHT] = Kg(result.weightKg)
            this.dateTime = Date()
            if (result.heartRateBpm > 0) {
                this[MeasurementType.HEART_RATE] = Bpm(result.heartRateBpm)
            }
            this[MeasurementType.IMPEDANCE] = Ohm(result.impedanceOhm)
            result.impedanceLowOhm?.let { this[MeasurementType.IMPEDANCE_LOW] = Ohm(it) }
        }

        if (user.bodyHeight > 0 && user.age > 0 &&
            result.impedanceOhm >= MIN_PLAUSIBLE_IMPEDANCE &&
            result.impedanceOhm <= MAX_PLAUSIBLE_IMPEDANCE
        ) {
            val impedanceLib = StandardImpedanceLib(
                gender = user.gender,
                age = user.age,
                weightKg = result.weightKg.toDouble(),
                heightM = user.bodyHeight / 100.0,
                impedance = result.impedanceOhm.toDouble()
            )

            val fatPercentage = impedanceLib.totalFatPercentage
            if (fatPercentage in 0.0..75.0) {
                measurement[MeasurementType.BODY_FAT] = Percent(fatPercentage.toFloat())
                val waterPercentage = impedanceLib.totalBodyWaterPercentage
                if (waterPercentage in 0.0..80.0) {
                    measurement[MeasurementType.WATER] = Percent(waterPercentage.toFloat())
                }
                val musclePercentage = impedanceLib.skeletalMusclePercentage
                if (musclePercentage in 0.0..99.0) {
                    measurement[MeasurementType.MUSCLE] = Percent(musclePercentage.toFloat())
                }
                val boneMass = impedanceLib.boneMassKg
                if (boneMass in 0.0..10.0) {
                    measurement[MeasurementType.BONE] = Kg(boneMass.toFloat())
                }
            } else {
                logD("Body composition estimate implausible (fat=$fatPercentage %), publishing weight and impedance only")
            }
        }

        publish(measurement)
        requestDisconnect()
    }
}
