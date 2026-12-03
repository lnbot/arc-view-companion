package com.overstuffed.arc_view_companion

import android.content.Context
import android.util.Log
import io.rebble.pebblekit2.client.DefaultPebbleInfoRetriever
import io.rebble.pebblekit2.client.DefaultPebbleSender
import io.rebble.pebblekit2.common.model.PebbleDictionary
import io.rebble.pebblekit2.common.model.PebbleDictionaryItem
import io.rebble.pebblekit2.common.model.TransmissionResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Identifies the data channel being synchronized to the watchface.
 */
enum class SyncChannel { ALARM, CALENDAR, TIMER }

/**
 * Reactive per-channel status of the most recent transmit attempt and the last successful sync.
 */
data class ChannelSyncStatus(
    /** Human-readable outcome of the most recent transmit attempt, or null if none has occurred yet. */
    val lastTransmitStatus: String? = null,
    /** Epoch millis of the last *successful* transmit, or null if never successfully synced. */
    val lastSuccessfulSyncTime: Long? = null,
)

/**
 * Coroutine-friendly wrapper around PebbleKit Android 2 (`io.rebble.pebblekit2`) for pushing data to
 * the Arc View watchface.
 *
 * **Sending.** Uses [DefaultPebbleSender.sendDataToPebble], which delivers the AppMessage to the
 * Pebble mobile app (e.g. Core Devices, `coredevices.coreapp`) over a bound service and returns the
 * per-watch [TransmissionResult] the watch reported. Because that call is a suspending request /
 * response, it gives us a real delivery outcome directly — no manual ACK/NACK broadcast receivers or
 * hand-rolled timeout bookkeeping are required.
 *
 * **Retry.** A single timeout ([TransmissionResult.FailedTimeout]) is retried up to [MAX_SEND_ATTEMPTS]
 * times (initial send + retries). Any other failure (watch not connected, NACK, different app open,
 * missing permission) is terminal and reported immediately.
 *
 * Sends are serialized through a [Mutex] so only one AppMessage is in flight to the Pebble app at a
 * time. All send methods launch on a background [CoroutineScope] and update the reactive per-channel
 * status flows.
 */
class PebbleCommunicationManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Serializes outgoing sends so only one AppMessage is in flight to the Pebble app at a time. */
    private val sendMutex = Mutex()

    /**
     * Lazily-created PebbleKit Android 2 (PK2) sender. Created on the first send using the context
     * supplied to that send and reused for the whole manager lifetime (it holds a bound service
     * connection, so it must not be recreated per send). Closed by [close].
     */
    private var sender: DefaultPebbleSender? = null

    /**
     * Lazily-created PebbleKit Android 2 (PK2) info retriever used for the connectivity check in
     * [isWatchConnected]. [DefaultPebbleInfoRetriever] is stateless (it just holds a Context and
     * delegates app discovery to the process-singleton `DefaultPebbleAndroidAppPicker`), has no
     * `close()`/`dispose()`, and is safe to reuse for the whole manager lifetime.
     */
    private var pk2InfoRetriever: DefaultPebbleInfoRetriever? = null

    // Reactive status of the most recent transmit for each channel.
    private val _alarmSyncStatus = MutableStateFlow(ChannelSyncStatus())
    val alarmSyncStatus: StateFlow<ChannelSyncStatus> = _alarmSyncStatus.asStateFlow()

    private val _calendarSyncStatus = MutableStateFlow(ChannelSyncStatus())
    val calendarSyncStatus: StateFlow<ChannelSyncStatus> = _calendarSyncStatus.asStateFlow()

    private val _timerSyncStatus = MutableStateFlow(ChannelSyncStatus())
    val timerSyncStatus: StateFlow<ChannelSyncStatus> = _timerSyncStatus.asStateFlow()

    /** Returns the [MutableStateFlow] backing the given [channel]. */
    private fun channelStatus(channel: SyncChannel): MutableStateFlow<ChannelSyncStatus> =
        when (channel) {
            SyncChannel.ALARM -> _alarmSyncStatus
            SyncChannel.CALENDAR -> _calendarSyncStatus
            SyncChannel.TIMER -> _timerSyncStatus
        }

    // ------------------------------------------------------------------
    // Connectivity
    // ------------------------------------------------------------------

    /**
     * Returns whether a Pebble/Rebble watch is currently connected.
     *
     * Uses [DefaultPebbleInfoRetriever.getConnectedWatches] (from `io.rebble.pebblekit2:client`).
     * PK2 resolves the installed Pebble mobile app (typically Core Devices, `coredevices.coreapp`)
     * through `DefaultPebbleAndroidAppPicker` (a `queryIntentServices` on the
     * `io.rebble.pebblekit2.SEND_DATA_TO_WATCH` intent), then queries its
     * `content://<app-package>.pebblekit/connectedWatches` content provider and maps each row to a
     * `ConnectedWatch`; a non-empty list means at least one watch is connected.
     *
     * Every failure (no Pebble app installed, [SecurityException], [IllegalArgumentException], etc.)
     * is logged and yields false — this method never crashes.
     */
    suspend fun isWatchConnected(context: Context): Boolean = withContext(Dispatchers.IO) {
        try {
            val retriever = pk2InfoRetriever
                ?: DefaultPebbleInfoRetriever(context.applicationContext).also {
                    pk2InfoRetriever = it
                }
            val watches = retriever.getConnectedWatches().first()
            Log.d(TAG, "isWatchConnected: PebbleKit2 reports ${watches.size} connected watch(es)")
            watches.isNotEmpty()
        } catch (e: Exception) {
            Log.e(TAG, "isWatchConnected: PebbleKit2 connectivity check failed: ${e.message}", e)
            false
        }
    }

    // ------------------------------------------------------------------
    // Send: public entry points
    // ------------------------------------------------------------------

    /**
     * Sends a single alarm epoch-second value to the watchface as key 111 (`uint32`).
     *
     * The [epochSeconds] value is truncated to 32 bits for compatibility with the watchface's C
     * uint32_t receiver.
     *
     * @param context application context for the PebbleKit send.
     * @param epochSeconds alarm timestamp as Unix epoch seconds.
     */
    fun sendAlarmSync(context: Context, epochSeconds: Long) {
        Log.d(TAG, "sendAlarmSync: sending alarm epoch=$epochSeconds")
        launchSend(
            channel = SyncChannel.ALARM,
            context = context,
            label = "alarm-sync",
            data = mapOf(
                PebbleMessageKeys.KEY_SYNC_ALARM to PebbleDictionaryItem.UInt32(epochSeconds.toUInt()),
            ),
        )
    }

    /**
     * Sends a list of calendar event epoch-second values as key 112 (`uint8[]`, little-endian
     * uint32).
     *
     * @param context application context for the PebbleKit send.
     * @param epochSecondList list of event timestamps as Unix epoch seconds.
     */
    fun sendCalendarSync(context: Context, epochSecondList: List<Long>) {
        val bytes = encodeEpochsAsUint8LittleEndian(epochSecondList)
        Log.d(TAG, "sendCalendarSync: sending ${epochSecondList.size} events (${bytes.size} bytes)")
        launchSend(
            channel = SyncChannel.CALENDAR,
            context = context,
            label = "calendar-sync",
            data = mapOf(
                PebbleMessageKeys.KEY_SYNC_CALENDAR to PebbleDictionaryItem.Bytes(bytes),
            ),
        )
    }

    /**
     * Sends a single timer finish epoch-second value to the watchface as key 113 (`uint32`).
     *
     * Pass `0` when no timer is currently running so the watch can clear any stale timer display
     * (mirroring the alarm channel's no-alarm behaviour). As with [sendAlarmSync], the value is
     * truncated to 32 bits for compatibility with the watchface's C uint32_t receiver.
     *
     * @param context application context for the PebbleKit send.
     * @param epochSeconds timer finish timestamp as Unix epoch seconds (0 clears the watch display).
     */
    fun sendTimerSync(context: Context, epochSeconds: Long) {
        Log.d(TAG, "sendTimerSync: sending timer epoch=$epochSeconds")
        launchSend(
            channel = SyncChannel.TIMER,
            context = context,
            label = "timer-sync",
            data = mapOf(
                PebbleMessageKeys.KEY_SYNC_TIMER to PebbleDictionaryItem.UInt32(epochSeconds.toUInt()),
            ),
        )
    }

    // ------------------------------------------------------------------
    // Send: internals
    // ------------------------------------------------------------------

    /** Launches a send (with retry) on the shared background scope. */
    private fun launchSend(
        channel: SyncChannel,
        context: Context,
        label: String,
        data: PebbleDictionary,
    ) {
        scope.launch {
            sendWithRetry(channel, context, label, data)
        }
    }

    /**
     * Sends [data] on [channel] and, on a timeout, retries the identical payload up to
     * [MAX_SEND_ATTEMPTS] times. Every attempt is serialized through [sendMutex] (held only for the
     * duration of the actual send, so a slow channel's retry loop never blocks the others between
     * attempts). The channel's status flow is updated with the optimistic in-flight state and then
     * the final outcome. `lastSuccessfulSyncTime` is only advanced on a genuine success.
     */
    private suspend fun sendWithRetry(
        channel: SyncChannel,
        context: Context,
        label: String,
        data: PebbleDictionary,
    ) {
        channelStatus(channel).value = channelStatus(channel).value.copy(
            lastTransmitStatus = "Sending…",
        )

        var attempt = 1
        while (true) {
            val outcome = sendMutex.withLock { sendOnce(context, label, data) }
            when (outcome) {
                SendOutcome.Success -> {
                    channelStatus(channel).value = channelStatus(channel).value.copy(
                        lastTransmitStatus = "Success",
                        lastSuccessfulSyncTime = System.currentTimeMillis(),
                    )
                    return
                }

                SendOutcome.Timeout -> {
                    if (attempt < MAX_SEND_ATTEMPTS) {
                        Log.w(
                            TAG,
                            "sendWithRetry: $label attempt $attempt/$MAX_SEND_ATTEMPTS timed out; " +
                                "retrying (${attempt + 1}/$MAX_SEND_ATTEMPTS).",
                        )
                        attempt++
                        channelStatus(channel).value = channelStatus(channel).value.copy(
                            lastTransmitStatus = "Retrying (attempt $attempt/$MAX_SEND_ATTEMPTS)",
                        )
                        continue
                    }
                    Log.w(
                        TAG,
                        "sendWithRetry: $label final attempt $attempt/$MAX_SEND_ATTEMPTS timed out; " +
                            "marking failed.",
                    )
                    channelStatus(channel).value = channelStatus(channel).value.copy(
                        lastTransmitStatus = "Failed (timeout)",
                    )
                    return
                }

                is SendOutcome.Failure -> {
                    channelStatus(channel).value = channelStatus(channel).value.copy(
                        lastTransmitStatus = outcome.message,
                    )
                    return
                }
            }
        }
    }

    /**
     * Performs a single PebbleKit 2 send and maps the returned [TransmissionResult]s to a
     * [SendOutcome].
     *
     * [DefaultPebbleSender.sendDataToPebble] returns a map of results keyed by watch, or `null` when
     * the Pebble mobile app is not reachable. When several watches are connected we treat the send as
     * successful only if every watch accepted it, otherwise the first failing watch's result decides
     * the outcome.
     */
    private suspend fun sendOnce(context: Context, label: String, data: PebbleDictionary): SendOutcome {
        val sender = sender
            ?: DefaultPebbleSender(context.applicationContext).also { sender = it }
        return try {
            val results = sender.sendDataToPebble(PebbleMessageKeys.WATCHFACE_UUID, data)
            Log.i(
                TAG,
                "$label -> PK2 send result: " +
                    (results?.mapValues { it.value::class.simpleName } ?: "null (Pebble app unreachable)"),
            )
            when {
                results == null -> SendOutcome.Failure("Failed (Pebble app not reachable)")
                results.isEmpty() -> SendOutcome.Failure("Failed (no connected watch)")
                results.values.all { it is TransmissionResult.Success } -> SendOutcome.Success
                else -> {
                    val failure = results.values.first { it !is TransmissionResult.Success }
                    if (failure is TransmissionResult.FailedTimeout) {
                        SendOutcome.Timeout
                    } else {
                        SendOutcome.Failure(describeFailure(failure))
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "$label PK2 send failed: ${e.message}", e)
            SendOutcome.Failure("Failed (${e.message ?: e.javaClass.simpleName})")
        }
    }

    /** Maps a non-success [TransmissionResult] to a human-readable status string. */
    private fun describeFailure(result: TransmissionResult): String = when (result) {
        is TransmissionResult.FailedWatchNotConnected -> "Failed (watch not connected)"
        is TransmissionResult.FailedWatchNacked -> "Failed (NACK from watch)"
        is TransmissionResult.FailedDifferentAppOpen -> "Failed (different app open on watch)"
        is TransmissionResult.FailedNoPermissions -> "Failed (no permission — add to companionApp)"
        is TransmissionResult.Unknown -> "Failed (unknown${result.message?.let { ": $it" } ?: ""})"
        else -> "Failed"
    }

    /** The outcome of a single PK2 send attempt. */
    private sealed interface SendOutcome {
        /** The watch accepted the message. */
        data object Success : SendOutcome

        /** The send timed out and may be retried. */
        data object Timeout : SendOutcome

        /** A terminal failure; [message] is the human-readable status. */
        data class Failure(val message: String) : SendOutcome
    }

    /** Closes the PK2 sender and cancels the background coroutine scope. */
    fun close() {
        try {
            sender?.close()
        } catch (e: Exception) {
            Log.w(TAG, "close: failed to close PK2 sender: ${e.message}", e)
        }
        sender = null
        pk2InfoRetriever = null
        scope.cancel()
        Log.d(TAG, "close: PebbleCommunicationManager released.")
    }

    private companion object {
        private const val TAG = PebbleMessageKeys.LOG_TAG

        /**
         * Maximum number of send attempts per payload (1 initial send + 2 timeout retries). A send is
         * retried only when it times out ([TransmissionResult.FailedTimeout]); every other failure is
         * terminal.
         */
        private const val MAX_SEND_ATTEMPTS = 3
    }
}
