//! Capture file analysis (pcap, pcapng, snoop): packets, DNS, HTTP transactions and TCP streams.
//!
//! This is the Rust replacement for the Kotlin `PcapAnalyzer`, `PcapPacketParser`,
//! `PcapTcpTracker`, `PcapHttpParser` and `PcapDns` code that used to run on the JVM. The whole
//! parser is streaming: bytes are fed in chunks, records are parsed as soon as they are complete
//! and no more than one record is buffered, so a 64 MB capture costs the same heap as a 64 KB one.
//!
//! The semantics (limits, notes, counters, ordering, edge cases) mirror the Kotlin code it
//! replaces; the unit tests at the bottom build captures byte by byte and check the result.

pub mod dns;
pub mod packet;
pub mod tcp;

#[cfg(test)]
mod tests;

use std::collections::HashSet;

use dns::{is_dns_port, parse_dns, DnsRecord};
use packet::{
    is_supported_link, link_type_name, parse_packet, read_tcp, read_udp, AddressCache,
};
use tcp::{Endpoint, TcpTracker, TcpStreamRow, HttpTransactionRow};

const MAX_RECORD_BYTES: u64 = 16 * 1024 * 1024;
const MAX_BLOCK_BYTES: u64 = 16 * 1024 * 1024;
const MAX_INTERFACES_PER_SECTION: usize = 256;
const MAX_ADDRESSES: usize = 4_096;
const PCAPNG_MIN_BLOCK: u64 = 12;

const PCAP_MAGIC_MICROSECOND_LITTLE: u32 = 0xD4C3B2A1;
const PCAP_MAGIC_MICROSECOND_BIG: u32 = 0xA1B2C3D4;
const PCAP_MAGIC_NANOSECOND_LITTLE: u32 = 0x4D3CB2A1;
const PCAP_MAGIC_NANOSECOND_BIG: u32 = 0xA1B23C4D;
const PCAPNG_SECTION_HEADER: u32 = 0x0A0D0D0A;
const PCAPNG_BYTE_ORDER_MAGIC_LITTLE: u32 = 0x4D3C2B1A;
const PCAPNG_BYTE_ORDER_MAGIC_BIG: u32 = 0x1A2B3C4D;
const PCAPNG_INTERFACE_DESCRIPTION: u32 = 1;
const PCAPNG_OBSOLETE_PACKET: u32 = 2;
const PCAPNG_SIMPLE_PACKET: u32 = 3;
const PCAPNG_ENHANCED_PACKET: u32 = 6;
const PCAPNG_OPTION_END: u16 = 0;
const PCAPNG_OPTION_IF_TSRESOL: u16 = 9;
const PCAPNG_OPTION_IF_TSOFFSET: u16 = 14;
const PCAPNG_EPB_HEADER_BYTES: usize = 20;
const DEFAULT_SCALE_MS: f64 = 1e-3;
const SNOOP_MAGIC_PREFIX: u32 = 0x736E6F6F;
const SNOOP_LINK_ETHERNET: u16 = 1;
const FORMAT_PCAP: &str = "pcap";
const FORMAT_PCAPNG: &str = "pcapng";
const FORMAT_SNOOP: &str = "snoop";
const BYTE_ORDER_LITTLE: &str = "little";
const BYTE_ORDER_BIG: &str = "big";
const PROTOCOL_TCP: u8 = 6;
const PROTOCOL_UDP: u8 = 17;
const UNKNOWN_TIMESTAMP: i64 = -1;
const DNS_TCP_MAX_BUFFER: usize = 64 * 1024;
const DNS_TCP_MAX_MESSAGE: usize = 16 * 1024;
const DNS_TCP_MAX_STREAMS: usize = 64;

#[derive(Clone, Copy, Debug)]
pub struct Limits {
    pub max_file_bytes: u64,
    pub max_packets: u32,
    pub max_streams: usize,
    pub max_stream_bytes: usize,
    pub max_dns_records: usize,
    pub max_http_transactions: usize,
}

impl Default for Limits {
    fn default() -> Self {
        Self {
            max_file_bytes: 64 * 1024 * 1024,
            max_packets: 200_000,
            max_streams: 2000,
            max_stream_bytes: 256 * 1024,
            max_dns_records: 2000,
            max_http_transactions: 500,
        }
    }
}

fn u16_at(data: &[u8], offset: usize, little: bool) -> u16 {
    if offset + 2 > data.len() {
        return 0;
    }

    let bytes = [data[offset], data[offset + 1]];

    if little {
        u16::from_le_bytes(bytes)
    } else {
        u16::from_be_bytes(bytes)
    }
}

fn u32_at(data: &[u8], offset: usize, little: bool) -> u32 {
    if offset + 4 > data.len() {
        return 0;
    }

    let bytes = [
        data[offset],
        data[offset + 1],
        data[offset + 2],
        data[offset + 3],
    ];

    if little {
        u32::from_le_bytes(bytes)
    } else {
        u32::from_be_bytes(bytes)
    }
}

fn format_bytes(bytes: u64) -> String {
    if bytes >= 1024 * 1024 {
        format!("{} MB", bytes / (1024 * 1024))
    } else if bytes >= 1024 {
        format!("{} KB", bytes / 1024)
    } else {
        format!("{} bytes", bytes)
    }
}

fn to_timestamp_ms(seconds: u32, fraction: u32, nanosecond: bool) -> i64 {
    seconds as i64 * 1000
        + if nanosecond {
            fraction as i64 / 1_000_000
        } else {
            fraction as i64 / 1_000
        }
}

// ---- notes -------------------------------------------------------------------------------

/// Distinct notes kept per summary; identical notes are counted instead of repeated.
struct NoteBuffer {
    counts: Vec<(String, u32)>,
    dropped: u32,
}

impl NoteBuffer {
    fn new() -> Self {
        Self {
            counts: Vec::new(),
            dropped: 0,
        }
    }

    fn add(&mut self, message: impl Into<String>) {
        let message = message.into();

        if let Some((_, count)) = self.counts.iter_mut().find(|(key, _)| *key == message) {
            *count += 1;

            return;
        }

        if self.counts.len() >= 8 {
            self.dropped += 1;

            return;
        }

        self.counts.push((message, 1));
    }

