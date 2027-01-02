//! DNS wire format reading for the capture analyser.
//!
//! A faithful port of the parts of `DnsCodec.kt` and `PcapDns.kt` the capture importer uses:
//! the question of a query, the answers of a response (A / AAAA / CNAME, compression pointers
//! included) and the question of a response. Everything is bounds checked and the pointer chase
//! is capped, so hostile input produces `None`, never a panic.

use super::packet::format_ipv6;

pub const HEADER_SIZE: usize = 12;

const TYPE_A: u16 = 1;
const TYPE_NS: u16 = 2;
const TYPE_CNAME: u16 = 5;
const TYPE_SOA: u16 = 6;
const TYPE_PTR: u16 = 12;
const TYPE_MX: u16 = 15;
const TYPE_TXT: u16 = 16;
const TYPE_AAAA: u16 = 28;
const TYPE_SRV: u16 = 33;
const TYPE_NAPTR: u16 = 35;
const TYPE_HTTPS: u16 = 65;

const CLASS_IN: u16 = 1;
const FLAG_RESPONSE: u16 = 0x8000;

const MAX_POINTER_JUMPS: usize = 16;
const MAX_LABELS: usize = 64;
const MAX_NAME_LENGTH: usize = 255;
const MAX_ADDRESSES: usize = 8;

pub fn type_name(qtype: u16) -> String {
    match qtype {
        TYPE_A => "A",
        TYPE_AAAA => "AAAA",
        TYPE_CNAME => "CNAME",
        TYPE_NAPTR => "NAPTR",
        TYPE_MX => "MX",
        TYPE_TXT => "TXT",
        TYPE_NS => "NS",
        TYPE_SOA => "SOA",
        TYPE_PTR => "PTR",
        TYPE_SRV => "SRV",
        TYPE_HTTPS => "HTTPS",
        other => return format!("TYPE{}", other),
    }
    .to_string()
}

fn read_u16(packet: &[u8], offset: usize, length: usize) -> Option<u16> {
    if offset + 2 > length {
        return None;
    }

    Some(((packet[offset] as u16) << 8) | packet[offset + 1] as u16)
}

fn read_u32(packet: &[u8], offset: usize, length: usize) -> Option<u32> {
    if offset + 4 > length {
        return None;
    }

    Some(u32::from_be_bytes([
        packet[offset],
        packet[offset + 1],
        packet[offset + 2],
        packet[offset + 3],
    ]))
}

fn is_control(byte: u8) -> bool {
    byte < 0x20 || byte == 0x7F
}

/// One (possibly compressed) name read from [packet], starting at [start].
/// Returns the text and the offset where the caller continues.
fn read_name(packet: &[u8], start: usize, length: usize) -> Option<(String, usize)> {
    let mut out = String::new();
    let mut position = start;
    let mut end_offset: Option<usize> = None;
    let mut jumps = 0usize;
    let mut labels = 0usize;

    loop {
        if position >= length {
            return None;
        }

        let size = packet[position] as usize;

        if size == 0 {
            if end_offset.is_none() {
                end_offset = Some(position + 1);
            }
            break;
        }

        if size & 0xC0 == 0xC0 {
            if position + 1 >= length {
                return None;
            }

            let pointer = ((size & 0x3F) << 8) | packet[position + 1] as usize;

            if end_offset.is_none() {
                end_offset = Some(position + 2);
            }

            jumps += 1;

            if pointer >= length || jumps > MAX_POINTER_JUMPS {
                return None;
            }

            position = pointer;
            continue;
        }

        // 0x40 / 0x80 label types are reserved and must be treated as a format error
        if size & 0xC0 != 0 {
            return None;
        }

        let next = position + 1 + size;

        if next > length {
            return None;
        }

        labels += 1;

        if labels > MAX_LABELS {
            return None;
        }

        if !out.is_empty() {
            out.push('.');
        }

        for index in 0..size {
            let byte = packet[position + 1 + index];
            let character = if is_control(byte) { '?' } else { byte as char };
            out.push(character);
        }

        if out.chars().count() > MAX_NAME_LENGTH {
            return None;
        }

        position = next;
    }

    Some((out, end_offset?))
}

