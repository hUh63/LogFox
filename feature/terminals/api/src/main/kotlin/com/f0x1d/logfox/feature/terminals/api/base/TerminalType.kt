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
        // Appended at the end on purpose: the old `pref_selected_terminal_index` preference
        // stored an index into this list, so Default/Root/Shizuku must keep their positions
        // for the migration in TerminalSettingsLocalDataSourceImpl to stay correct.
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
