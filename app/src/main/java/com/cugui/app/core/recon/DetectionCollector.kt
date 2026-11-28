package com.cugui.app.core.recon

import com.cugui.app.core.model.ReaderEvent
import com.cugui.app.core.protocol.ChameleonProtocol
import com.cugui.app.core.protocol.DeviceActivity
import com.cugui.app.core.storage.AppRepository

/**
 * Pulls the emulator's MF1 detection log and stores new entries.
 * The firmware log is cumulative, so entries are de-duplicated by nonce data.
 */
object DetectionCollector {

    suspend fun poll(
        protocol: ChameleonProtocol,
        repository: AppRepository,
        enableDetection: Boolean = false
    ): Int {
        if (DeviceActivity.heavyOperation) return 0
        if (enableDetection && !protocol.isMf1DetectionMode()) {
            protocol.setMf1DetectionStatus(true)
        }
        if (!protocol.isMf1DetectionMode()) return 0
        val count = protocol.getMf1DetectionCount()
        if (count <= 0) return 0
        val results = protocol.getMf1DetectionResults(count)
        if (results.isEmpty()) return 0
        val now = System.currentTimeMillis()
        val events = results.map {
            ReaderEvent(
                timestamp = now,
                uid = it.uid,
                block = it.block,
                keyType = it.keyType,
                isNested = it.isNested,
                nt = it.nt,
                nr = it.nr,
                ar = it.ar
            )
        }
        return repository.addReaderEvents(events)
    }
}
