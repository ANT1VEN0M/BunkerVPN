package com.v2ray.ang.ui.main

/**
 * The primary button only connects or disconnects.
 * Auto-selection is a separate action so its ping batch cannot gate tunnel startup.
 */
internal enum class PrimaryConnectionAction {
    CONNECT,
    DISCONNECT,
}

internal fun primaryConnectionAction(isRunning: Boolean): PrimaryConnectionAction =
    if (isRunning) PrimaryConnectionAction.DISCONNECT else PrimaryConnectionAction.CONNECT