pub struct QueryInfo {
    pub id: u16,
    pub qname: String,
    pub qtype: u16,
}

pub fn parse_query(packet: &[u8], length: usize) -> Option<QueryInfo> {
    if length < HEADER_SIZE || length > packet.len() {
        return None;
    }

    let id = read_u16(packet, 0, length)?;
    let flags = read_u16(packet, 2, length)?;

    // A response on the query path means we are looking at a loop; do not touch it
    if flags & FLAG_RESPONSE != 0 {
        return None;
    }

    let questions = read_u16(packet, 4, length)?;

    if questions != 1 {
        return None;
    }

    let (name, end_offset) = read_name(packet, HEADER_SIZE, length)?;

    let qtype = read_u16(packet, end_offset, length)?;
    let _qclass = read_u16(packet, end_offset + 2, length)?;

    Some(QueryInfo {
        id,
        qname: name,
        qtype,
    })
}

pub struct ResponseInfo {
    pub id: u16,
    pub rcode: u16,
    pub addresses: Vec<String>,
    pub cname: Option<String>,
    pub ttl: i32,
}

pub fn parse_response(packet: &[u8], length: usize) -> Option<ResponseInfo> {
    if length < HEADER_SIZE || length > packet.len() {
        return None;
    }

    let id = read_u16(packet, 0, length)?;
    let flags = read_u16(packet, 2, length)?;

    if flags & FLAG_RESPONSE == 0 {
        return None;
    }

    let rcode = flags & 0x000F;
    let questions = read_u16(packet, 4, length)? as usize;
    let answers = read_u16(packet, 6, length)? as usize;

    let mut offset = HEADER_SIZE;

    for _ in 0..questions {
        let (_, end_offset) = read_name(packet, offset, length)?;
        offset = end_offset + 4;

        if offset > length {
            return None;
        }
    }

    let mut addresses = Vec::new();
    let mut cname: Option<String> = None;
    let mut smallest_ttl: u64 = u64::MAX;

    for _ in 0..answers {
        let (_, end_offset) = read_name(packet, offset, length)?;
        offset = end_offset;

        let record_type = read_u16(packet, offset, length)?;
        let class = read_u16(packet, offset + 2, length)?;
        let ttl = read_u32(packet, offset + 4, length)? as u64;
        let data_length = read_u16(packet, offset + 8, length)? as usize;

        let data_start = offset + 10;
        let data_end = data_start + data_length;

        if data_end > length {
            return None;
        }

        if record_type == TYPE_A && class == CLASS_IN && data_length == 4 {
            if addresses.len() < MAX_ADDRESSES {
                addresses.push(format!(
                    "{}.{}.{}.{}",
                    packet[data_start],
                    packet[data_start + 1],
                    packet[data_start + 2],
                    packet[data_start + 3]
                ));
            }
        } else if record_type == TYPE_AAAA && class == CLASS_IN && data_length == 16 {
            if addresses.len() < MAX_ADDRESSES {
                addresses.push(format_ipv6(packet, data_start));
            }
        } else if record_type == TYPE_CNAME && data_length > 0 {
            if let Some((target, _)) = read_name(packet, data_start, length) {
                if cname.is_none() {
                    cname = Some(target);
                }
            }
        }

        if ttl < smallest_ttl {
            smallest_ttl = ttl;
        }

        offset = data_end;
    }

    let ttl = if smallest_ttl == u64::MAX {
        0
    } else {
        smallest_ttl.min(i32::MAX as u64) as i32
    };

    Some(ResponseInfo {
        id,
        rcode,
        addresses,
        cname,
        ttl,
    })
}

