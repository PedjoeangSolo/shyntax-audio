//! Pure-std ISO/IEC 18004 QR Code generator (Byte mode, ECC Level L, Versions 1–4).
//! Zero external dependencies; used to render a scannable QR code for the LAN Remote Control URL.

/// A square QR code matrix (`true` = dark module, `false` = light module).
#[derive(Clone, Debug)]
pub struct QrMatrix {
    pub size: usize,
    pub modules: Vec<bool>,
}

impl QrMatrix {
    pub fn get(&self, x: usize, y: usize) -> bool {
        self.modules[y * self.size + x]
    }
}

struct VersionSpec {
    version: usize,
    size: usize,
    data_codewords: usize,
    ecc_codewords: usize,
    align_pos: Option<usize>,
}

// ISO/IEC 18004 single-block ECC-L tables for Versions 1..=4 (capacity up to 78 bytes).
const VERSIONS: [VersionSpec; 4] = [
    VersionSpec {
        version: 1,
        size: 21,
        data_codewords: 19,
        ecc_codewords: 7,
        align_pos: None,
    },
    VersionSpec {
        version: 2,
        size: 25,
        data_codewords: 34,
        ecc_codewords: 10,
        align_pos: Some(18),
    },
    VersionSpec {
        version: 3,
        size: 29,
        data_codewords: 55,
        ecc_codewords: 15,
        align_pos: Some(22),
    },
    VersionSpec {
        version: 4,
        size: 33,
        data_codewords: 80,
        ecc_codewords: 20,
        align_pos: Some(26),
    },
];

/// Encode a UTF-8 string (up to 78 bytes) into a standard scannable QR Code (ECC-L).
pub fn encode_qr(text: &str) -> Option<QrMatrix> {
    let bytes = text.as_bytes();
    // Byte mode header = 4 bits mode (0100) + 8 bits length = 12 bits + 4 bits terminator = 2 bytes overhead.
    let spec = VERSIONS
        .iter()
        .find(|v| bytes.len() + 2 <= v.data_codewords)?;

    // 1. Build bit stream: Mode (0100) + 8-bit count + data bytes + terminator + pad bytes
    let mut bits = Vec::with_capacity(spec.data_codewords * 8);
    push_bits(&mut bits, 0b0100, 4);
    push_bits(&mut bits, bytes.len() as u32, 8);
    for &b in bytes {
        push_bits(&mut bits, b as u32, 8);
    }
    let max_bits = spec.data_codewords * 8;
    for _ in 0..4.min(max_bits - bits.len()) {
        bits.push(false);
    }
    while bits.len() % 8 != 0 {
        bits.push(false);
    }
    let mut data = Vec::with_capacity(spec.data_codewords);
    for chunk in bits.chunks_exact(8) {
        let mut byte = 0u8;
        for &bit in chunk {
            byte = (byte << 1) | u8::from(bit);
        }
        data.push(byte);
    }
    let mut pad_toggle = false;
    while data.len() < spec.data_codewords {
        data.push(if pad_toggle { 0x11 } else { 0xEC });
        pad_toggle = !pad_toggle;
    }

    // 2. Compute Reed-Solomon ECC codewords in GF(256) (mod 0x11D)
    let ecc = rs_remainder(&data, spec.ecc_codewords);
    let mut all_codewords = data;
    all_codewords.extend_from_slice(&ecc);

    // 3. Place function patterns on the matrix
    let size = spec.size;
    let mut modules = vec![false; size * size];
    let mut reserved = vec![false; size * size];

    place_finder(&mut modules, &mut reserved, size, 0, 0);
    place_finder(&mut modules, &mut reserved, size, size - 7, 0);
    place_finder(&mut modules, &mut reserved, size, 0, size - 7);
    if let Some(ap) = spec.align_pos {
        place_alignment(&mut modules, &mut reserved, size, ap, ap);
    }

    // Timing patterns
    for i in 8..(size - 8) {
        let dark = i % 2 == 0;
        set_fn(&mut modules, &mut reserved, size, i, 6, dark);
        set_fn(&mut modules, &mut reserved, size, 6, i, dark);
    }
    // Dark module always at (8, 4*version + 9)
    set_fn(&mut modules, &mut reserved, size, 8, 4 * spec.version + 9, true);

    // Reserve format information areas (filled after masking)
    for i in 0..=8 {
        if i != 6 {
            reserved[8 * size + i] = true;
            reserved[i * size + 8] = true;
        }
    }
    for i in 0..8 {
        reserved[8 * size + (size - 1 - i)] = true;
    }
    for i in 0..7 {
        reserved[(size - 1 - i) * size + 8] = true;
    }

    // 4. Zig-zag data placement with Mask 0 ((x + y) % 2 == 0)
    let mut bit_idx = 0usize;
    let total_bits = all_codewords.len() * 8;
    let mut right_col = size as isize - 1;
    let mut upward = true;
    while right_col >= 0 {
        if right_col == 6 {
            right_col -= 1;
        }
        for step in 0..size {
            let y = if upward { size - 1 - step } else { step };
            for dx in 0..2 {
                let x = (right_col - dx) as usize;
                let idx = y * size + x;
                if reserved[idx] {
                    continue;
                }
                let bit = if bit_idx < total_bits {
                    let byte = all_codewords[bit_idx / 8];
                    let shift = 7 - (bit_idx % 8);
                    bit_idx += 1;
                    ((byte >> shift) & 1) != 0
                } else {
                    false
                };
                // Mask pattern 0: invert when (x + y) % 2 == 0
                modules[idx] = bit ^ ((x + y) % 2 == 0);
            }
        }
        upward = !upward;
        right_col -= 2;
    }

    // 5. Write Format Info for ECC-L (01) + Mask 0 (000) -> 15-bit BCH + XOR 0x5412 = 0x77C4
    let fmt: u16 = 0x77C4;
    let get_fmt = |bit: usize| ((fmt >> bit) & 1) != 0;
    // Top-left copy (MSB bit 14 at (0,8) .. bit 0 at (8,0))
    let tl_coords = [
        (0, 8), (1, 8), (2, 8), (3, 8), (4, 8), (5, 8), (7, 8), (8, 8),
        (8, 7), (8, 5), (8, 4), (8, 3), (8, 2), (8, 1), (8, 0),
    ];
    for (i, &(x, y)) in tl_coords.iter().enumerate() {
        modules[y * size + x] = get_fmt(14 - i);
    }
    // Split copy (bottom-left vertical + top-right horizontal)
    for i in 0..7 {
        modules[(size - 1 - i) * size + 8] = get_fmt(14 - i);
    }
    for i in 0..8 {
        modules[8 * size + (size - 8 + i)] = get_fmt(7 - i);
    }

    Some(QrMatrix { size, modules })
}

