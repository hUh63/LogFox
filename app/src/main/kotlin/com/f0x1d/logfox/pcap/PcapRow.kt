package com.f0x1d.logfox.pcap

/**
 * One row of the import screen.
 *
 * The three kinds of row share one list (and one adapter) because they are three views of the
 * same capture and the screen only ever shows one kind at a time - three adapters would be three
 * copies of the same recycling code for no gain.
 */
sealed interface PcapRow {

    data class Dns(val record: PcapDnsRecord) : PcapRow

    data class Http(val transaction: PcapHttpTransaction) : PcapRow

    data class Stream(val stream: PcapTcpStream) : PcapRow
}
