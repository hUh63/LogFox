//! Link layer, IP and L4 decoding of one captured packet.
//!
//! Bounds checks mirror the Kotlin implementation that used to live in
//! `PcapPacketParser.kt`: a capture file is untrusted input and a malformed record must
//! produce `None`, never a panic.

use std::collections::HashMap;

pub const LINK_NULL: u16 = 0;
pub const LINK_LOOP: u16 = 108;
pub const LINK_ETHERNET: u16 = 1;
pub const LINK_RAW_OPENBSD: u16 = 14;
pub const LINK_RAW_BSD: u16 = 12;
pub const LINK_RAW: u16 = 101;
pub const LINK_LINUX_SLL: u16 = 113;
pub const LINK_IPV4: u16 = 228;
pub const LINK_IPV6: u16 = 229;
pub const LINK_LINUX_SLL2: u16 = 276;

const ETHERTYPE_IPV4: u16 = 0x0800;
const ETHERTYPE_IPV6: u16 = 0x86DD;
const ETHERTYPE_VLAN: u16 = 0x8100;
const ETHERTYPE_VLAN_QINQ: u16 = 0x88A8;

const IPV6_HOP_BY_HOP: u8 = 0;
const IPV6_ROUTING: u8 = 43;
const IPV6_FRAGMENT: u8 = 44;
const IPV6_AUTHENTICATION: u8 = 51;
const IPV6_DESTINATION_OPTIONS: u8 = 60;

const ADDRESS_CACHE_LIMIT: usize = 4096;

pub fn is_supported_link(link_type: u16) -> bool {
    matches!(
        link_type,
        LINK_NULL
            | LINK_ETHERNET
            | LINK_RAW_BSD
            | LINK_RAW_OPENBSD
            | LINK_RAW
            | LINK_LINUX_SLL
            | LINK_IPV4
            | LINK_IPV6
            | LINK_LINUX_SLL2
            | LINK_LOOP
    )
}

pub fn link_type_name(link_type: u16) -> String {
    match link_type {
        LINK_ETHERNET => "Ethernet".to_string(),
        LINK_LINUX_SLL => "Linux cooked (SLL)".to_string(),
        LINK_LINUX_SLL2 => "Linux cooked (SLL2)".to_string(),
        LINK_RAW_BSD | LINK_RAW_OPENBSD | LINK_RAW => "raw IP".to_string(),
        LINK_NULL => "BSD loopback".to_string(),
        LINK_LOOP => "OpenBSD loopback (DLT_LOOP)".to_string(),
        LINK_IPV4 => "raw IPv4".to_string(),
        LINK_IPV6 => "raw IPv6".to_string(),
        other => format!("link type {}", other),
    }
}

/// A capture is dominated by a handful of hosts talking to each other: formatting the same
/// IPv4 text on every packet is avoidable work.
#[derive(Default)]
pub struct AddressCache {
    cache: HashMap<u32, String>,
}

impl AddressCache {
    pub fn clear(&mut self) {
        self.cache.clear();
    }

    fn ipv4(&mut self, packet: &[u8], offset: usize) -> String {
        let key = u32::from_be_bytes([
            packet[offset],
            packet[offset + 1],
            packet[offset + 2],
            packet[offset + 3],
        ]);

        if let Some(text) = self.cache.get(&key) {
            return text.clone();
        }

        let text = format!(
            "{}.{}.{}.{}",
            packet[offset],
            packet[offset + 1],
            packet[offset + 2],
            packet[offset + 3]
        );

        if self.cache.len() >= ADDRESS_CACHE_LIMIT {
            self.cache.clear();
        }

        self.cache.insert(key, text.clone());

        text
    }
}

