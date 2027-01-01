package com.f0x1d.logfox.feature.terminals.api.base

sealed interface TerminalType {
    val key: String

    data object Default : TerminalType {
        override val key = "default"
    }

    data object Root : TerminalType {
        override val key = "root"
    }

    data object Shizuku : TerminalType {
        override val key = "shizuku"
    }

    /**
     * Shell over a wireless ADB connection (pairing comes from the Android 11+ "Wireless
     * debugging" screen or from `adb tcpip 5555`). Needs no root and no Shizuku.
     */
    data object Adb : TerminalType {
        override val key = "adb"
    }

    companion object {
        // Adb appended last (the order is part of the settings list dialog)
        val entries: List<TerminalType> = listOf(Default, Root, Shizuku, Adb)

        fun fromKey(key: String): TerminalType = when (key) {
            Default.key -> Default
            Root.key -> Root
            Shizuku.key -> Shizuku
            Adb.key -> Adb
            else -> Default
        }
    }
}
