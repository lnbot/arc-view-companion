package com.overstuffed.arc_view_companion

import android.util.Log
import io.rebble.pebblekit2.client.BasePebbleListenerService
import io.rebble.pebblekit2.common.model.PebbleDictionary
import io.rebble.pebblekit2.common.model.ReceiveResult
import io.rebble.pebblekit2.common.model.WatchIdentifier
import java.util.UUID

/**
 * Receives AppMessages from the Arc View watchface via PebbleKit Android 2.
 *
 * This extends [BasePebbleListenerService], the PebbleKit 2 base class that is **bound** by the
 * Pebble mobile app (e.g. Core Devices, `coredevices.coreapp`) to deliver watch -> phone
 * AppMessages. The service is declared in `AndroidManifest.xml` with the
 * `io.rebble.pebblekit2.RECEIVE_DATA_FROM_WATCH` intent filter and `android:exported="true"` so the
 * separate Pebble app is allowed to bind it.
 *
 * PebbleKit 2 handles the AppMessage acknowledgement for us: whatever this service returns from
 * [onMessageReceived] is relayed back to the watch as the ACK/NACK for the incoming message, so we
 * no longer send ACKs/NACKs by hand.
 */
class PebbleListenerService : BasePebbleListenerService() {

    /**
     * Called when the watch sends an AppMessage to this companion app.
     *
     * Only messages from [PebbleMessageKeys.WATCHFACE_UUID] are handled; anything else is NACKed so
     * the watch learns the message was not processed. For our watchface, a message carrying
     * [PebbleMessageKeys.KEY_SYNC_REQUEST] triggers a full re-sync via
     * [SyncCoordinator.onWatchSyncRequested].
     *
     * @return [ReceiveResult.Ack] once the message has been handled (the watch then stops retrying),
     * or [ReceiveResult.Nack] for messages we do not accept.
     */
    override suspend fun onMessageReceived(
        watchappUUID: UUID,
        data: PebbleDictionary,
        watch: WatchIdentifier,
    ): ReceiveResult {
        if (watchappUUID != PebbleMessageKeys.WATCHFACE_UUID) {
            Log.w(TAG, "onMessageReceived: ignoring message from foreign watchapp $watchappUUID.")
            return ReceiveResult.Nack
        }

        Log.d(TAG, "onMessageReceived: watch=${watch.value} keys=${data.keys}")

        if (data.containsKey(PebbleMessageKeys.KEY_SYNC_REQUEST)) {
            Log.i(TAG, "onMessageReceived: sync request (key ${PebbleMessageKeys.KEY_SYNC_REQUEST}) from watch.")
            SyncCoordinator.onWatchSyncRequested()
        } else {
            Log.d(TAG, "onMessageReceived: message with no sync-request key; ignoring.")
        }

        return ReceiveResult.Ack
    }

    /** Called when the Arc View watchface is opened on a watch. */
    override fun onAppOpened(watchappUUID: UUID, watch: WatchIdentifier) {
        Log.i(TAG, "onAppOpened: watchapp=$watchappUUID watch=${watch.value}")
    }

    /** Called when the Arc View watchface is closed on a watch. */
    override fun onAppClosed(watchappUUID: UUID, watch: WatchIdentifier) {
        Log.i(TAG, "onAppClosed: watchapp=$watchappUUID watch=${watch.value}")
    }

    private companion object {
        private const val TAG = PebbleMessageKeys.LOG_TAG
    }
}
