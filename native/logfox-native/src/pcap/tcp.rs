//! TCP reassembly and HTTP message probing for the capture analyser.
//!
//! A faithful port of `PcapTcpTracker.kt` and `PcapHttpParser.kt`: connections keyed by the
//! unordered endpoint pair, per-direction reassembly with bounded out-of-order buffering,
//! duplicate trimming and a bounded preview of each direction for HTTP detection.

use std::collections::HashMap;

const FLAG_FIN: u16 = 0x001;
const FLAG_SYN: u16 = 0x002;
const FLAG_RST: u16 = 0x004;
const FLAG_ACK: u16 = 0x010;

const MAX_PREVIEW_PER_DIRECTION: usize = 4096;
const MAX_PREVIEW_BYTES_TOTAL: usize = 8 * 1024 * 1024;
const MAX_PENDING_SEGMENTS: usize = 16;
const MAX_PENDING_BYTES_PER_DIRECTION: usize = 16 * 1024;
const MAX_PENDING_BYTES_TOTAL: usize = 8 * 1024 * 1024;

const MAX_HEADERS: usize = 32;
const MAX_HEADER_LENGTH: usize = 256;

fn sequence_difference(a: u32, b: u32) -> i32 {
    a.wrapping_sub(b) as i32
}

#[derive(Clone, Debug, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub struct Endpoint {
    pub address: String,
    pub port: u16,
}

impl Endpoint {
    pub fn new(address: &str, port: u16) -> Self {
        Self {
            address: address.to_string(),
            port,
        }
    }
}

#[derive(Clone, Debug)]
pub struct TcpStreamRow {
    pub id: u32,
    pub client: Endpoint,
    pub server: Endpoint,
    pub packets: u32,
    pub bytes: u64,
    pub first_timestamp_ms: i64,
    pub last_timestamp_ms: i64,
    pub syn: bool,
    pub fin: bool,
    pub rst: bool,
    pub http: bool,
    pub gaps: u32,
}

#[derive(Clone, Debug)]
pub struct HttpTransactionRow {
    pub stream_id: u32,
    pub timestamp_ms: i64,
    pub client_address: String,
    pub client_port: u16,
    pub server_address: String,
    pub server_port: u16,
    pub method: Option<String>,
    pub target: Option<String>,
    pub host: Option<String>,
    pub status_code: Option<i32>,
    pub request_headers: Vec<(String, String)>,
    pub response_headers: Vec<(String, String)>,
    pub content_type: Option<String>,
    pub request_bytes: u64,
    pub response_bytes: u64,
}

pub struct TrackerResult {
    pub streams: Vec<TcpStreamRow>,
    pub http: Vec<HttpTransactionRow>,
}

// ---- HTTP probing ------------------------------------------------------------------------

pub struct HttpMessage {
    pub method: Option<String>,
    pub target: Option<String>,
    pub status_code: Option<i32>,
    pub headers: Vec<(String, String)>,
    #[allow(dead_code)]
    pub complete: bool,
}

impl HttpMessage {
    fn header(&self, name: &str) -> Option<&str> {
        self.headers
            .iter()
            .find(|(key, _)| key == name)
            .map(|(_, value)| value.as_str())
    }
}

fn iso_text(bytes: &[u8]) -> Vec<char> {
    bytes.iter().map(|byte| *byte as char).collect()
}

fn is_space(char: char) -> bool {
    matches!(char, ' ' | '\t' | '\n' | '\r' | '\u{000B}' | '\u{000C}') || ('\u{001C}'..='\u{001F}').contains(&char)
}

fn trim(text: &[char]) -> &[char] {
    let mut start = 0;
    let mut end = text.len();

    while start < end && is_space(text[start]) {
        start += 1;
    }

    while end > start && is_space(text[end - 1]) {
        end -= 1;
    }

    &text[start..end]
}