    fn add_all(&mut self, other: &NoteBuffer) {
        for (message, count) in &other.counts {
            for _ in 0..*count {
                self.add(message.clone());
            }
        }

        self.dropped += other.dropped;
    }

    fn clear(&mut self) {
        self.counts.clear();
        self.dropped = 0;
    }

    fn to_list(&self) -> Vec<String> {
        let mut out: Vec<String> = self
            .counts
            .iter()
            .map(|(message, count)| {
                if *count > 1 {
                    format!("{} (x{})", message, count)
                } else {
                    message.clone()
                }
            })
            .collect();

        if self.dropped > 0 {
            out.push(format!("{} further notes were dropped", self.dropped));
        }

        out
    }
}

// ---- collector ---------------------------------------------------------------------------

struct DnsTcpKey {
    server: Endpoint,
    client: Endpoint,
}

impl PartialEq for DnsTcpKey {
    fn eq(&self, other: &Self) -> bool {
        self.server == other.server && self.client == other.client
    }
}

#[derive(Default)]
struct DnsTcpBuffer {
    data: Vec<u8>,
}

struct Collector {
    link_type: u16,
    limits: Limits,
    format: &'static str,
    byte_order: &'static str,
    nanosecond: bool,
    tracker: TcpTracker,
    dns: Vec<DnsRecord>,
    tcp_dns: Vec<(DnsTcpKey, DnsTcpBuffer)>,
    addresses: HashSet<String>,
    address_limit_noted: bool,
    notes: NoteBuffer,
    packets: u32,
    stopped_early: bool,
    ip_packets: u32,
    ipv4_packets: u32,
    ipv6_packets: u32,
    tcp_packets: u32,
    udp_packets: u32,
    other_packets: u32,
    fragments: u32,
    truncated_packets: u32,
    dns_packets: u32,
    first_timestamp_ms: i64,
    last_timestamp_ms: i64,
    address_cache: AddressCache,
}

impl Collector {
    fn new(
        link_type: u16,
        limits: Limits,
        format: &'static str,
        byte_order: &'static str,
        nanosecond: bool,
    ) -> Self {
        Self {
            link_type,
            limits,
            format,
            byte_order,
            nanosecond,
            tracker: TcpTracker::new(limits.max_streams, limits.max_stream_bytes),
            dns: Vec::new(),
            tcp_dns: Vec::new(),
            addresses: HashSet::new(),
            address_limit_noted: false,
            notes: NoteBuffer::new(),
            packets: 0,
            stopped_early: false,
            ip_packets: 0,
            ipv4_packets: 0,
            ipv6_packets: 0,
            tcp_packets: 0,
            udp_packets: 0,
            other_packets: 0,
            fragments: 0,
            truncated_packets: 0,
            dns_packets: 0,
            first_timestamp_ms: 0,
            last_timestamp_ms: 0,
            address_cache: AddressCache::default(),
        }
    }

    fn on_packet(&mut self, timestamp_ms: i64, packet: &[u8], link_type: u16, length: usize) {
        self.packets += 1;

        if timestamp_ms > 0 {
            if self.first_timestamp_ms == 0 || timestamp_ms < self.first_timestamp_ms {
                self.first_timestamp_ms = timestamp_ms;
            }

            if timestamp_ms > self.last_timestamp_ms {
                self.last_timestamp_ms = timestamp_ms;
            }
        }

        let ip = match parse_packet(link_type, packet, length, &mut self.address_cache) {
            Some(ip) => ip,
            None => {
                self.other_packets += 1;

                return;
            }
        };

        self.ip_packets += 1;

        if ip.version == 4 {
            self.ipv4_packets += 1;
        } else {
            self.ipv6_packets += 1;
        }

        if self.addresses.len() < MAX_ADDRESSES {
            self.addresses.insert(ip.source_address.clone());
            self.addresses.insert(ip.destination_address.clone());
        } else if !self.address_limit_noted {
            self.address_limit_noted = true;
            self.notes.add(format!(
                "address table limit of {} reached, extra addresses not counted",
                MAX_ADDRESSES
            ));
        }

        if ip.truncated {
            self.truncated_packets += 1;
        }

        if ip.fragmented {
            self.fragments += 1;

            if ip.non_first_fragment {
                return;
            }
        }

        match ip.protocol {
            PROTOCOL_TCP => self.on_tcp(timestamp_ms, packet, &ip),
            PROTOCOL_UDP => self.on_udp(timestamp_ms, packet, &ip),
            _ => self.other_packets += 1,
        }
    }

    fn on_tcp(&mut self, timestamp_ms: i64, packet: &[u8], ip: &packet::IpPacket) {
        let header = match read_tcp(packet, ip.l4_offset, ip.l4_length) {
            Some(header) => header,
            None => {
                self.other_packets += 1;

                return;
            }
        };

        self.tcp_packets += 1;

        let source = Endpoint::new(&ip.source_address, header.source_port);
        let destination = Endpoint::new(&ip.destination_address, header.destination_port);

        self.tracker.on_segment(
            timestamp_ms,
            &source,
            &destination,
            header.sequence,
            header.flags,
            packet,
            header.payload_offset,
            header.payload_length,
        );

        if header.payload_length > 0
            && (is_dns_port(source.port) || is_dns_port(destination.port))
        {
            self.collect_dns_over_tcp(
                timestamp_ms,
                &source,
                &destination,
                packet,
                header.payload_offset,
                header.payload_length,
            );
        }
    }

