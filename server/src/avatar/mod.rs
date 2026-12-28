//! Server-rendered profile pictures. Only the type and combination index are persisted.
mod draw;
mod scene;

use crate::types::{BOAT_SEEDS, BOAT_TYPE, ProfileAvatar};
use base64::{Engine, engine::general_purpose::STANDARD};

// The order defines which hull, sail, pattern, palette, flag, sky, waves,
// eyes, mouth, themed emblem and trim a saved boat_v1 seed selects.
const RADICES: [u32; 11] = [7, 6, 8, 16, 5, 8, 4, 10, 7, 31, 4];

fn render(mut seed: i64, size: u32) -> Option<Vec<u8>> {
    if !(0..BOAT_SEEDS).contains(&seed) {
        return None;
    }
    let digits = RADICES.map(|count| {
        let digit = seed % i64::from(count);
        seed /= i64::from(count);
        digit as u32
    });
    let mut canvas = draw::Canvas::new(size)?;
    scene::paint(&mut canvas, digits);

    // The sky is opaque, so premultiplied RGBA already holds straight RGBA.
    let mut bytes = Vec::with_capacity(8192);
    let mut encoder = png::Encoder::new(&mut bytes, size, size);
    encoder.set_color(png::ColorType::Rgba);
    encoder.set_filter(png::Filter::NoFilter);
    encoder.set_deflate_compression(png::DeflateCompression::Level(1));
    let mut writer = encoder.write_header().ok()?;
    writer.write_image_data(canvas.pixels.data()).ok()?;
    writer.finish().ok()?;
    Some(bytes)
}

/// Chat clients need a larger image than LNURL discovery allows.
pub async fn preview(seed: i64) -> Option<Vec<u8>> {
    tokio::task::spawn_blocking(move || render(seed, 512))
        .await
        .ok()
        .flatten()
}

/// A picture is optional on registration, profile reads and payment discovery.
pub async fn profile(kind: &str, seed: i64) -> Option<ProfileAvatar> {
    if kind != BOAT_TYPE {
        return None;
    }
    let result = tokio::task::spawn_blocking(move || {
        let png = render(seed, 128)?;
        // Leave ample room for the rest of discovery on clients capped at 64 KiB.
        (png.len() <= 32 * 1024).then(|| ProfileAvatar {
            avatar_type: BOAT_TYPE.to_owned(),
            avatar_seed: seed,
            image_base64: STANDARD.encode(png),
        })
    })
    .await
    .ok()
    .flatten();
    if result.is_none() {
        tracing::warn!("Could not render profile avatar");
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    fn render(seed: i64) -> Option<Vec<u8>> {
        super::render(seed, 128)
    }

    #[test]
    fn each_emblem_draws_a_distinct_boat() {
        let step = RADICES[..9].iter().copied().map(i64::from).product::<i64>();
        let mut boats = std::collections::HashSet::new();
        for emblem in 0..RADICES[9] {
            assert!(boats.insert(render(i64::from(emblem) * step).unwrap()));
        }
    }

    #[test]
    fn boat_indices_are_bounded_and_reproducible() {
        assert_eq!(RADICES.map(i64::from).iter().product::<i64>(), BOAT_SEEDS);
        assert!(render(-1).is_none());
        assert!(render(BOAT_SEEDS).is_none());
        for seed in [
            0,
            1_173_772_800,
            2_306_234_880,
            3_438_696_960,
            BOAT_SEEDS - 1,
        ] {
            let png = render(seed).unwrap();
            assert_eq!(png, render(seed).unwrap());
            assert!(png.len() < 10 * 1024);
            let reader = png::Decoder::new(std::io::Cursor::new(png))
                .read_info()
                .unwrap();
            assert_eq!(reader.info().size(), (128, 128));
        }
    }
}