/// One DNS record as the capture importer reports it.
pub struct DnsRecord {
    pub timestamp_ms: i64,
    pub client_address: String,
    pub client_port: u16,
    pub server_address: String,
    pub server_port: u16,
    pub transaction_id: u16,
    pub is_response: bool,
    pub name: String,
    pub type_name: String,
    pub rcode: i32,
    pub addresses: Vec<String>,
    pub cname: Option<String>,
    pub ttl: i32,
}

pub fn is_dns_port(port: u16) -> bool {
    port == 53 || port == 5353
}

/// The question of a message as `PcapDns.readQuestion` reads it: its own bounded label walk,
/// where every byte outside printable ASCII becomes `?` and both A and AAAA style labels work.
fn read_question(message: &[u8]) -> Option<(String, u16)> {
    let length = message.len();

    if length < HEADER_SIZE {
        return None;
    }

    let questions = read_u16(message, 4, length)?;

    if questions == 0 {
        return None;
    }

    let mut out = String::new();
    let mut position = HEADER_SIZE;
    let mut end_offset: Option<usize> = None;
    let mut jumps = 0usize;
    let mut total = 0usize;

    loop {
        if position >= length {
            return None;
        }

        let length_byte = message[position] as usize;

        if length_byte == 0 {
            if end_offset.is_none() {
                end_offset = Some(position + 1);
            }
            break;
        }

        if length_byte & 0xC0 == 0xC0 {
            if position + 1 >= length {
                return None;
            }

            if end_offset.is_none() {
                end_offset = Some(position + 2);
            }

            jumps += 1;

            if jumps > MAX_POINTER_JUMPS {
                return None;
            }

            position = ((length_byte & 0x3F) << 8) | message[position + 1] as usize;
            continue;
        }

        if length_byte > 63 {
            return None;
        }

        if position + 1 + length_byte > length {
            return None;
        }

        total += length_byte + 1;

        if total > MAX_NAME_LENGTH {
            return None;
        }

        if !out.is_empty() {
            out.push('.');
        }

        for index in 0..length_byte {
            let byte = message[position + 1 + index];

            if (0x21..=0x7E).contains(&byte) {
                out.push(byte as char);
            } else {
                out.push('?');
            }
        }

        position += 1 + length_byte;
    }

    let end = end_offset?;

    if end + 4 > length {
        return None;
    }

    let qtype = read_u16(message, end, length)?;

    Some((if out.is_empty() { ".".to_string() } else { out }, qtype))
}

pub fn parse_dns(
    message: &[u8],
    timestamp_ms: i64,
    client_address: &str,
    client_port: u16,
    server_address: &str,
    server_port: u16,
) -> Option<DnsRecord> {
    if message.len() < HEADER_SIZE {
        return None;
    }

    let flags = read_u16(message, 2, message.len())?;
    let is_response = flags & FLAG_RESPONSE != 0;

    if is_response {
        let response = parse_response(message, message.len())?;
        let question = read_question(message);

        Some(DnsRecord {
            timestamp_ms,
            client_address: client_address.to_string(),
            client_port,
            server_address: server_address.to_string(),
            server_port,
            transaction_id: response.id,
            is_response: true,
            name: question
                .as_ref()
                .map(|(name, _)| name.clone())
                .unwrap_or_default(),
            type_name: question
                .as_ref()
                .map(|(_, qtype)| type_name(*qtype))
                .unwrap_or_default(),
            rcode: response.rcode as i32,
            addresses: response.addresses,
            cname: response.cname,
            ttl: response.ttl,
        })
    } else {
        let query = parse_query(message, message.len())?;

        Some(DnsRecord {
            timestamp_ms,
            client_address: client_address.to_string(),
            client_port,
            server_address: server_address.to_string(),
            server_port,
            transaction_id: query.id,
            is_response: false,
            name: query.qname,
            type_name: type_name(query.qtype),
            rcode: -1,
            addresses: Vec::new(),
            cname: None,
            ttl: 0,
        })
    }
}