    #[allow(clippy::too_many_arguments)]
    fn collect_dns_over_tcp(
        &mut self,
        timestamp_ms: i64,
        source: &Endpoint,
        destination: &Endpoint,
        payload: &[u8],
        offset: usize,
        length: usize,
    ) {
        let server_is_source = is_dns_port(source.port);

        if server_is_source == is_dns_port(destination.port) {
            return;
        }

        let (server, client) = if server_is_source {
            (source.clone(), destination.clone())
        } else {
            (destination.clone(), source.clone())
        };

        let key = DnsTcpKey { server, client };

        let position = match self.tcp_dns.iter().position(|(entry, _)| *entry == key) {
            Some(position) => position,
            None => {
                if self.tcp_dns.len() >= DNS_TCP_MAX_STREAMS {
                    self.tcp_dns.clear();
                }

                self.tcp_dns.push((key, DnsTcpBuffer::default()));
                self.tcp_dns.len() - 1
            }
        };

        let mut buffer = std::mem::take(&mut self.tcp_dns[position].1);

        if length > DNS_TCP_MAX_BUFFER {
            buffer.data.clear();
            self.tcp_dns[position].1 = buffer;

            return;
        }

        if buffer.data.len() + length > DNS_TCP_MAX_BUFFER {
            buffer.data.clear();
        }

        buffer
            .data
            .extend_from_slice(&payload[offset..offset + length]);

        while buffer.data.len() >= 2 {
            let message_length = ((buffer.data[0] as usize) << 8) | buffer.data[1] as usize;

            if message_length < 12 || message_length > DNS_TCP_MAX_MESSAGE {
                buffer.data.clear();

                break;
            }

            if buffer.data.len() < 2 + message_length {
                break;
            }

            self.dns_packets += 1;

            if self.dns.len() < self.limits.max_dns_records {
                let record = parse_dns(
                    &buffer.data[2..2 + message_length],
                    timestamp_ms,
                    &self.tcp_dns[position].0.client.address,
                    self.tcp_dns[position].0.client.port,
                    &self.tcp_dns[position].0.server.address,
                    self.tcp_dns[position].0.server.port,
                );

                if let Some(record) = record {
                    self.dns.push(record);
                }
            }

            buffer.data.drain(..2 + message_length);
        }

        self.tcp_dns[position].1 = buffer;
    }

    fn on_udp(&mut self, timestamp_ms: i64, packet: &[u8], ip: &packet::IpPacket) {
        let header = match read_udp(packet, ip.l4_offset, ip.l4_length) {
            Some(header) => header,
            None => {
                self.other_packets += 1;

                return;
            }
        };

        self.udp_packets += 1;

        let server_is_destination = is_dns_port(header.destination_port);
        let server_is_source = is_dns_port(header.source_port);

        if !server_is_destination && !server_is_source {
            return;
        }

        if header.payload_length == 0 {
            return;
        }

        self.dns_packets += 1;

        if self.dns.len() >= self.limits.max_dns_records {
            return;
        }

        let message = &packet[header.payload_offset..header.payload_offset + header.payload_length];

        let record = parse_dns(
            message,
            timestamp_ms,
            if server_is_destination {
                &ip.source_address
            } else {
                &ip.destination_address
            },
            if server_is_destination {
                header.source_port
            } else {
                header.destination_port
            },
            if server_is_destination {
                &ip.destination_address
            } else {
                &ip.source_address
            },
            if server_is_destination {
                header.destination_port
            } else {
                header.source_port
            },
        );

        if let Some(record) = record {
            self.dns.push(record);
        }
    }

    fn finish(
        self,
        source_name: Option<String>,
        file_size: Option<u64>,
        bytes_read: u64,
    ) -> PcapResult {
        let mut collector = self;
        let tracker_result = collector.tracker.finish();

        if collector.tracker.dropped_streams > 0 {
            collector.notes.add(format!(
                "{} connections were not tracked: more than {} streams",
                collector.tracker.dropped_streams, collector.limits.max_streams
            ));
        }

        let http_total = tracker_result.http.len();

        if http_total > collector.limits.max_http_transactions {
            collector.notes.add(format!(
                "only the first {} HTTP transactions are kept",
                collector.limits.max_http_transactions
            ));
        }

        let summary = Summary {
            source_name,
            format: collector.format.to_string(),
            byte_order: collector.byte_order.to_string(),
            nanosecond: collector.nanosecond,
            link_type: collector.link_type,
            link_type_name: link_type_name(collector.link_type),
            packets: collector.packets,
            ip_packets: collector.ip_packets,
            ipv4_packets: collector.ipv4_packets,
            ipv6_packets: collector.ipv6_packets,
            tcp_packets: collector.tcp_packets,
            udp_packets: collector.udp_packets,
            other_packets: collector.other_packets,
            fragments: collector.fragments,
            truncated_packets: collector.truncated_packets,
            dns_packets: collector.dns_packets,
            dns_records: collector.dns.len() as u32,
            tcp_streams: tracker_result.streams.len() as u32,
            http_transactions: http_total as u32,
            addresses: collector.addresses.len() as u32,
            first_timestamp_ms: if collector.first_timestamp_ms > 0 {
                Some(collector.first_timestamp_ms)
            } else {
                None
            },
            last_timestamp_ms: if collector.last_timestamp_ms > 0 {
                Some(collector.last_timestamp_ms)
            } else {
                None
            },
            bytes_read,
            file_size,
            stopped_early: collector.stopped_early,
            notes: collector.notes.to_list(),
        };

        PcapResult {
            summary,
            dns: collector.dns,
            http: tracker_result
                .http
                .into_iter()
                .take(collector.limits.max_http_transactions)
                .collect(),
            streams: tracker_result.streams,
        }
    }
}

// ---- result model ------------------------------------------------------------------------

pub struct Summary {
    pub source_name: Option<String>,
    pub format: String,
    pub byte_order: String,
    pub nanosecond: bool,
    pub link_type: u16,
    pub link_type_name: String,
    pub packets: u32,
    pub ip_packets: u32,
    pub ipv4_packets: u32,
    pub ipv6_packets: u32,
    pub tcp_packets: u32,
    pub udp_packets: u32,
    pub other_packets: u32,
    pub fragments: u32,
    pub truncated_packets: u32,
    pub dns_packets: u32,
    pub dns_records: u32,
    pub tcp_streams: u32,
    pub http_transactions: u32,
    pub addresses: u32,
    pub first_timestamp_ms: Option<i64>,
    pub last_timestamp_ms: Option<i64>,
    pub bytes_read: u64,
    pub file_size: Option<u64>,
    pub stopped_early: bool,
    pub notes: Vec<String>,
}

pub struct PcapResult {
    pub summary: Summary,
    pub dns: Vec<DnsRecord>,
    pub http: Vec<HttpTransactionRow>,
    pub streams: Vec<TcpStreamRow>,
}

// ---- JSON --------------------------------------------------------------------------------

