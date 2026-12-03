package com.overstuffed.arc_view_companion

import io.rebble.pebblekit2.common.model.PebbleDictionary
import java.util.UUID

/**
 * Shared constants for the Arc View Pebble watchface companion.
 *
 * These keys must agree exactly with the values defined on the watchface (C) side of
 * the AppMessage protocol.
 *
 * Keys are [UInt] because PebbleKit Android 2 models an AppMessage as a [PebbleDictionary]
 * (`Map<UInt, PebbleDictionaryItem>`), i.e. dictionary keys are unsigned 32-bit integers.
 */
object PebbleMessageKeys {

    /** Log tag used across all Arc View Companion components. */
    const val LOG_TAG = "ArcCompanion"

    /** UUID of the "Arc View" watchface this app talks to. */
    val WATCHFACE_UUID: UUID = UUID.fromString("c4b040f4-ea4c-481c-8050-355006f5804d")

    /** `uint32`: Next alarm epoch seconds, phone -> watch. */
    val KEY_SYNC_ALARM: UInt = 111u

    /** `uint8[]`: Encoded list of calendar event epoch seconds (little-endian uint32), phone -> watch. */
    val KEY_SYNC_CALENDAR: UInt = 112u

    /** `uint32`: Active timer finish epoch seconds, phone -> watch. 0 clears the watch's timer display. */
    val KEY_SYNC_TIMER: UInt = 113u

    /** `uint8`: Flag sent by the watch -> phone to request a re-sync. */
    val KEY_SYNC_REQUEST: UInt = 110u
}

/**
 * Encodes a list of epoch-second values into a single [ByteArray] of 32-bit unsigned integers stored
 * in **little-endian** byte order (least-significant byte first), exactly as the watchface expects
 * for [PebbleMessageKeys.KEY_SYNC_CALENDAR].
 *
 * For each timestamp only the lower 32 bits are kept (`uint32` semantics), so values beyond the year
 * 2106 wrap as the C watchface expects.
 *
 * Example: `epochSeconds = [1700000000L]` (0x655B9A00) produces `[0x00, 0x9A, 0x5B, 0x65]`.
 */
fun encodeEpochsAsUint8LittleEndian(epochSeconds: List<Long>): ByteArray {
    return ByteArray((epochSeconds.size + 1) * 4).also { out ->
        epochSeconds.forEachIndexed { index, epoch ->
            val u32 = epoch.toUInt() // keep only the lower 32 bits (uint32 semantics)
            val base = index * 4
            out[base] = (u32 and 0xFFU).toByte()
            out[base + 1] = ((u32 shr 8) and 0xFFU).toByte()
            out[base + 2] = ((u32 shr 16) and 0xFFU).toByte()
            out[base + 3] = ((u32 shr 24) and 0xFFU).toByte()
        }

        // uint32 list ends with a 0 value
        val endIdx = out.size;
        for (i in 1..4) {
            out[endIdx - i] = 0;
        }
    }
}
