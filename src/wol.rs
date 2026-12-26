//! Wake-on-LAN magic packet builder + sender (used by `--wol <MAC>`).

use std::net::UdpSocket;

pub const MAGIC_REPEAT: usize = 16;

pub fn normalize_mac(mac: &str) -> Result<String, String> {
    let cleaned = mac
        .trim()
        .replace(['-', '.', ' '], ":")
        .to_ascii_uppercase();
    let parts: Vec<&str> = cleaned.split(':').collect();
    if parts.len() != 6 || parts.iter().any(|p| p.len() != 2 || !p.chars().all(|c| c.is_ascii_hexdigit())) {
        return Err(format!("올바른 MAC 주소가 아닙니다: {mac:?} (예: 00:11:22:33:44:55)"));
    }
    Ok(parts.join(":"))
}

pub fn build_magic_packet(mac: &str) -> Result<Vec<u8>, String> {
    let normalized = normalize_mac(mac)?;
    let mut mac_bytes = [0u8; 6];
    for (i, part) in normalized.split(':').enumerate() {
        mac_bytes[i] = u8::from_str_radix(part, 16).map_err(|_| format!("MAC 주소 해석 실패: {mac:?}"))?;
    }
    let mut packet = Vec::with_capacity(6 + MAGIC_REPEAT * 6);
    packet.extend_from_slice(&[0xFF; 6]);
    for _ in 0..MAGIC_REPEAT {
        packet.extend_from_slice(&mac_bytes);
    }
    Ok(packet)
}

pub fn send_magic_packet(mac: &str, broadcast: &str, port: u16) -> Result<(), String> {
    let packet = build_magic_packet(mac)?;
    let socket = UdpSocket::bind("0.0.0.0:0").map_err(|e| format!("UDP 소켓 생성 실패: {e}"))?;
    socket.set_broadcast(true).map_err(|e| format!("브로드캐스트 설정 실패: {e}"))?;
    let sent = socket
        .send_to(&packet, (broadcast, port))
        .map_err(|e| format!("매직패킷 전송 실패: {e}"))?;
    if sent != packet.len() {
        return Err(format!("매직패킷을 일부만 보냈습니다 ({sent}/{} 바이트)", packet.len()));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn builds_standard_magic_packet() {
        let packet = build_magic_packet("aa-bb-cc-dd-ee-ff").unwrap();
        assert_eq!(packet.len(), 102);
        assert_eq!(&packet[..6], &[0xFF; 6]);
        let mac = [0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0xFF];
        for i in 0..MAGIC_REPEAT {
            assert_eq!(&packet[6 + i * 6..6 + (i + 1) * 6], &mac);
        }
    }

    #[test]
    fn normalizes_and_rejects_macs() {
        assert_eq!(normalize_mac("aa.bb.cc.dd.ee.ff").unwrap(), "AA:BB:CC:DD:EE:FF");
        assert_eq!(normalize_mac(" AA-BB-CC-DD-EE-FF ").unwrap(), "AA:BB:CC:DD:EE:FF");
        assert!(normalize_mac("not-a-mac").is_err());
        assert!(normalize_mac("zz:11:22:33:44:55").is_err());
        assert!(normalize_mac("aa:bb:cc:dd:ee").is_err());
    }
}