pub(crate) fn json_string(out: &mut String, text: &str) {
    out.push('"');

    for character in text.chars() {
        match character {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            '\u{08}' => out.push_str("\\b"),
            '\u{0C}' => out.push_str("\\f"),
            value if (value as u32) < 0x20 => {
                out.push_str(&format!("\\u{:04x}", value as u32));
            }
            value => out.push(value),
        }
    }

    out.push('"');
}

fn json_opt_string(out: &mut String, value: &Option<String>) {
    match value {
        Some(text) => json_string(out, text),
        None => out.push_str("null"),
    }
}

fn json_headers(out: &mut String, headers: &[(String, String)]) {
    out.push('{');

    for (index, (name, value)) in headers.iter().enumerate() {
        if index > 0 {
            out.push(',');
        }

        json_string(out, name);
        out.push(':');
        json_string(out, value);
    }

    out.push('}');
}

pub fn result_to_json(result: &PcapResult) -> String {
    let mut out = String::with_capacity(4096);

    out.push_str("{\"ok\":true,\"summary\":{");
    let s = &result.summary;

    out.push_str("\"sourceName\":");
    json_opt_string(&mut out, &s.source_name);
    out.push_str(",\"format\":");
    json_string(&mut out, &s.format);
    out.push_str(",\"byteOrder\":");
    json_string(&mut out, &s.byte_order);
    out.push_str(&format!(
        ",\"nanosecond\":{},\"linkType\":{},\"linkTypeName\":",
        s.nanosecond, s.link_type
    ));
    json_string(&mut out, &s.link_type_name);
    out.push_str(&format!(
        ",\"packets\":{},\"ipPackets\":{},\"ipv4Packets\":{},\"ipv6Packets\":{},\"tcpPackets\":{},\"udpPackets\":{},\"otherPackets\":{},\"fragments\":{},\"truncatedPackets\":{},\"dnsPackets\":{},\"dnsRecords\":{},\"tcpStreams\":{},\"httpTransactions\":{},\"addresses\":{},\"firstTimestampMs\":",
        s.packets,
        s.ip_packets,
        s.ipv4_packets,
        s.ipv6_packets,
        s.tcp_packets,
        s.udp_packets,
        s.other_packets,
        s.fragments,
        s.truncated_packets,
        s.dns_packets,
        s.dns_records,
        s.tcp_streams,
        s.http_transactions,
        s.addresses
    ));

    match s.first_timestamp_ms {
        Some(value) => out.push_str(&value.to_string()),
        None => out.push_str("null"),
    }

    out.push_str(",\"lastTimestampMs\":");

    match s.last_timestamp_ms {
        Some(value) => out.push_str(&value.to_string()),
        None => out.push_str("null"),
    }

    out.push_str(&format!(",\"bytesRead\":{},\"fileSize\":", s.bytes_read));

    match s.file_size {
        Some(value) => out.push_str(&value.to_string()),
        None => out.push_str("null"),
    }

    out.push_str(&format!(",\"stoppedEarly\":{},\"notes\":[", s.stopped_early));

    for (index, note) in s.notes.iter().enumerate() {
        if index > 0 {
            out.push(',');
        }

        json_string(&mut out, note);
    }

    out.push_str("]},\"dns\":[");

    for (index, record) in result.dns.iter().enumerate() {
        if index > 0 {
            out.push(',');
        }

        out.push_str(&format!(
            "{{\"timestampMs\":{},\"clientAddress\":",
            record.timestamp_ms
        ));
        json_string(&mut out, &record.client_address);
        out.push_str(&format!(
            ",\"clientPort\":{},\"serverAddress\":",
            record.client_port
        ));
        json_string(&mut out, &record.server_address);
        out.push_str(&format!(
            ",\"serverPort\":{},\"transactionId\":{},\"isResponse\":{},\"name\":",
            record.server_port, record.transaction_id, record.is_response
        ));
        json_string(&mut out, &record.name);
        out.push_str(",\"typeName\":");
        json_string(&mut out, &record.type_name);
        out.push_str(&format!(",\"rcode\":{},\"addresses\":[", record.rcode));

        for (addr_index, address) in record.addresses.iter().enumerate() {
            if addr_index > 0 {
                out.push(',');
            }

            json_string(&mut out, address);
        }

        out.push_str("],\"cname\":");
        json_opt_string(&mut out, &record.cname);
        out.push_str(&format!(",\"ttl\":{}}}", record.ttl));
    }

    out.push_str("],\"http\":[");

    for (index, transaction) in result.http.iter().enumerate() {
        if index > 0 {
            out.push(',');
        }

        out.push_str(&format!(
            "{{\"streamId\":{},\"timestampMs\":{},\"clientAddress\":",
            transaction.stream_id, transaction.timestamp_ms
        ));
        json_string(&mut out, &transaction.client_address);
        out.push_str(&format!(
            ",\"clientPort\":{},\"serverAddress\":",
            transaction.client_port
        ));
        json_string(&mut out, &transaction.server_address);
        out.push_str(&format!(
            ",\"serverPort\":{},\"method\":",
            transaction.server_port
        ));
        json_opt_string(&mut out, &transaction.method);
        out.push_str(",\"target\":");
        json_opt_string(&mut out, &transaction.target);
        out.push_str(",\"host\":");
        json_opt_string(&mut out, &transaction.host);
        out.push_str(",\"statusCode\":");

        match transaction.status_code {
            Some(value) => out.push_str(&value.to_string()),
            None => out.push_str("null"),
        }

        out.push_str(",\"requestHeaders\":");
        json_headers(&mut out, &transaction.request_headers);
        out.push_str(",\"responseHeaders\":");
        json_headers(&mut out, &transaction.response_headers);
        out.push_str(",\"contentType\":");
        json_opt_string(&mut out, &transaction.content_type);
        out.push_str(&format!(
            ",\"requestBytes\":{},\"responseBytes\":{}}}",
            transaction.request_bytes, transaction.response_bytes
        ));
    }

    out.push_str("],\"streams\":[");

    for (index, stream) in result.streams.iter().enumerate() {
        if index > 0 {
            out.push(',');
        }

        out.push_str(&format!("{{\"id\":{},\"clientAddress\":", stream.id));
        json_string(&mut out, &stream.client.address);
        out.push_str(&format!(
            ",\"clientPort\":{},\"serverAddress\":",
            stream.client.port
        ));
        json_string(&mut out, &stream.server.address);
        out.push_str(&format!(
            ",\"serverPort\":{},\"packets\":{},\"bytes\":{},\"firstTimestampMs\":{},\"lastTimestampMs\":{},\"syn\":{},\"fin\":{},\"rst\":{},\"http\":{},\"gaps\":{}}}",
            stream.server.port,
            stream.packets,
            stream.bytes,
            stream.first_timestamp_ms,
            stream.last_timestamp_ms,
            stream.syn,
            stream.fin,
            stream.rst,
            stream.http,
            stream.gaps
        ));
    }

    out.push_str("]}");

    out
}

