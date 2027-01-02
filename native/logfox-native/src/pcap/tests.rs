use super::*;

fn classic_pcap(packets: &[(u32, u32, Vec<u8>)], little: bool, nano: bool) -> Vec<u8> {
    let mut out = Vec::new();

    let magic: u32 = match (little, nano) {
        (true, false) => PCAP_MAGIC_MICROSECOND_LITTLE,
        (false, false) => PCAP_MAGIC_MICROSECOND_BIG,
        (true, true) => PCAP_MAGIC_NANOSECOND_LITTLE,
        (false, true) => PCAP_MAGIC_NANOSECOND_BIG,
    };

    let write_u32 = |out: &mut Vec<u8>, value: u32| {
        if little {
            out.extend_from_slice(&value.to_le_bytes());
        } else {
            out.extend_from_slice(&value.to_be_bytes());
        }
    };

    // The magic is compared as it reads big-endian: a little-endian file has its bytes
    // reversed, so the constant is written big-endian regardless of the file's byte order
    out.extend_from_slice(&magic.to_be_bytes());
    out.extend_from_slice(&[0, 2, 0, 4]);
    out.extend_from_slice(&[0; 8]);
    write_u32(&mut out, 65535);
    write_u32(&mut out, 1);

    for (seconds, fraction, packet) in packets {
        write_u32(&mut out, *seconds);
        write_u32(&mut out, *fraction);
        write_u32(&mut out, packet.len() as u32);
        write_u32(&mut out, packet.len() as u32);
        out.extend_from_slice(packet);
    }

    out
}

fn ethernet_ipv4(protocol: u8, src: [u8; 4], dst: [u8; 4], payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    out.extend_from_slice(&[0, 1, 2, 3, 4, 5]);
    out.extend_from_slice(&[6, 7, 8, 9, 10, 11]);
    out.extend_from_slice(&[0x08, 0x00]);

    let total_length = (20 + payload.len()) as u16;

    out.push(0x45);
    out.push(0);
    out.extend_from_slice(&total_length.to_be_bytes());
    out.extend_from_slice(&[0, 0, 0, 0]);
    out.push(64);
    out.push(protocol);
    out.extend_from_slice(&[0, 0]);
    out.extend_from_slice(&src);
    out.extend_from_slice(&dst);
    out.extend_from_slice(payload);
    out
}

fn udp(sport: u16, dport: u16, payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    out.extend_from_slice(&sport.to_be_bytes());
    out.extend_from_slice(&dport.to_be_bytes());
    out.extend_from_slice(&((8 + payload.len()) as u16).to_be_bytes());
    out.extend_from_slice(&[0, 0]);
    out.extend_from_slice(payload);
    out
}

fn tcp(sport: u16, dport: u16, seq: u32, flags: u8, payload: &[u8]) -> Vec<u8> {
    let mut out = Vec::new();
    out.extend_from_slice(&sport.to_be_bytes());
    out.extend_from_slice(&dport.to_be_bytes());
    out.extend_from_slice(&seq.to_be_bytes());
    out.extend_from_slice(&0u32.to_be_bytes());
    out.push(0x50);
    out.push(flags);
    out.extend_from_slice(&65535u16.to_be_bytes());
    out.extend_from_slice(&[0, 0, 0, 0]);
    out.extend_from_slice(payload);
    out
}

fn dns_name(name: &str) -> Vec<u8> {
    let mut out = Vec::new();

    for label in name.split('.') {
        out.push(label.len() as u8);
        out.extend_from_slice(label.as_bytes());
    }

    out.push(0);
    out
}

fn dns_query(id: u16, name: &str) -> Vec<u8> {
    let mut out = Vec::new();
    out.extend_from_slice(&id.to_be_bytes());
    out.extend_from_slice(&0x0100u16.to_be_bytes());
    out.extend_from_slice(&1u16.to_be_bytes());
    out.extend_from_slice(&[0, 0, 0, 0, 0, 0]);
    out.extend_from_slice(&dns_name(name));
    out.extend_from_slice(&1u16.to_be_bytes());
    out.extend_from_slice(&1u16.to_be_bytes());
    out
}

fn dns_response(id: u16, name: &str) -> Vec<u8> {
    let mut out = Vec::new();
    out.extend_from_slice(&id.to_be_bytes());
    out.extend_from_slice(&0x8180u16.to_be_bytes());
    out.extend_from_slice(&1u16.to_be_bytes());
    out.extend_from_slice(&1u16.to_be_bytes());
    out.extend_from_slice(&[0, 0, 0, 0]);
    out.extend_from_slice(&dns_name(name));
    out.extend_from_slice(&1u16.to_be_bytes());
    out.extend_from_slice(&1u16.to_be_bytes());
    out.extend_from_slice(&[0xC0, 0x0C]);
    out.extend_from_slice(&1u16.to_be_bytes());
    out.extend_from_slice(&1u16.to_be_bytes());
    out.extend_from_slice(&300u32.to_be_bytes());
    out.extend_from_slice(&4u16.to_be_bytes());
    out.extend_from_slice(&[93, 184, 216, 34]);
    out
}

