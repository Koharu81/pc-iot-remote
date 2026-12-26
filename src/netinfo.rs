//! LAN IPv4 address discovery for the pairing banner.

use std::net::{IpAddr, Ipv4Addr, SocketAddr, UdpSocket};

use sysinfo::Networks;

/// Non-loopback, non-link-local IPv4 addresses of this machine, sorted.
pub fn lan_ipv4_addresses() -> Vec<String> {
    let mut ips: Vec<String> = Vec::new();
    if let Ok(networks) = Networks::new_with_refreshed_list() {
        for (name, data) in networks.iter() {
            let iface = name.to_string_lossy();
            if iface == "lo" || iface.starts_with("lo") {
                continue;
            }
            for net in data.ip_networks() {
                if let IpAddr::V4(v4) = net.addr {
                    if v4.is_loopback() || v4.is_link_local() || v4.is_unspecified() {
                        continue;
                    }
                    let text = v4.to_string();
                    if !ips.contains(&text) {
                        ips.push(text);
                    }
                }
            }
        }
    }
    if ips.is_empty() {
        if let Some(v4) = route_local_ipv4() {
            ips.push(v4.to_string());
        }
    }
    ips.sort();
    ips
}

fn route_local_ipv4() -> Option<Ipv4Addr> {
    let sock = UdpSocket::bind("0.0.0.0:0").ok()?;
    // UDP connect only selects a route; no packet is sent for an unconnected send_to.
    sock.connect("10.255.255.255:1").ok()?;
    match sock.local_addr().ok()? {
        SocketAddr::V4(addr) if !addr.ip().is_loopback() && !addr.ip().is_link_local() => Some(*addr.ip()),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lan_addresses_never_loopback_or_link_local() {
        for ip in lan_ipv4_addresses() {
            assert!(!ip.starts_with("127."), "loopback leaked: {ip}");
            assert!(!ip.starts_with("169.254."), "link-local leaked: {ip}");
        }
    }
}