fn push_bits(out: &mut Vec<bool>, val: u32, count: usize) {
    for i in (0..count).rev() {
        out.push(((val >> i) & 1) != 0);
    }
}

fn set_fn(modules: &mut [bool], reserved: &mut [bool], size: usize, x: usize, y: usize, dark: bool) {
    let idx = y * size + x;
    modules[idx] = dark;
    reserved[idx] = true;
}

fn place_finder(modules: &mut [bool], reserved: &mut [bool], size: usize, ox: usize, oy: usize) {
    for dy in -1isize..=7 {
        for dx in -1isize..=7 {
            let x = ox as isize + dx;
            let y = oy as isize + dy;
            if x < 0 || y < 0 || x >= size as isize || y >= size as isize {
                continue;
            }
            let dark = (0..=6).contains(&dx)
                && (0..=6).contains(&dy)
                && (dx == 0
                    || dx == 6
                    || dy == 0
                    || dy == 6
                    || ((2..=4).contains(&dx) && (2..=4).contains(&dy)));
            set_fn(modules, reserved, size, x as usize, y as usize, dark);
        }
    }
}

fn place_alignment(modules: &mut [bool], reserved: &mut [bool], size: usize, cx: usize, cy: usize) {
    for dy in -2isize..=2 {
        for dx in -2isize..=2 {
            let dark = dx.abs().max(dy.abs()) != 1;
            set_fn(
                modules,
                reserved,
                size,
                (cx as isize + dx) as usize,
                (cy as isize + dy) as usize,
                dark,
            );
        }
    }
}

fn gf_mul(mut a: u8, mut b: u8) -> u8 {
    let mut res = 0u8;
    for _ in 0..8 {
        if (b & 1) != 0 {
            res ^= a;
        }
        let hi = (a & 0x80) != 0;
        a <<= 1;
        if hi {
            a ^= 0x1D; // x^8 + x^4 + x^3 + x^2 + 1 (0x11D)
        }
        b >>= 1;
    }
    res
}

fn rs_generator(degree: usize) -> Vec<u8> {
    let mut poly = vec![1u8];
    let mut root = 1u8;
    for _ in 0..degree {
        let mut next = vec![0u8; poly.len() + 1];
        for (i, &c) in poly.iter().enumerate() {
            next[i] ^= c;
            next[i + 1] ^= gf_mul(c, root);
        }
        poly = next;
        root = gf_mul(root, 2);
    }
    poly
}

fn rs_remainder(data: &[u8], ecc_len: usize) -> Vec<u8> {
    let gen = rs_generator(ecc_len);
    let mut rem = vec![0u8; ecc_len];
    for &byte in data {
        let factor = byte ^ rem[0];
        rem.rotate_left(1);
        rem[ecc_len - 1] = 0;
        for i in 0..ecc_len {
            rem[i] ^= gf_mul(gen[i + 1], factor);
        }
    }
    rem
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encodes_lan_remote_url_with_valid_finder_patterns() {
        let qr = encode_qr("http://192.168.1.42:8765").expect("LAN URL should encode in QR");
        assert_eq!(qr.size, 25); // Version 2 (25x25)
        // Top-left finder corners and center must be dark
        assert!(qr.get(0, 0));
        assert!(qr.get(6, 0));
        assert!(qr.get(0, 6));
        assert!(qr.get(3, 3));
        assert!(!qr.get(1, 1));
        // Dark module at (8, 4*2 + 9 = 17)
        assert!(qr.get(8, 17));
    }

    #[test]
    fn selects_version_automatically_and_rejects_oversized_input() {
        assert_eq!(encode_qr("http://a:8").unwrap().size, 21);
        assert_eq!(
            encode_qr("http://192.168.100.250:8765/shyntax-remote").unwrap().size,
            29
        );
        assert!(encode_qr(&"a".repeat(120)).is_none());
    }
}