#[test]
fn classic_pcap_parses_dns_query_and_response() {
    let query = ethernet_ipv4(17, [10, 0, 0, 2], [8, 8, 8, 8], &udp(40000, 53, &dns_query(0x1234, "example.com")));
    let response = ethernet_ipv4(
        17,
        [8, 8, 8, 8],
        [10, 0, 0, 2],
        &udp(53, 40000, &dns_response(0x1234, "example.com")),
    );

    let capture = classic_pcap(
        &[
            (1_700_000_000, 123_456, query),
            (1_700_000_001, 654_321, response),
        ],
        true,
        false,
    );

    // Whole buffer and byte-at-a-time feeding must agree
    for chunk in [0usize, 1, 7, 64] {
        let mut session = PcapSession::new(Limits::default());
        let mut offset = 0;

        if chunk == 0 {
            session.feed(&capture, true);
        } else {
            while offset < capture.len() {
                let end = (offset + chunk).min(capture.len());
                session.feed(&capture[offset..end], end == capture.len());
                offset = end;
            }
        }

        let json = session.finish(Some("dns.pcap".to_string()), Some(capture.len() as u64));

        assert!(json.contains("\"ok\":true"), "{}", json);
        assert!(json.contains("\"format\":\"pcap\""), "{}", json);
        assert!(json.contains("\"byteOrder\":\"little\""), "{}", json);
        assert!(json.contains("\"packets\":2"), "{}", json);
        assert!(json.contains("\"udpPackets\":2"), "{}", json);
        assert!(json.contains("\"dnsRecords\":2"), "{}", json);
        assert!(json.contains("\"name\":\"example.com\""), "{}", json);
        assert!(json.contains("\"typeName\":\"A\""), "{}", json);
        assert!(json.contains("\"addresses\":[\"93.184.216.34\"]"), "{}", json);
        assert!(json.contains("\"firstTimestampMs\":1700000000123"), "{}", json);
        assert!(json.contains("\"lastTimestampMs\":1700000001654"), "{}", json);
        assert!(json.contains("\"isResponse\":false"), "{}", json);
        assert!(json.contains("\"isResponse\":true"), "{}", json);
    }
}

#[test]
fn tcp_stream_reassembles_http_transaction() {
    let client = [10, 0, 0, 2];
    let server = [93, 184, 216, 34];

    let syn = ethernet_ipv4(6, client, server, &tcp(40000, 80, 1000, 0x02, &[]));
    let syn_ack = ethernet_ipv4(6, server, client, &tcp(80, 40000, 5000, 0x12, &[]));
    let request = ethernet_ipv4(
        6,
        client,
        server,
        &tcp(
            40000,
            80,
            1001,
            0x18,
            b"GET /index.html HTTP/1.1\r\nHost: example.com\r\nUser-Agent: test\r\n\r\n",
        ),
    );
    let response = ethernet_ipv4(
        6,
        server,
        client,
        &tcp(
            80,
            40000,
            5001,
            0x18,
            b"HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: 2\r\n\r\nhi",
        ),
    );

    let capture = classic_pcap(
        &[
            (10, 0, syn),
            (10, 100, syn_ack),
            (10, 200, request),
            (10, 300, response),
        ],
        true,
        false,
    );

    let mut session = PcapSession::new(Limits::default());
    assert_eq!(session.feed(&capture, true), FEED_DONE);

    let json = session.finish(Some("http.pcap".to_string()), None);

    assert!(json.contains("\"ok\":true"), "{}", json);
    assert!(json.contains("\"tcpPackets\":4"), "{}", json);
    assert!(json.contains("\"tcpStreams\":1"), "{}", json);
    assert!(json.contains("\"httpTransactions\":1"), "{}", json);
    assert!(json.contains("\"method\":\"GET\""), "{}", json);
    assert!(json.contains("\"target\":\"/index.html\""), "{}", json);
    assert!(json.contains("\"host\":\"example.com\""), "{}", json);
    assert!(json.contains("\"statusCode\":200"), "{}", json);
    assert!(json.contains("\"contentType\":\"text/html\""), "{}", json);
    assert!(json.contains("\"http\":true"), "{}", json);
    assert!(json.contains("\"syn\":true"), "{}", json);
}

#[test]
fn truncated_capture_adds_note_without_failing() {
    let dns = ethernet_ipv4(17, [10, 0, 0, 2], [8, 8, 8, 8], &udp(40000, 53, &dns_query(1, "a.b")));
    let mut capture = classic_pcap(&[(1, 0, dns.clone())], true, false);

    // Cut the last packet in half
    capture.truncate(capture.len() - 5);

    let mut session = PcapSession::new(Limits::default());
    let code = session.feed(&capture, true);
    assert_eq!(code, FEED_DONE);

    let json = session.finish(None, None);

    assert!(json.contains("\"ok\":true"), "{}", json);
    assert!(json.contains("the file ends inside a packet"), "{}", json);
}