pub fn error_to_json(message: &str) -> String {
    let mut out = String::new();

    out.push_str("{\"ok\":false,\"error\":");
    json_string(&mut out, message);
    out.push('}');

    out
}

// ---- streaming session -------------------------------------------------------------------

enum Step {
    /// Consumed this many bytes from the front of the available slice.
    Consumed(usize),
    /// More bytes are needed before the next record can be parsed.
    NeedMore,
    /// The parse ended (cleanly, or with a note explaining why).
    Done,
    Error(String),
}

struct InterfaceDesc {
    scale: f64,
    offset_ms: i64,
    snaplen: i32,
    link_type: u16,
}

struct NgState {
    little: bool,
    first_block: bool,
    collector: Option<Collector>,
    interfaces: Vec<InterfaceDesc>,
    dangling_notes: NoteBuffer,
    stopped_early: bool,
    sections: u32,
}

enum State {
    Magic,
    SnoopMagic,
    Classic {
        little: bool,
        nanosecond: bool,
        header_done: bool,
        collector: Option<Collector>,
    },
    Snoop {
        header_done: bool,
        collector: Option<Collector>,
    },
    Ng(NgState),
}

pub struct PcapSession {
    limits: Limits,
    buffer: Vec<u8>,
    position: usize,
    consumed: u64,
    state: State,
    error: Option<String>,
    done: bool,
}

const FEED_CONTINUE: i32 = 0;
const FEED_ERROR: i32 = 1;
const FEED_DONE: i32 = 2;

impl PcapSession {
    pub fn new(limits: Limits) -> Self {
        Self {
            limits,
            buffer: Vec::new(),
            position: 0,
            consumed: 0,
            state: State::Magic,
            error: None,
            done: false,
        }
    }

    pub fn packets(&self) -> u32 {
        match &self.state {
            State::Classic { collector, .. } | State::Snoop { collector, .. } => {
                collector.as_ref().map(|c| c.packets).unwrap_or(0)
            }
            State::Ng(ng) => ng.collector.as_ref().map(|c| c.packets).unwrap_or(0),
            State::Magic | State::SnoopMagic => 0,
        }
    }

    pub fn error(&self) -> Option<&str> {
        self.error.as_deref()
    }

    /// Feeds one chunk of the capture; [eof] must be true on the final call (which may be empty).
    pub fn feed(&mut self, data: &[u8], eof: bool) -> i32 {
        if self.done {
            return if self.error.is_some() {
                FEED_ERROR
            } else {
                FEED_DONE
            };
        }

        if !data.is_empty() {
            if self.position > 0 && (self.position >= self.buffer.len() || self.position > 65536) {
                self.buffer.drain(..self.position);
                self.position = 0;
            }

            self.buffer.extend_from_slice(data);
        }

        let mut eof_pending = eof;

        loop {
            let step = self.step(eof_pending);

            match step {
                Step::Consumed(count) => {
                    self.position += count;
                    self.consumed += count as u64;

                    if self.position >= self.buffer.len() {
                        self.buffer.clear();
                        self.position = 0;

                        if eof_pending {
                            // A record that ended exactly at EOF: let the next step see the end
                            eof_pending = true;
                        }
                    }
                }
                Step::NeedMore => {
                    break;
                }
                Step::Done => {
                    self.done = true;

                    break;
                }
                Step::Error(message) => {
                    self.error = Some(message);
                    self.done = true;

                    break;
                }
            }
        }

        if self.error.is_some() {
            FEED_ERROR
        } else if self.done {
            FEED_DONE
        } else {
            FEED_CONTINUE
        }
    }

    fn step(&mut self, eof: bool) -> Step {
        let available = &self.buffer[self.position..];
        let limits = self.limits;
        let consumed = self.consumed;

        if matches!(self.state, State::Magic) {
            return magic_step(available, eof, &mut self.state);
        }

        if matches!(self.state, State::SnoopMagic) {
            return snoop_magic_step(available, eof, &mut self.state);
        }

        match &mut self.state {
            State::Classic {
                little,
                nanosecond,
                header_done,
                collector,
            } => classic_step(
                available,
                eof,
                *little,
                *nanosecond,
                header_done,
                collector,
                limits,
                consumed,
            ),
            State::Snoop {
                header_done,
                collector,
            } => snoop_step(available, eof, header_done, collector, limits, consumed),
            State::Ng(ng) => ng_step(available, eof, ng, limits, consumed),
            _ => unreachable!(),
        }
    }

    /// Ends the parse and returns the result JSON (`{"ok":true,...}` or `{"ok":false,"error":...}`).
    pub fn finish(&mut self, source_name: Option<String>, file_size: Option<u64>) -> String {
        if !self.done && self.error.is_none() {
            let code = self.feed(&[], true);

            if code == FEED_ERROR {
                return error_to_json(self.error.as_deref().unwrap_or("capture parse failed"));
            }
        }

        if let Some(error) = &self.error {
            return error_to_json(error);
        }

        let consumed = self.consumed;
        let limits = self.limits;

        let collector = match &mut self.state {
            State::Classic { collector, .. } | State::Snoop { collector, .. } => {
                collector.take()
            }
            State::Ng(ng) => {
                let dangling = &ng.dangling_notes;
                let sections = ng.sections;
                let stopped_early = ng.stopped_early;

                match ng.collector.take() {
                    Some(mut collector) => {
                        if sections > 1 {
                            collector
                                .notes
                                .add(format!("the capture has {} sections", sections));
                        }

                        collector.notes.add_all(dangling);

                        if stopped_early {
                            collector.stopped_early = true;
                        }

                        Some(collector)
                    }
                    None => None,
                }
            }
            _ => None,
        };

        let Some(collector) = collector else {
            let message = match self.state {
                State::Ng(_) => "not a pcapng capture: no interface description was found".to_string(),
                _ => "not a capture file".to_string(),
            };

            return error_to_json(&message);
        };

        let _ = limits;
        let result = collector.finish(source_name, file_size, consumed);

        result_to_json(&result)
    }
}

