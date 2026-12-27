//! Embeds a generated Black Ice Blue "S" Windows .ico icon directly into shyntax-rs.exe
//! when building for Windows targets, so Windows Explorer & Taskbar display the brand icon.

fn main() {
    println!("cargo:rerun-if-changed=build.rs");

    #[cfg(target_os = "windows")]
    embed_windows_icon();
}

#[cfg(target_os = "windows")]
fn embed_windows_icon() {
    use std::env;
    use std::fs;
    use std::path::PathBuf;

    let out_dir = PathBuf::from(env::var("OUT_DIR").expect("OUT_DIR must be set"));
    let ico_path = out_dir.join("shyntax_audio.ico");
    let ico_bytes = build_ico_bmp_32x32();
    fs::write(&ico_path, ico_bytes).expect("failed to write generated .ico");

    let mut res = winresource::WindowsResource::new();
    res.set_icon(ico_path.to_str().expect("valid utf8 ico path"));
    res.set("ProductName", "SHYNTAX AUDIO");
    res.set("FileDescription", "SHYNTAX AUDIO — Pure-Rust Audiophile Desktop Player");
    if let Err(err) = res.compile() {
        println!("cargo:warning=winresource icon embedding skipped: {err}");
    }
}

/// Build a valid 32x32 32-bit BGRA Windows `.ico` file in pure Rust (zero external crates).
#[cfg(target_os = "windows")]
fn build_ico_bmp_32x32() -> Vec<u8> {
    const W: u32 = 32;
    const H: u32 = 32;
    let dib_header_size = 40u32;
    let xor_size = W * H * 4;
    let and_row_bytes = ((W + 31) / 32) * 4;
    let and_size = and_row_bytes * H;
    let image_size = dib_header_size + xor_size + and_size;

    let mut out = Vec::with_capacity(22 + image_size as usize);
    // ICONDIR (6 bytes)
    out.extend_from_slice(&0u16.to_le_bytes()); // reserved
    out.extend_from_slice(&1u16.to_le_bytes()); // type = ICO
    out.extend_from_slice(&1u16.to_le_bytes()); // count = 1

    // ICONDIRENTRY (16 bytes)
    out.push(W as u8);
    out.push(H as u8);
    out.push(0); // color palette
    out.push(0); // reserved
    out.extend_from_slice(&1u16.to_le_bytes()); // planes
    out.extend_from_slice(&32u16.to_le_bytes()); // bpp
    out.extend_from_slice(&image_size.to_le_bytes());
    out.extend_from_slice(&22u32.to_le_bytes()); // offset to DIB

    // BITMAPINFOHEADER (40 bytes) — height is 2*H for XOR + AND masks
    out.extend_from_slice(&dib_header_size.to_le_bytes());
    out.extend_from_slice(&(W as i32).to_le_bytes());
    out.extend_from_slice(&((H * 2) as i32).to_le_bytes());
    out.extend_from_slice(&1u16.to_le_bytes());
    out.extend_from_slice(&32u16.to_le_bytes());
    out.extend_from_slice(&0u32.to_le_bytes()); // BI_RGB
    out.extend_from_slice(&(xor_size + and_size).to_le_bytes());
    out.extend_from_slice(&0i32.to_le_bytes());
    out.extend_from_slice(&0i32.to_le_bytes());
    out.extend_from_slice(&0u32.to_le_bytes());
    out.extend_from_slice(&0u32.to_le_bytes());

    // Pixel data bottom-to-top in BGRA order
    let s = W as f32;
    let r_corner = s * 0.25;
    for y_rev in (0..H).rev() {
        for x in 0..W {
            let fx = x as f32 + 0.5;
            let fy = y_rev as f32 + 0.5;
            let dx = (fx - s * 0.5).abs() - (s * 0.5 - r_corner);
            let dy = (fy - s * 0.5).abs() - (s * 0.5 - r_corner);
            let outside = (dx.max(0.0).hypot(dy.max(0.0))) - r_corner;
            if outside > 0.5 {
                out.extend_from_slice(&[0, 0, 0, 0]);
                continue;
            }
            let border = outside > -2.2;
            let nx = fx / s;
            let ny = fy / s;
            let in_s = (ny >= 0.20 && ny <= 0.33 && nx >= 0.24 && nx <= 0.78)
                || (ny >= 0.44 && ny <= 0.56 && nx >= 0.24 && nx <= 0.76)
                || (ny >= 0.67 && ny <= 0.80 && nx >= 0.22 && nx <= 0.76)
                || (nx >= 0.24 && nx <= 0.38 && ny >= 0.20 && ny <= 0.56)
                || (nx >= 0.62 && nx <= 0.76 && ny >= 0.44 && ny <= 0.80);

            let (r, g, b, a) = if in_s {
                (0xB8, 0xF2, 0xFF, 0xFF)
            } else if border {
                (0x62, 0xD9, 0xFF, 0xFF)
            } else {
                (0x0C, 0x22, 0x3A, 0xFF)
            };
            out.extend_from_slice(&[b, g, r, a]);
        }
    }

    // AND mask (all 0 since alpha channel controls transparency)
    out.resize(out.len() + and_size as usize, 0);
    out
}