fn ascii_lowercase(char: char) -> char {
    if char.is_ascii_uppercase() {
        char.to_ascii_lowercase()
    } else if ('\u{00C0}'..='\u{00DE}').contains(&char) && char != '\u{00D7}' {
        char::from_u32(char as u32 + 0x20).unwrap_or(char)
    } else {
        char
    }
}

fn lower(text: &[char]) -> String {
    text.iter().map(|char| ascii_lowercase(*char)).collect()
}

fn index_of_line_end(text: &[char], from: usize) -> Option<usize> {
    let mut index = from;

    while index < text.len() {
        if text[index] == '\n' {
            return Some(index);
        }

        if text[index] == '\r' && index + 1 < text.len() && text[index + 1] == '\n' {
            return Some(index);
        }

        index += 1;
    }

    None
}

fn terminator_length(text: &[char], at: usize) -> usize {
    if at < text.len() && text[at] == '\r' {
        2
    } else {
        1
    }
}

fn split_limit_space(text: &[char], limit: usize) -> Vec<String> {
    let mut pieces: Vec<String> = Vec::new();
    let mut start = 0usize;

    for index in 0..text.len() {
        if pieces.len() + 1 == limit {
            break;
        }

        if text[index] == ' ' {
            pieces.push(text[start..index].iter().collect());
            start = index + 1;
        }
    }

    pieces.push(text[start..].iter().collect());

    pieces
}

fn parse_headers(text: &[char], start: usize) -> (Vec<(String, String)>, bool) {
    let mut headers: Vec<(String, String)> = Vec::new();
    let mut index = start;

    while index < text.len() {
        let line_end = match index_of_line_end(text, index) {
            Some(value) => value,
            None => return (headers, false),
        };

        if line_end == index {
            return (headers, true);
        }

        if headers.len() < MAX_HEADERS {
            let line = &text[index..line_end];

            if let Some(colon) = line.iter().position(|char| *char == ':') {
                if colon > 0 {
                    let name: String = lower(trim(&line[..colon]));

                    if !name.is_empty() && !headers.iter().any(|(key, _)| *key == name) {
                        let value_chars = trim(&line[colon + 1..]);
                        let mut value: String = value_chars.iter().collect();

                        if value.chars().count() > MAX_HEADER_LENGTH {
                            value = value.chars().take(MAX_HEADER_LENGTH).collect();
                            value.push('…');
                        }

                        headers.push((name, value));
                    }
                }
            }
        }

        index = line_end + terminator_length(text, line_end);
    }

    (headers, false)
}

pub fn parse_http(preview: &[u8]) -> Option<HttpMessage> {
    if preview.is_empty() {
        return None;
    }

    let text = iso_text(preview);

    let first_line_end = index_of_line_end(&text, 0)?;

    if first_line_end == 0 {
        return None;
    }

    let first_line = &text[..first_line_end];
    let headers_start = first_line_end + terminator_length(&text, first_line_end);

    let first_line_text: String = first_line.iter().collect();

    if first_line_text.starts_with("HTTP/") {
        let pieces = split_limit_space(first_line, 3);

        if pieces.len() < 2 {
            return None;
        }

        let status_text: String = trim(&pieces[1].chars().collect::<Vec<char>>()).iter().collect();
        let status_code: i32 = status_text.trim().parse().ok()?;

        if !(100..=599).contains(&status_code) {
            return None;
        }

        let (headers, complete) = parse_headers(&text, headers_start);

        return Some(HttpMessage {
            method: None,
            target: None,
            status_code: Some(status_code),
            headers,
            complete,
        });
    }

    let pieces = split_limit_space(first_line, 3);

    if pieces.len() < 3 {
        return None;
    }

    const METHODS: [&str; 9] = [
        "GET", "POST", "PUT", "DELETE", "HEAD", "OPTIONS", "PATCH", "CONNECT", "TRACE",
    ];

    if !METHODS.contains(&pieces[0].as_str()) {
        return None;
    }

    let version: String = trim(&pieces[2].chars().collect::<Vec<char>>()).iter().collect();

    if !version.starts_with("HTTP/") {
        return None;
    }

    let (headers, complete) = parse_headers(&text, headers_start);

    Some(HttpMessage {
        method: Some(pieces[0].clone()),
        target: Some(pieces[1].clone()),
        status_code: None,
        headers,
        complete,
    })
}