fn magic_step(available: &[u8], eof: bool, state: &mut State) -> Step {
    if available.len() < 4 {
        if eof {
            return Step::Error(format!(
                "not a capture file: the header is {} byte(s) long",
                available.len()
            ));
        }

        return Step::NeedMore;
    }

    let value = u32::from_be_bytes([
        available[0],
        available[1],
        available[2],
        available[3],
    ]);

    let next = match value {
        PCAP_MAGIC_MICROSECOND_LITTLE => State::Classic {
            little: true,
            nanosecond: false,
            header_done: false,
            collector: None,
        },
        PCAP_MAGIC_MICROSECOND_BIG => State::Classic {
            little: false,
            nanosecond: false,
            header_done: false,
            collector: None,
        },
        PCAP_MAGIC_NANOSECOND_LITTLE => State::Classic {
            little: true,
            nanosecond: true,
            header_done: false,
            collector: None,
        },
        PCAP_MAGIC_NANOSECOND_BIG => State::Classic {
            little: false,
            nanosecond: true,
            header_done: false,
            collector: None,
        },
        PCAPNG_SECTION_HEADER => State::Ng(NgState {
            little: false,
            first_block: true,
            collector: None,
            interfaces: Vec::new(),
            dangling_notes: NoteBuffer::new(),
            stopped_early: false,
            sections: 0,
        }),
        SNOOP_MAGIC_PREFIX => State::SnoopMagic,
        other => {
            return Step::Error(format!(
                "not a capture file: unknown magic 0x{:x} (expected a pcap, pcapng or snoop header)",
                other
            ));
        }
    };

    *state = next;

    Step::Consumed(4)
}

fn snoop_magic_step(available: &[u8], eof: bool, state: &mut State) -> Step {
    if available.len() < 4 {
        if eof {
            return Step::Error(
                "not a capture file: unknown magic (expected a pcap, pcapng or snoop header)"
                    .to_string(),
            );
        }

        return Step::NeedMore;
    }

    if available[0] != b'p' || available[1] != 0 || available[2] != 0 || available[3] != 0 {
        return Step::Error(
            "not a capture file: unknown magic (expected a pcap, pcapng or snoop header)"
                .to_string(),
        );
    }

    *state = State::Snoop {
        header_done: false,
        collector: None,
    };

    Step::Consumed(4)
}

#[allow(clippy::too_many_arguments)]
fn classic_step(
    available: &[u8],
    eof: bool,
    little: bool,
    nanosecond: bool,
    header_done: &mut bool,
    collector: &mut Option<Collector>,
    limits: Limits,
    consumed: u64,
) -> Step {
    if !*header_done {
        if available.len() < 20 {
            if eof {
                return Step::Error("not a capture file: the global header is cut".to_string());
            }

            return Step::NeedMore;
        }

        let link_type = (u32_at(available, 16, little) & 0xFFFF) as u16;

        if !is_supported_link(link_type) {
            return Step::Error(format!(
                "unsupported link type {}: expected Ethernet, Linux cooked capture, raw IP or loopback",
                link_type
            ));
        }

        *collector = Some(Collector::new(
            link_type,
            limits,
            FORMAT_PCAP,
            if little {
                BYTE_ORDER_LITTLE
            } else {
                BYTE_ORDER_BIG
            },
            nanosecond,
        ));
        *header_done = true;

        return Step::Consumed(20);
    }

    let active = collector.as_mut().expect("collector initialised with header");

    if active.packets >= limits.max_packets {
        active
            .notes
            .add(format!("stopped after {} packets", limits.max_packets));
        active.stopped_early = true;

        return Step::Done;
    }

    if consumed > limits.max_file_bytes {
        active.notes.add(format!(
            "stopped after {} of input",
            format_bytes(limits.max_file_bytes)
        ));
        active.stopped_early = true;

        return Step::Done;
    }

    if available.is_empty() {
        return if eof { Step::Done } else { Step::NeedMore };
    }

    if available.len() < 16 {
        if eof {
            active.notes.add("the file ends inside a packet header");

            return Step::Done;
        }

        return Step::NeedMore;
    }

    let seconds = u32_at(available, 0, little);
    let fraction = u32_at(available, 4, little);
    let included_length = u32_at(available, 8, little) as u64;

    if included_length == 0 || included_length > MAX_RECORD_BYTES {
        active.notes.add(format!(
            "a packet claims {} bytes and ends the import",
            included_length
        ));

        return Step::Done;
    }

    let packet_length = included_length as usize;

    if available.len() < 16 + packet_length {
        if eof {
            active.notes.add("the file ends inside a packet");

            return Step::Done;
        }

        return Step::NeedMore;
    }

    let packet = &available[16..16 + packet_length];
    let timestamp = to_timestamp_ms(seconds, fraction, nanosecond);

    active.on_packet(timestamp, packet, active.link_type, packet_length);

    Step::Consumed(16 + packet_length)
}

