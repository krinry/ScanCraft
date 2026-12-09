//! CPU pixel operations for the future Android vector renderer.
//!
//! This crate is not yet connected to the Android build. Pixels are RGBA bytes
//! in premultiplied-alpha order, as supplied by an Android RGBA_8888 bitmap.

pub mod vector;

#[cfg(target_os = "android")]
mod android;

/// Apply the existing bridge's two-pass box blur to a rectangular region.
///
/// The horizontal pass samples outside the region, clamped to the image; the
/// vertical pass is clamped to the region. `stride` is measured in bytes.
/// Returns false for an invalid pixel buffer or geometry.
pub fn smudge_blur(
    pixels: &mut [u8], width: usize, height: usize, stride: usize,
    left: i32, top: i32, right: i32, bottom: i32, radius: i32,
) -> bool {
    let Some(row_bytes) = width.checked_mul(4) else { return false };
    let Some(required) = stride.checked_mul(height) else { return false };
    if width == 0 || height == 0 || width > i32::MAX as usize || height > i32::MAX as usize
        || stride < row_bytes || pixels.len() < required {
        return false;
    }
    let l = left.min(right).clamp(0, width as i32) as usize;
    let r = left.max(right).clamp(0, width as i32) as usize;
    let t = top.min(bottom).clamp(0, height as i32) as usize;
    let b = top.max(bottom).clamp(0, height as i32) as usize;
    let w = r - l;
    let h = b - t;
    if w <= 1 || h <= 1 { return true; }
    let Some(temp_len) = w.checked_mul(h).and_then(|n| n.checked_mul(4)) else { return false };
    let mut temp = Vec::new();
    if temp.try_reserve_exact(temp_len).is_err() { return false; }
    temp.resize(temp_len, 0u8);
    let rad = radius.clamp(2, 40) as i64;
    let count = (rad * 2 + 1) as u32;

    for y in 0..h {
        let mut sum = [0u32; 4];
        for k in -rad..=rad {
            let x = (l as i64 + k).clamp(0, width as i64 - 1) as usize;
            for c in 0..4 { sum[c] += pixels[(t + y) * stride + x * 4 + c] as u32; }
        }
        for x in 0..w {
            for c in 0..4 { temp[(y * w + x) * 4 + c] = (sum[c] / count) as u8; }
            let remove = (l as i64 + x as i64 - rad).clamp(0, width as i64 - 1) as usize;
            let add = (l as i64 + x as i64 + rad + 1).clamp(0, width as i64 - 1) as usize;
            for c in 0..4 {
                sum[c] = sum[c] + pixels[(t + y) * stride + add * 4 + c] as u32
                    - pixels[(t + y) * stride + remove * 4 + c] as u32;
            }
        }
    }
    for x in 0..w {
        let mut sum = [0u32; 4];
        for k in -rad..=rad {
            let y = k.clamp(0, h as i64 - 1) as usize;
            for c in 0..4 { sum[c] += temp[(y * w + x) * 4 + c] as u32; }
        }
        for y in 0..h {
            for c in 0..4 { pixels[(t + y) * stride + (l + x) * 4 + c] = (sum[c] / count) as u8; }
            let remove = (y as i64 - rad).clamp(0, h as i64 - 1) as usize;
            let add = (y as i64 + rad + 1).clamp(0, h as i64 - 1) as usize;
            for c in 0..4 {
                sum[c] = sum[c] + temp[(add * w + x) * 4 + c] as u32
                    - temp[(remove * w + x) * 4 + c] as u32;
            }
        }
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn blur_samples_outside_region_and_preserves_padding() {
        let mut pixels = vec![0; 3 * 20];
        for y in 0..3 {
            pixels[y * 20] = 100;
            for x in 0..3 { pixels[y * 20 + x * 4 + 3] = 255; }
            pixels[y * 20 + 19] = 77;
        }
        assert!(smudge_blur(&mut pixels, 3, 3, 20, 1, 0, 3, 3, 2));
        for y in 0..3 {
            assert_eq!(pixels[y * 20], 100); // outside region
            assert_eq!(pixels[y * 20 + 4], 40);
            assert_eq!(pixels[y * 20 + 8], 20);
            assert_eq!(pixels[y * 20 + 7], 255);
            assert_eq!(pixels[y * 20 + 19], 77);
        }
    }

    #[test]
    fn handles_reversed_clipped_and_empty_regions() {
        let mut a = vec![123; 4 * 4 * 4];
        let mut b = a.clone();
        assert!(smudge_blur(&mut a, 4, 4, 16, 10, 10, -2, -2, 99));
        assert!(smudge_blur(&mut b, 4, 4, 16, 0, 0, 4, 4, 40));
        assert_eq!(a, b);
        assert!(smudge_blur(&mut a, 4, 4, 16, 9, 9, 10, 10, 2));
        assert_eq!(a, b);
    }

    #[test]
    fn rejects_invalid_buffers_without_modification() {
        let mut pixels = vec![1; 15];
        let before = pixels.clone();
        assert!(!smudge_blur(&mut pixels, 2, 2, 8, 0, 0, 2, 2, 2));
        assert_eq!(pixels, before);
        assert!(!smudge_blur(&mut pixels, 2, 1, 7, 0, 0, 2, 1, 2));
    }
}
