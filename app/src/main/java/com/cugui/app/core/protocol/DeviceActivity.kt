package com.cugui.app.core.protocol

/**
 * Shared flag so background pollers (device sync, reader recon, logging service)
 * stop issuing commands while a long RF operation (key check, recovery, dump)
 * owns the link. This prevents BLE congestion and disconnects.
 */
object DeviceActivity {
    @Volatile var heavyOperation: Boolean = false
}