fn snoop_step(
    available: &[u8],
    eof: bool,
    header_done: &mut bool,
    collector: &mut Option<Collector>,
    limits: Limits,
    consumed: u64,
) -> Step {
    if !*header_done {
        if available.len() < 8 {
            if eof {
                return Step::Error("not a capture file: the snoop header is cut".to_string());
            }

            return Step::NeedMore;
        }

        let datalink = u32_at(available, 4, false);

        if datalink != 0 && datalink != 4 {
            return Step::Error(format!(
                "unsupported snoop datalink {}: only Ethernet is supported",
                datalink
            ));
        }

        *collector = Some(Collector::new(
            SNOOP_LINK_ETHERNET,
            limits,
            FORMAT_SNOOP,
            BYTE_ORDER_BIG,
            false,
        ));
        *header_done = true;

        return Step::Consumed(8);
    }

    let active = collector.as_mut().expect("collector initialised with header");

    if active.packets >= limits.max_packets {
        active
            .notes
            .add(format!("stopped after {} packets", limits.max_packets));
        active.stopped_early = true;

        return Step::Done;
    }

    if consumed > limits.max_file_bytes {
        active.notes.add(format!(
            "stopped after {} of input",
            format_bytes(limits.max_file_bytes)
        ));
        active.stopped_early = true;

        return Step::Done;
    }

    if available.is_empty() {
        return if eof { Step::Done } else { Step::NeedMore };
    }

    if available.len() < 24 {
        if eof {
            active.notes.add("the file ends inside a packet header");

            return Step::Done;
        }

        return Step::NeedMore;
    }

    let included_length = u32_at(available, 4, false) as u64;
    let record_length = u32_at(available, 8, false) as u64;
    let seconds = u32_at(available, 16, false);
    let micros = u32_at(available, 20, false);

    if included_length == 0 || included_length > MAX_RECORD_BYTES {
        active.notes.add(format!(
            "a packet claims {} bytes and ends the import",
            included_length
        ));

        return Step::Done;
    }

    let packet_length = included_length as usize;

    if available.len() < 24 + packet_length {
        if eof {
            active.notes.add("the file ends inside a packet");

            return Step::Done;
        }

        return Step::NeedMore;
    }

    let padded = ((packet_length + 3) / 4) * 4;
    let declared_remainder = if record_length >= 24 + included_length
        && record_length <= 24 + MAX_RECORD_BYTES + 8
    {
        (record_length - 24 - included_length) as usize
    } else {
        padded - packet_length
    };

    let timestamp = to_timestamp_ms(seconds, micros, false);

    if declared_remainder > 0 && available.len() < 24 + packet_length + declared_remainder {
        if eof {
            let packet = &available[24..24 + packet_length];
            active.on_packet(timestamp, packet, active.link_type, packet_length);
            active.notes.add("the file ends inside a packet");

            return Step::Done;
        }

        return Step::NeedMore;
    }

    let packet = &available[24..24 + packet_length];
    active.on_packet(timestamp, packet, active.link_type, packet_length);

    Step::Consumed(24 + packet_length + declared_remainder)
}

fn read_option_scale(body: &[u8], little: bool) -> f64 {
    let mut offset = 8usize;

    while offset + 4 <= body.len() {
        let code = u16_at(body, offset, little);
        let length = u16_at(body, offset + 2, little) as usize;

        offset += 4;

        if code == PCAPNG_OPTION_END {
            break;
        }

        if length == 0 || offset + length > body.len() {
            break;
        }

        if code == PCAPNG_OPTION_IF_TSRESOL {
            let value = body[offset];

            return if (value & 0x80) != 0 {
                1000.0 * 2f64.powi(-((value & 0x7F) as i32))
            } else {
                1000.0 * 10f64.powi(-(value as i32))
            };
        }

        offset += (length + 3) & !3;
    }

    DEFAULT_SCALE_MS
}

fn read_option_offset(body: &[u8], little: bool) -> i64 {
    let mut offset = 8usize;

    while offset + 4 <= body.len() {
        let code = u16_at(body, offset, little);
        let length = u16_at(body, offset + 2, little) as usize;

        offset += 4;

        if code == PCAPNG_OPTION_END {
            break;
        }

        if length == 0 || offset + length > body.len() {
            break;
        }

        if code == PCAPNG_OPTION_IF_TSOFFSET && length >= 8 {
            let low = u32_at(body, offset, little) as u64;
            let high = u32_at(body, offset + 4, little) as u64;

            let seconds = if little {
                (high << 32) | low
            } else {
                (low << 32) | high
            };

            return (seconds as i64).wrapping_mul(1000);
        }

        offset += (length + 3) & !3;
    }

    0
}