/// IPv6 as 8 groups of lowercase hex, with the longest run of two or more zero groups
/// replaced by `::` (the first run wins a tie, as RFC 5952 asks).
pub fn format_ipv6(bytes: &[u8], offset: usize) -> String {
    let mut groups = [0u16; 8];

    for (index, group) in groups.iter_mut().enumerate() {
        *group = u16::from_be_bytes([bytes[offset + index * 2], bytes[offset + index * 2 + 1]]);
    }

    let mut best_start: i32 = -1;
    let mut best_length = 0usize;

    let mut index = 0usize;

    while index < 8 {
        if groups[index] != 0 {
            index += 1;
            continue;
        }

        let mut end = index;

        while end < 8 && groups[end] == 0 {
            end += 1;
        }

        let run_length = end - index;

        if run_length > best_length && run_length >= 2 {
            best_length = run_length;
            best_start = index as i32;
        }

        index = end;
    }

    let mut out = String::with_capacity(39);
    index = 0;

    while index < 8 {
        if index == best_start as usize && best_length > 0 {
            out.push_str("::");
            index += best_length;
            continue;
        }

        if !out.is_empty() && !out.ends_with(':') {
            out.push(':');
        }

        out.push_str(&format!("{:x}", groups[index]));
        index += 1;
    }

    if out.is_empty() {
        "::".to_string()
    } else {
        out
    }
}

#[derive(Debug, Clone)]
pub struct IpPacket {
    pub version: u8,
    pub protocol: u8,
    pub source_address: String,
    pub destination_address: String,
    pub l4_offset: usize,
    pub l4_length: usize,
    pub truncated: bool,
    pub fragmented: bool,
    pub non_first_fragment: bool,
}

#[derive(Debug, Clone, Copy)]
pub struct TcpHeader {
    pub source_port: u16,
    pub destination_port: u16,
    pub sequence: u32,
    pub flags: u16,
    pub payload_offset: usize,
    pub payload_length: usize,
}

#[derive(Debug, Clone, Copy)]
pub struct UdpHeader {
    pub source_port: u16,
    pub destination_port: u16,
    pub payload_offset: usize,
    pub payload_length: usize,
}

fn read_u16(data: &[u8], offset: usize) -> u16 {
    ((data[offset] as u16) << 8) | data[offset + 1] as u16
}

fn read_u32(data: &[u8], offset: usize) -> u32 {
    u32::from_be_bytes([
        data[offset],
        data[offset + 1],
        data[offset + 2],
        data[offset + 3],
    ])
}

fn ethernet_offset(packet: &[u8], length: usize) -> Option<usize> {
    if length < 14 {
        return None;
    }

    let mut offset = 12usize;
    let mut ether_type = read_u16(packet, offset);
    let mut guard = 0;

    while guard < 3 && (ether_type == ETHERTYPE_VLAN || ether_type == ETHERTYPE_VLAN_QINQ) {
        guard += 1;

        if offset + 6 > length {
            return None;
        }

        ether_type = read_u16(packet, offset + 4);
        offset += 4;
    }

    offset += 2;

    match ether_type {
        ETHERTYPE_IPV4 | ETHERTYPE_IPV6 => Some(offset),
        _ => None,
    }
}

pub fn parse_packet(
    link_type: u16,
    packet: &[u8],
    length: usize,
    addresses: &mut AddressCache,
) -> Option<IpPacket> {
    if length == 0 || length > packet.len() {
        return None;
    }

    let ip_offset = match link_type {
        LINK_ETHERNET => ethernet_offset(packet, length)?,
        LINK_LINUX_SLL => {
            if length < 16 {
                return None;
            }
            16
        }
        LINK_LINUX_SLL2 => {
            if length < 20 {
                return None;
            }
            20
        }
        LINK_NULL | LINK_LOOP => {
            if length < 4 {
                return None;
            }
            4
        }
        LINK_RAW_BSD | LINK_RAW_OPENBSD | LINK_RAW | LINK_IPV4 | LINK_IPV6 => 0,
        _ => return None,
    };

    if ip_offset >= length {
        return None;
    }

    match (packet[ip_offset] >> 4) & 0x0F {
        4 => parse_ipv4(packet, ip_offset, length, addresses),
        6 => parse_ipv6(packet, ip_offset, length, addresses),
        _ => None,
    }
}

