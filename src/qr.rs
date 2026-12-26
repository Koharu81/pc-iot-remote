//! Terminal QR rendering (ANSI background blocks) for the pairing URL.

use qrcode::types::Color;
use qrcode::QrCode;

const BORDER: usize = 2;

/// Render `data` as an ANSI QR code (2 spaces per module, 1 module wide).
pub fn render_qr_ansi(data: &str) -> Option<String> {
    let code = QrCode::with_error_correction_level(data.as_bytes(), qrcode::EcLevel::L).ok()?;
    let width = code.width();
    let colors = code.to_colors();
    let total = width + BORDER * 2;
    let mut out = String::with_capacity(total * (total * 10 + 8));
    for y in 0..total {
        for x in 0..total {
            let inside = x >= BORDER && y >= BORDER && x < BORDER + width && y < BORDER + width;
            let dark = inside && colors[(y - BORDER) * width + (x - BORDER)] == Color::Dark;
            out.push_str(if dark { "\x1b[40m  " } else { "\x1b[47m  " });
        }
        out.push_str("\x1b[0m\n");
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn renders_square_ansi_matrix() {
        let qr = render_qr_ansi("http://192.168.0.10:8765/").expect("qr should render");
        let lines: Vec<&str> = qr.lines().collect();
        assert!(lines.len() > 15, "expected a real QR matrix, got {} lines", lines.len());
        assert!(lines.iter().all(|l| l.ends_with("\x1b[0m")));
        assert!(qr.contains("\x1b[40m"));
        assert!(qr.contains("\x1b[47m"));
        let first_len = lines[0].len();
        assert!(lines.iter().all(|l| l.len() == first_len));
    }
}