// ---- tracker -----------------------------------------------------------------------------

struct Segment {
    sequence: u32,
    data: Vec<u8>,
}

#[derive(Default)]
struct DirectionState {
    initialized: bool,
    next_seq: u32,
    pending: Vec<Segment>,
    pending_bytes: usize,
    assembled_bytes: u64,
    dropped_bytes: u64,
    gaps: u32,
    preview: Vec<u8>,
}

impl DirectionState {
    fn reset(&mut self) {
        self.initialized = false;
        self.next_seq = 0;
        self.pending.clear();
        self.pending_bytes = 0;
        self.assembled_bytes = 0;
        self.dropped_bytes = 0;
        self.gaps = 0;
        self.preview.clear();
    }
}

#[derive(Default)]
struct Stream {
    a_to_b: DirectionState,
    b_to_a: DirectionState,
    packets: u32,
    first_timestamp_ms: i64,
    last_timestamp_ms: i64,
    syn: bool,
    fin: bool,
    rst: bool,
    syn_sender: Option<Endpoint>,
}

struct StreamKey {
    a: Endpoint,
    b: Endpoint,
}

impl StreamKey {
    fn of(source: &Endpoint, destination: &Endpoint) -> Self {
        if source <= destination {
            Self {
                a: source.clone(),
                b: destination.clone(),
            }
        } else {
            Self {
                a: destination.clone(),
                b: source.clone(),
            }
        }
    }
}

pub struct TcpTracker {
    max_streams: usize,
    max_stream_bytes_per_stream: usize,
    max_preview_per_direction: usize,
    max_preview_bytes_total: usize,
    max_pending_bytes_total: usize,
    streams: Vec<(StreamKey, Stream)>,
    index: HashMap<(String, u16, String, u16), usize>,
    pub dropped_streams: usize,
    total_preview_bytes: usize,
    total_pending_bytes: usize,
}

impl TcpTracker {
    pub fn new(max_streams: usize, max_stream_bytes_per_stream: usize) -> Self {
        Self {
            max_streams,
            max_stream_bytes_per_stream,
            max_preview_per_direction: MAX_PREVIEW_PER_DIRECTION,
            max_preview_bytes_total: MAX_PREVIEW_BYTES_TOTAL,
            max_pending_bytes_total: MAX_PENDING_BYTES_TOTAL,
            streams: Vec::new(),
            index: HashMap::new(),
            dropped_streams: 0,
            total_preview_bytes: 0,
            total_pending_bytes: 0,
        }
    }

    fn lookup_key(key: &StreamKey) -> (String, u16, String, u16) {
        (
            key.a.address.clone(),
            key.a.port,
            key.b.address.clone(),
            key.b.port,
        )
    }