#[test]
fn unknown_magic_is_a_clear_error() {
    let mut session = PcapSession::new(Limits::default());
    let code = session.feed(b"NOPE12345678", true);
    assert_eq!(code, FEED_ERROR);

    let json = session.finish(None, None);
    assert!(json.contains("\"ok\":false"), "{}", json);
    assert!(json.contains("unknown magic 0x4e4f5045"), "{}", json);
}

#[test]
fn game_of_limits_reports_stopped_early() {
    let packet = ethernet_ipv4(17, [10, 0, 0, 2], [8, 8, 8, 8], &udp(40000, 1234, b"payload"));
    let capture = classic_pcap(&[(1, 0, packet.clone()), (2, 0, packet)], true, false);

    let limits = Limits {
        max_packets: 1,
        ..Limits::default()
    };

    let mut session = PcapSession::new(limits);
    let code = session.feed(&capture, true);
    assert_eq!(code, FEED_DONE);

    let json = session.finish(None, None);

    assert!(json.contains("\"packets\":1"), "{}", json);
    assert!(json.contains("\"stoppedEarly\":true"), "{}", json);
    assert!(json.contains("stopped after 1 packets"), "{}", json);
}

fn pcapng_block(block_type: u32, body: &[u8], little: bool) -> Vec<u8> {
    let mut out = Vec::new();
    let total = (12 + body.len()) as u32;
    let write = |out: &mut Vec<u8>, value: u32| {
        if little {
            out.extend_from_slice(&value.to_le_bytes());
        } else {
            out.extend_from_slice(&value.to_be_bytes());
        }
    };

    write(&mut out, block_type);
    write(&mut out, total);
    out.extend_from_slice(body);
    write(&mut out, total);
    out
}

#[test]
fn pcapng_enhanced_packet_block_is_parsed() {
    let mut capture = Vec::new();

    // Section header block: type, length, byte-order magic, version, section length, trailer
    let mut shb_body = Vec::new();
    shb_body.extend_from_slice(&0x1A2B3C4Du32.to_le_bytes()); // little-endian byte-order magic on the wire
    shb_body.extend_from_slice(&[1, 0, 0, 0]);
    shb_body.extend_from_slice(&(-1i64).to_le_bytes());
    capture.extend_from_slice(&pcapng_block(PCAPNG_SECTION_HEADER, &shb_body, true));

    // Interface description block: link type 1 (Ethernet), reserved, snaplen 65535
    let mut idb_body = Vec::new();
    idb_body.extend_from_slice(&1u16.to_le_bytes());
    idb_body.extend_from_slice(&0u16.to_le_bytes());
    idb_body.extend_from_slice(&65535u32.to_le_bytes());
    capture.extend_from_slice(&pcapng_block(PCAPNG_INTERFACE_DESCRIPTION, &idb_body, true));

    // Enhanced packet block with a DNS query packet
    let dns = ethernet_ipv4(17, [10, 0, 0, 2], [8, 8, 8, 8], &udp(40000, 53, &dns_query(7, "ng.test")));
    let mut epb_body = Vec::new();
    epb_body.extend_from_slice(&0u32.to_le_bytes());
    epb_body.extend_from_slice(&0u32.to_le_bytes());
    epb_body.extend_from_slice(&(2_000_000u32).to_le_bytes()); // 2000 ms in microseconds
    epb_body.extend_from_slice(&(dns.len() as u32).to_le_bytes());
    epb_body.extend_from_slice(&(dns.len() as u32).to_le_bytes());
    epb_body.extend_from_slice(&dns);
    capture.extend_from_slice(&pcapng_block(PCAPNG_ENHANCED_PACKET, &epb_body, true));

    let mut session = PcapSession::new(Limits::default());
    assert_eq!(session.feed(&capture, true), FEED_DONE);

    let json = session.finish(Some("ng.pcapng".to_string()), None);

    assert!(json.contains("\"ok\":true"), "{}", json);
    assert!(json.contains("\"format\":\"pcapng\""), "{}", json);
    assert!(json.contains("\"packets\":1"), "{}", json);
    assert!(json.contains("\"dnsRecords\":1"), "{}", json);
    assert!(json.contains("\"name\":\"ng.test\""), "{}", json);
    assert!(json.contains("\"firstTimestampMs\":2000"), "{}", json);
}

#[test]
fn ipv6_formatting_matches_rfc5952() {
    let bytes = [0x20, 0x01, 0x0d, 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1];
    assert_eq!(packet::format_ipv6(&bytes, 0), "2001:db8::1");

    let loopback = [0u8; 16];
    assert_eq!(packet::format_ipv6(&loopback, 0), "::");

    let mapped = [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff, 192, 0, 2, 1];
    assert_eq!(packet::format_ipv6(&mapped, 0), "::ffff:c000:201");
}
