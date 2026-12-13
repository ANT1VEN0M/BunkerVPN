package com.v2ray.ang.ui.main

/**
 * The primary button must only connect or disconnect.
 * Server auto-selection is a separate action so a background ping run cannot block startup.
 */
internal enum class PrimaryConnectionAction {
    CONNECT,
    DISCONNECT,
}

internal fun primaryConnectionAction(isRunning: Boolean): PrimaryConnectionAction =
    if (isRunning) PrimaryConnectionAction.DISCONNECT else PrimaryConnectionAction.CONNECT