    #[allow(clippy::too_many_arguments)] // packet tuple fields passed explicitly
    pub fn on_segment(
        &mut self,
        timestamp_ms: i64,
        source: &Endpoint,
        destination: &Endpoint,
        sequence: u32,
        flags: u16,
        payload: &[u8],
        payload_offset: usize,
        payload_length: usize,
    ) {
        let key = StreamKey::of(source, destination);
        let lookup = Self::lookup_key(&key);

        let index = match self.index.get(&lookup) {
            Some(index) => *index,
            None => {
                if self.streams.len() >= self.max_streams {
                    self.dropped_streams += 1;

                    return;
                }

                let position = self.streams.len();

                self.streams.push((key, Stream::default()));
                self.index.insert(lookup, position);

                position
            }
        };

        let syn = flags & FLAG_SYN != 0;
        let syn_ack = syn && (flags & FLAG_ACK != 0);

        {
            let TcpTracker {
                streams,
                total_pending_bytes,
                total_preview_bytes,
                ..
            } = self;

            let (key, stream) = &mut streams[index];
            let direction_is_a = source == &key.a;
            let direction = if direction_is_a {
                &mut stream.a_to_b
            } else {
                &mut stream.b_to_a
            };

            let same_sequence =
                direction.initialized && direction.next_seq == sequence.wrapping_add(1);

            let reset = syn
                && !syn_ack
                && !same_sequence
                && (direction.initialized || stream.fin || stream.rst);

            if reset {
                for direction in [&mut stream.a_to_b, &mut stream.b_to_a] {
                    *total_pending_bytes =
                        total_pending_bytes.saturating_sub(direction.pending_bytes);
                    *total_preview_bytes =
                        total_preview_bytes.saturating_sub(direction.preview.len());
                    direction.reset();
                }

                stream.packets = 0;
                stream.first_timestamp_ms = 0;
                stream.last_timestamp_ms = 0;
                stream.syn = false;
                stream.fin = false;
                stream.rst = false;
                stream.syn_sender = None;
            }
        }

        let direction_is_a = source == &self.streams[index].0.a;

        self.process_segment(
            index,
            direction_is_a,
            timestamp_ms,
            source,
            sequence,
            flags,
            syn,
            payload,
            payload_offset,
            payload_length,
        );
    }

    #[allow(clippy::too_many_arguments)]
    fn process_segment(
        &mut self,
        index: usize,
        direction_is_a: bool,
        timestamp_ms: i64,
        source: &Endpoint,
        sequence: u32,
        flags: u16,
        syn: bool,
        payload: &[u8],
        payload_offset: usize,
        payload_length: usize,
    ) {
        let max_stream_bytes = self.max_stream_bytes_per_stream;
        let max_preview_per_direction = self.max_preview_per_direction;
        let max_preview_bytes_total = self.max_preview_bytes_total;
        let max_pending_bytes_total = self.max_pending_bytes_total;

        let TcpTracker {
            streams,
            total_preview_bytes,
            total_pending_bytes,
            ..
        } = self;

        let (key, stream) = &mut streams[index];
        let _ = key;

        stream.packets += 1;

        if stream.packets == 1 {
            stream.first_timestamp_ms = timestamp_ms;
        }

        stream.last_timestamp_ms = timestamp_ms;

        if syn {
            stream.syn = true;

            if flags & FLAG_ACK == 0 && stream.syn_sender.is_none() {
                stream.syn_sender = Some(source.clone());
            }
        }

        if flags & FLAG_FIN != 0 {
            stream.fin = true;
        }

        let direction = if direction_is_a {
            &mut stream.a_to_b
        } else {
            &mut stream.b_to_a
        };

        if flags & FLAG_RST != 0 {
            stream.rst = true;

            *total_pending_bytes = total_pending_bytes.saturating_sub(direction.pending_bytes);
            direction.pending_bytes = 0;
            direction.pending.clear();
        }

        if syn && !direction.initialized {
            direction.initialized = true;
            direction.next_seq = sequence.wrapping_add(1);
        }

        if payload_length == 0 {
            return;
        }

        if payload_offset >= payload.len() || payload_offset + payload_length > payload.len() {
            return;
        }

        let mut start_sequence = sequence.wrapping_add(if syn { 1 } else { 0 });

        if !direction.initialized {
            direction.initialized = true;
            direction.next_seq = start_sequence;
        }

        let end_sequence = start_sequence.wrapping_add(payload_length as u32);

        if sequence_difference(end_sequence, direction.next_seq) <= 0 {
            return;
        }

        let mut offset = payload_offset;
        let mut length = payload_length;

        if sequence_difference(start_sequence, direction.next_seq) < 0 {
            let trim = sequence_difference(direction.next_seq, start_sequence) as usize;

            offset += trim;
            length -= trim;
            start_sequence = direction.next_seq;
        }

        if length == 0 {
            return;
        }

        let data = &payload[offset..offset + length];

        if start_sequence == direction.next_seq {
            append(
                direction,
                data,
                max_stream_bytes,
                max_preview_per_direction,
                max_preview_bytes_total,
                total_preview_bytes,
            );

            direction.next_seq = start_sequence.wrapping_add(length as u32);

            drain_pending(
                direction,
                max_stream_bytes,
                max_preview_per_direction,
                max_preview_bytes_total,
                total_preview_bytes,
                total_pending_bytes,
            );
        } else {
            insert_pending(
                direction,
                start_sequence,
                data,
                max_stream_bytes,
                max_preview_per_direction,
                max_preview_bytes_total,
                max_pending_bytes_total,
                total_preview_bytes,
                total_pending_bytes,
            );
        }
    }