fn ng_step(
    available: &[u8],
    eof: bool,
    ng: &mut NgState,
    limits: Limits,
    consumed: u64,
) -> Step {
    let packets = ng.collector.as_ref().map(|c| c.packets).unwrap_or(0);

    if packets >= limits.max_packets {
        ng.dangling_notes
            .add(format!("stopped after {} packets", limits.max_packets));
        ng.stopped_early = true;

        return Step::Done;
    }

    if consumed > limits.max_file_bytes {
        ng.dangling_notes.add(format!(
            "stopped after {} of input",
            format_bytes(limits.max_file_bytes)
        ));
        ng.stopped_early = true;

        return Step::Done;
    }

    if ng.first_block {
        // The first 4 bytes (the section header type) were already consumed by the magic step:
        // what is left of the block is its length (4), byte-order magic (4), body and trailer.
        if available.len() < 4 {
            if eof {
                ng.dangling_notes.add("the file ends inside a block header");

                return Step::Done;
            }

            return Step::NeedMore;
        }

        if available.len() < 8 {
            if eof {
                ng.dangling_notes.add("the file ends inside a section header");

                return Step::Done;
            }

            return Step::NeedMore;
        }

        let magic = u32::from_be_bytes([
            available[4],
            available[5],
            available[6],
            available[7],
        ]);

        let little = match magic {
            PCAPNG_BYTE_ORDER_MAGIC_LITTLE => true,
            PCAPNG_BYTE_ORDER_MAGIC_BIG => false,
            other => {
                return Step::Error(format!(
                    "not a pcapng file: unknown byte-order magic 0x{:x}",
                    other
                ));
            }
        };

        ng.little = little;

        let total_length = u32_at(available, 0, little) as u64;

        if total_length < PCAPNG_MIN_BLOCK || total_length > MAX_BLOCK_BYTES {
            ng.dangling_notes.add(format!(
                "a block claims {} bytes and ends the import",
                total_length
            ));

            return Step::Done;
        }

        let remaining = (total_length - 4) as usize;

        if available.len() < remaining {
            if eof {
                ng.dangling_notes.add("the file ends inside a section header");

                return Step::Done;
            }

            return Step::NeedMore;
        }

        ng.first_block = false;
        ng.interfaces.clear();
        ng.sections = 1;

        return Step::Consumed(remaining);
    }

    if available.is_empty() {
        return if eof { Step::Done } else { Step::NeedMore };
    }

    if available.len() < 8 {
        if eof {
            ng.dangling_notes.add("the file ends inside a block header");

            return Step::Done;
        }

        return Step::NeedMore;
    }

    let block_type = u32_at(available, 0, ng.little);

    if block_type == PCAPNG_SECTION_HEADER {
        if available.len() < 12 {
            if eof {
                ng.dangling_notes.add("the file ends inside a section header");

                return Step::Done;
            }

            return Step::NeedMore;
        }

        let magic = u32::from_be_bytes([
            available[8],
            available[9],
            available[10],
            available[11],
        ]);

        let little = match magic {
            PCAPNG_BYTE_ORDER_MAGIC_LITTLE => true,
            PCAPNG_BYTE_ORDER_MAGIC_BIG => false,
            other => {
                return Step::Error(format!(
                    "not a pcapng file: unknown byte-order magic 0x{:x}",
                    other
                ));
            }
        };

        ng.little = little;

        let total_length = u32_at(available, 4, little) as u64;

        if total_length < PCAPNG_MIN_BLOCK || total_length > MAX_BLOCK_BYTES {
            ng.dangling_notes.add(format!(
                "a block claims {} bytes and ends the import",
                total_length
            ));

            return Step::Done;
        }

        if available.len() < total_length as usize {
            if eof {
                ng.dangling_notes.add("the file ends inside a section header");

                return Step::Done;
            }

            return Step::NeedMore;
        }

        ng.interfaces.clear();
        ng.sections += 1;

        return Step::Consumed(total_length as usize);
    }

    let total_length = u32_at(available, 4, ng.little) as u64;

    if total_length < PCAPNG_MIN_BLOCK || total_length > MAX_BLOCK_BYTES {
        ng.dangling_notes.add(format!(
            "a block claims {} bytes and ends the import",
            total_length
        ));

        return Step::Done;
    }

    if available.len() < total_length as usize {
        if eof {
            ng.dangling_notes.add("the file ends inside a block");

            return Step::Done;
        }

        return Step::NeedMore;
    }

    let body_length = (total_length - 12) as usize;
    let body = &available[8..8 + body_length];

    match block_type {
        PCAPNG_INTERFACE_DESCRIPTION => {
            if body_length < 8 {
                return Step::Consumed(total_length as usize);
            }

            if ng.interfaces.len() >= MAX_INTERFACES_PER_SECTION {
                let note = format!(
                    "pcapng section interface limit of {} reached, extra interfaces ignored",
                    MAX_INTERFACES_PER_SECTION
                );

                match ng.collector.as_mut() {
                    Some(collector) => collector.notes.add(note),
                    None => ng.dangling_notes.add(note),
                }

                return Step::Consumed(total_length as usize);
            }

            let link_type = u16_at(body, 0, ng.little);
            let scale = read_option_scale(body, ng.little);
            let snaplen = u32_at(body, 4, ng.little) as i32;

            if ng.collector.is_none() {
                if !is_supported_link(link_type) {
                    return Step::Error(format!(
                        "unsupported link type {} in the interface description",
                        link_type
                    ));
                }

                let mut collector = Collector::new(
                    link_type,
                    limits,
                    FORMAT_PCAPNG,
                    if ng.little {
                        BYTE_ORDER_LITTLE
                    } else {
                        BYTE_ORDER_BIG
                    },
                    false,
                );

                collector.notes.add_all(&ng.dangling_notes);
                collector.stopped_early = ng.stopped_early;
                ng.dangling_notes.clear();
                ng.collector = Some(collector);
            }

            let offset_ms = read_option_offset(body, ng.little);

            ng.interfaces.push(InterfaceDesc {
                scale,
                offset_ms,
                snaplen,
                link_type,
            });

            Step::Consumed(total_length as usize)
        }

        PCAPNG_ENHANCED_PACKET | PCAPNG_OBSOLETE_PACKET => {
            let Some(active) = ng.collector.as_mut() else {
                return Step::Error(
                    "not a pcapng capture: a packet arrives before any interface is described"
                        .to_string(),
                );
            };

            if body_length < PCAPNG_EPB_HEADER_BYTES {
                active.notes.add("an enhanced packet block is too short");

                return Step::Consumed(total_length as usize);
            }

            let interface_id = if block_type == PCAPNG_OBSOLETE_PACKET {
                u16_at(body, 0, ng.little) as i64
            } else {
                u32_at(body, 0, ng.little) as i64
            };

            let high = u32_at(body, 4, ng.little) as u64;
            let low = u32_at(body, 8, ng.little) as u64;
            let captured_length = u32_at(body, 12, ng.little) as i64;

            if captured_length < 0 || captured_length > (body_length - PCAPNG_EPB_HEADER_BYTES) as i64 {
                active.notes.add(format!(
                    "a packet claims {} bytes it does not hold",
                    captured_length
                ));

                return Step::Consumed(total_length as usize);
            }

            let captured_length = captured_length as usize;

            let desc = if interface_id >= 0 {
                ng.interfaces.get(interface_id as usize)
            } else {
                None
            };

            let scale = desc.map(|d| d.scale).unwrap_or(DEFAULT_SCALE_MS);
            let offset_ms = desc.map(|d| d.offset_ms).unwrap_or(0);
            let value = (((high << 32) | low) as i64) as f64;
            let timestamp_ms = (value * scale) as i64 + offset_ms;
            let link_type = desc.map(|d| d.link_type).unwrap_or(active.link_type);

            let packet = &body[PCAPNG_EPB_HEADER_BYTES..PCAPNG_EPB_HEADER_BYTES + captured_length];

            active.on_packet(timestamp_ms, packet, link_type, captured_length);

            Step::Consumed(total_length as usize)
        }

        PCAPNG_SIMPLE_PACKET => {
            let Some(active) = ng.collector.as_mut() else {
                return Step::Consumed(total_length as usize);
            };

            if body_length < 4 {
                return Step::Consumed(total_length as usize);
            }

            let available_payload = body_length - 4;
            let desc = ng.interfaces.first();
            let snaplen = desc.map(|d| d.snaplen).unwrap_or(i32::MAX);
            let captured_length = if snaplen >= 1 && (snaplen as usize) < available_payload {
                snaplen as usize
            } else {
                available_payload
            };
            let link_type = desc.map(|d| d.link_type).unwrap_or(active.link_type);
            let packet = &body[4..4 + captured_length];

            active.on_packet(UNKNOWN_TIMESTAMP, packet, link_type, captured_length);

            Step::Consumed(total_length as usize)
        }

        _ => Step::Consumed(total_length as usize),
    }
}