fn parse_ipv4(
    packet: &[u8],
    offset: usize,
    length: usize,
    addresses: &mut AddressCache,
) -> Option<IpPacket> {
    if offset + 20 > length {
        return None;
    }

    let header_length = ((packet[offset] & 0x0F) as usize) * 4;

    if header_length < 20 || offset + header_length > length {
        return None;
    }

    let total_length = read_u16(packet, offset + 2) as usize;
    let protocol = packet[offset + 9];
    let flags_and_offset = read_u16(packet, offset + 6);

    let available = length - offset - header_length;
    let declared = if total_length >= header_length {
        total_length - header_length
    } else {
        available
    };

    let fragment_offset = flags_and_offset & 0x1FFF;
    let more_fragments = flags_and_offset & 0x2000;

    Some(IpPacket {
        version: 4,
        protocol,
        source_address: addresses.ipv4(packet, offset + 12),
        destination_address: addresses.ipv4(packet, offset + 16),
        l4_offset: offset + header_length,
        l4_length: available.min(declared),
        truncated: declared > available,
        fragmented: fragment_offset != 0 || more_fragments != 0,
        non_first_fragment: fragment_offset != 0,
    })
}

fn parse_ipv6(
    packet: &[u8],
    offset: usize,
    length: usize,
    addresses: &mut AddressCache,
) -> Option<IpPacket> {
    if offset + 40 > length {
        return None;
    }

    let payload_length = read_u16(packet, offset + 4) as usize;
    let mut next_header = packet[offset + 6];

    let source_address = format_ipv6(packet, offset + 8);
    let destination_address = format_ipv6(packet, offset + 24);

    let mut position = offset + 40;
    let declared_end = (offset + 40 + payload_length).min(length);

    let mut fragmented = false;
    let mut non_first_fragment = false;

    let mut guard = 0;

    while guard < 8 {
        guard += 1;

        match next_header {
            IPV6_HOP_BY_HOP | IPV6_ROUTING | IPV6_DESTINATION_OPTIONS => {
                if position + 2 > declared_end {
                    return None;
                }

                let header_length = (packet[position + 1] as usize) * 8 + 8;

                next_header = packet[position];
                position += header_length;
            }

            IPV6_FRAGMENT => {
                if position + 8 > declared_end {
                    return None;
                }

                let fragment_field = read_u16(packet, position + 2);
                let fragment_offset = fragment_field & 0xFFF8;
                let more_fragments = fragment_field & 0x0001;

                if fragment_offset != 0 || more_fragments != 0 {
                    fragmented = true;
                }

                if fragment_offset != 0 {
                    non_first_fragment = true;
                }

                next_header = packet[position];
                position += 8;
            }

            IPV6_AUTHENTICATION => {
                if position + 2 > declared_end {
                    return None;
                }

                let header_length = (packet[position + 1] as usize) * 4 + 8;

                next_header = packet[position];
                position += header_length;
            }

            _ => break,
        }
    }

    if position > length {
        return None;
    }

    let available = length - position;
    let declared = (offset + 40 + payload_length).saturating_sub(position);

    let _ = addresses;

    Some(IpPacket {
        version: 6,
        protocol: next_header,
        source_address,
        destination_address,
        l4_offset: position,
        l4_length: available.min(declared),
        truncated: declared > available,
        fragmented,
        non_first_fragment,
    })
}

pub fn read_tcp(packet: &[u8], offset: usize, length: usize) -> Option<TcpHeader> {
    let end = offset.checked_add(length)?;

    if length < 20 || end > packet.len() {
        return None;
    }

    let header_length = ((packet[offset + 12] & 0xF0) >> 4) as usize * 4;

    if header_length < 20 || offset + header_length > end {
        return None;
    }

    let payload_offset = offset + header_length;

    Some(TcpHeader {
        source_port: read_u16(packet, offset),
        destination_port: read_u16(packet, offset + 2),
        sequence: read_u32(packet, offset + 4),
        flags: (((packet[offset + 12] & 0x0F) as u16) << 8) | packet[offset + 13] as u16,
        payload_offset,
        payload_length: end.saturating_sub(payload_offset),
    })
}

pub fn read_udp(packet: &[u8], offset: usize, length: usize) -> Option<UdpHeader> {
    let end = offset.checked_add(length)?;

    if length < 8 || end > packet.len() {
        return None;
    }

    let declared_length = read_u16(packet, offset + 4) as usize;
    let payload_offset = offset + 8;

    let available = end.checked_sub(payload_offset)?;

    let declared = if declared_length >= 8 {
        declared_length - 8
    } else {
        available
    };

    Some(UdpHeader {
        source_port: read_u16(packet, offset),
        destination_port: read_u16(packet, offset + 2),
        payload_offset,
        payload_length: available.min(declared),
    })
}