    pub fn finish(&mut self) -> TrackerResult {
        let mut streams_out = Vec::with_capacity(self.streams.len());
        let mut http_out = Vec::new();
        for (next_id, (key, stream)) in (1_u32..).zip(self.streams.iter()) {
            let from_a = parse_http(&stream.a_to_b.preview);
            let from_b = parse_http(&stream.b_to_a.preview);

            let client_is_a = if from_a
                .as_ref()
                .map(|message| message.method.is_some())
                .unwrap_or(false)
            {
                true
            } else if from_b
                .as_ref()
                .map(|message| message.method.is_some())
                .unwrap_or(false)
            {
                false
            } else if let Some(sender) = &stream.syn_sender {
                sender == &key.a
            } else {
                key.a.port > key.b.port
            };

            let (client, server) = if client_is_a {
                (&key.a, &key.b)
            } else {
                (&key.b, &key.a)
            };

            let (client_to_server, server_to_client) = if client_is_a {
                (&stream.a_to_b, &stream.b_to_a)
            } else {
                (&stream.b_to_a, &stream.a_to_b)
            };

            let request = if client_is_a {
                from_a.as_ref().filter(|message| message.method.is_some())
            } else {
                from_b.as_ref().filter(|message| message.method.is_some())
            };

            let response = if client_is_a {
                from_b
                    .as_ref()
                    .filter(|message| message.status_code.is_some())
            } else {
                from_a
                    .as_ref()
                    .filter(|message| message.status_code.is_some())
            };

            let is_http = request.is_some() || response.is_some();
            let id = next_id;

            streams_out.push(TcpStreamRow {
                id,
                client: client.clone(),
                server: server.clone(),
                packets: stream.packets,
                bytes: client_to_server.assembled_bytes + server_to_client.assembled_bytes,
                first_timestamp_ms: stream.first_timestamp_ms,
                last_timestamp_ms: stream.last_timestamp_ms,
                syn: stream.syn,
                fin: stream.fin,
                rst: stream.rst,
                http: is_http,
                gaps: stream.a_to_b.gaps + stream.b_to_a.gaps,
            });

            if !is_http {
                continue;
            }

            http_out.push(HttpTransactionRow {
                stream_id: id,
                timestamp_ms: stream.first_timestamp_ms,
                client_address: client.address.clone(),
                client_port: client.port,
                server_address: server.address.clone(),
                server_port: server.port,
                method: request.and_then(|message| message.method.clone()),
                target: request.and_then(|message| message.target.clone()),
                host: request
                    .and_then(|message| message.header("host"))
                    .map(|value| value.to_string()),
                status_code: response.and_then(|message| message.status_code),
                request_headers: request
                    .map(|message| message.headers.clone())
                    .unwrap_or_default(),
                response_headers: response
                    .map(|message| message.headers.clone())
                    .unwrap_or_default(),
                content_type: response
                    .and_then(|message| message.header("content-type"))
                    .map(|value| value.to_string()),
                request_bytes: client_to_server.assembled_bytes,
                response_bytes: server_to_client.assembled_bytes,
            });
        }

        TrackerResult {
            streams: streams_out,
            http: http_out,
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn append(
    direction: &mut DirectionState,
    data: &[u8],
    max_stream_bytes: usize,
    max_preview_per_direction: usize,
    max_preview_bytes_total: usize,
    total_preview_bytes: &mut usize,
) {
    let room = max_stream_bytes as i64 - direction.assembled_bytes as i64;

    if room <= 0 {
        direction.dropped_bytes += data.len() as u64;

        return;
    }

    let take = (data.len() as i64).min(room) as usize;

    direction.assembled_bytes += take as u64;

    if take < data.len() {
        direction.dropped_bytes += (data.len() - take) as u64;
    }

    let preview_room = max_preview_per_direction.saturating_sub(direction.preview.len());

    if preview_room == 0 {
        return;
    }

    let budget_room = max_preview_bytes_total.saturating_sub(*total_preview_bytes);

    if budget_room == 0 {
        return;
    }

    let write = take.min(preview_room).min(budget_room);

    direction.preview.extend_from_slice(&data[..write]);
    *total_preview_bytes += write;
}

#[allow(clippy::too_many_arguments)]
fn drain_pending(
    direction: &mut DirectionState,
    max_stream_bytes: usize,
    max_preview_per_direction: usize,
    max_preview_bytes_total: usize,
    total_preview_bytes: &mut usize,
    total_pending_bytes: &mut usize,
) {
    while !direction.pending.is_empty() {
        let mut selected: Option<usize> = None;
        let mut earliest: u32 = 0;

        for (position, segment) in direction.pending.iter().enumerate() {
            if sequence_difference(segment.sequence, direction.next_seq) <= 0
                && (selected.is_none()
                    || sequence_difference(segment.sequence, earliest) < 0)
            {
                selected = Some(position);
                earliest = segment.sequence;
            }
        }

        let Some(index) = selected else {
            return;
        };

        let segment = direction.pending.remove(index);

        direction.pending_bytes -= segment.data.len();
        *total_pending_bytes = total_pending_bytes.saturating_sub(segment.data.len());

        let end = segment
            .sequence
            .wrapping_add(segment.data.len() as u32);

        if sequence_difference(end, direction.next_seq) <= 0 {
            continue;
        }

        let mut offset = 0usize;
        let trim = sequence_difference(direction.next_seq, segment.sequence);

        if trim > 0 {
            offset = trim as usize;
        }

        let data: &[u8] = if offset == 0 {
            &segment.data
        } else {
            &segment.data[offset..]
        };

        append(
            direction,
            data,
            max_stream_bytes,
            max_preview_per_direction,
            max_preview_bytes_total,
            total_preview_bytes,
        );

        direction.next_seq = segment
            .sequence
            .wrapping_add(offset as u32)
            .wrapping_add(data.len() as u32);
    }
}

#[allow(clippy::too_many_arguments)]
fn insert_pending(
    direction: &mut DirectionState,
    sequence: u32,
    data: &[u8],
    max_stream_bytes: usize,
    max_preview_per_direction: usize,
    max_preview_bytes_total: usize,
    max_pending_bytes_total: usize,
    total_preview_bytes: &mut usize,
    total_pending_bytes: &mut usize,
) {
    let too_many = direction.pending.len() >= MAX_PENDING_SEGMENTS;
    let too_large = direction.pending_bytes + data.len() > MAX_PENDING_BYTES_PER_DIRECTION;
    let no_budget = *total_pending_bytes + data.len() > max_pending_bytes_total;

    if too_many || too_large || no_budget {
        direction.gaps += 1;

        *total_pending_bytes = total_pending_bytes.saturating_sub(direction.pending_bytes);
        direction.pending_bytes = 0;
        direction.pending.clear();

        append(
            direction,
            data,
            max_stream_bytes,
            max_preview_per_direction,
            max_preview_bytes_total,
            total_preview_bytes,
        );

        direction.next_seq = sequence.wrapping_add(data.len() as u32);

        return;
    }

    direction.pending.push(Segment {
        sequence,
        data: data.to_vec(),
    });
    direction.pending_bytes += data.len();
    *total_pending_bytes += data.len();
}
