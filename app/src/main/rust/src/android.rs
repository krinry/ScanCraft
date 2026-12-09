//! Android JNI entry points. They are staged for VectorEngine and are not yet
//! wired into the production Android build.
use std::ffi::c_void;
use jni::{JNIEnv, objects::{JClass, JFloatArray, JObject}, sys::{jboolean, jfloat, jint, jobject, JNI_FALSE, JNI_TRUE}};
use tiny_skia::{Color, PixmapMut};
use crate::{smudge_blur, vector::{self, Dash, Fill, Shape, ShapeStyle}};

#[repr(C)]
struct BitmapInfo { width: u32, height: u32, stride: u32, format: i32, flags: u32 }

#[link(name = "jnigraphics")]
extern "C" {
    fn AndroidBitmap_getInfo(env: *mut jni::sys::JNIEnv, bitmap: jobject, info: *mut BitmapInfo) -> i32;
    fn AndroidBitmap_lockPixels(env: *mut jni::sys::JNIEnv, bitmap: jobject, pixels: *mut *mut c_void) -> i32;
    fn AndroidBitmap_unlockPixels(env: *mut jni::sys::JNIEnv, bitmap: jobject) -> i32;
}

// Unlock even on an early return. This guard never outlives the JNI call.
struct PixelLock { env: *mut jni::sys::JNIEnv, bitmap: jobject }
impl Drop for PixelLock {
    fn drop(&mut self) { unsafe { AndroidBitmap_unlockPixels(self.env, self.bitmap); } }
}

fn with_pixels(env: &mut JNIEnv<'_>, bitmap: &JObject<'_>, f: impl FnOnce(&mut [u8], u32, u32, usize) -> bool) -> bool {
    if bitmap.is_null() { return false; }
    let mut info = BitmapInfo { width: 0, height: 0, stride: 0, format: 0, flags: 0 };
    let raw_env = env.get_raw();
    let raw_bitmap = bitmap.as_raw();
    if unsafe { AndroidBitmap_getInfo(raw_env, raw_bitmap, &mut info) } != 0 || info.format != 1 { return false; }
    let Some(row_bytes) = (info.width as usize).checked_mul(4) else { return false };
    let stride = info.stride as usize;
    let Some(len) = stride.checked_mul(info.height as usize) else { return false };
    if info.width == 0 || info.height == 0 || stride < row_bytes || len > isize::MAX as usize { return false; }
    let mut ptr = std::ptr::null_mut();
    if unsafe { AndroidBitmap_lockPixels(raw_env, raw_bitmap, &mut ptr) } != 0 { return false; }
    let _guard = PixelLock { env: raw_env, bitmap: raw_bitmap };
    if ptr.is_null() { return false; }
    // AndroidBitmap_lockPixels guarantees a valid writable buffer through unlock.
    let pixels = unsafe { std::slice::from_raw_parts_mut(ptr.cast::<u8>(), len) };
    f(pixels, info.width, info.height, stride)
}

fn with_pixmap(env: &mut JNIEnv<'_>, bitmap: &JObject<'_>, f: impl FnOnce(&mut PixmapMut<'_>) -> bool) -> bool {
    if bitmap.is_null() { return false; }
    // tiny-skia requires premultiplied alpha. Reject incompatible buffers rather
    // than silently corrupting them. Opaque bitmaps are also safe.
    let premultiplied = env.call_method(bitmap, "isPremultiplied", "()Z", &[]).and_then(|v| v.z());
    let Ok(premultiplied) = premultiplied else { return false };
    let Ok(has_alpha) = env.call_method(bitmap, "hasAlpha", "()Z", &[]).and_then(|v| v.z()) else { return false };
    if !premultiplied && has_alpha { return false; }
    with_pixels(env, bitmap, |pixels, width, height, stride| {
        let row = width as usize * 4;
        if row == stride {
            return PixmapMut::from_bytes(pixels, width, height).map_or(false, |mut p| f(&mut p));
        }
        let Some(len) = row.checked_mul(height as usize) else { return false };
        let mut packed = Vec::new();
        if packed.try_reserve_exact(len).is_err() { return false; }
        packed.resize(len, 0);
        for y in 0..height as usize {
            packed[y*row..(y+1)*row].copy_from_slice(&pixels[y*stride..y*stride+row]);
        }
        let Some(mut pixmap) = PixmapMut::from_bytes(&mut packed, width, height) else { return false };
        if !f(&mut pixmap) { return false; }
        for y in 0..height as usize {
            pixels[y*stride..y*stride+row].copy_from_slice(&packed[y*row..(y+1)*row]);
        }
        true
    })
}
fn result(ok: bool) -> jboolean { if ok { JNI_TRUE } else { JNI_FALSE } }
fn color(r: jint, g: jint, b: jint, a: jint) -> Color {
    Color::from_rgba8(r.clamp(0, 255) as u8, g.clamp(0, 255) as u8, b.clamp(0, 255) as u8, a.clamp(0, 255) as u8)
}

#[no_mangle]
pub extern "system" fn Java_com_krinry_scancraft_cv_VectorEngine_nativeRenderSmoothVectorStroke(
    mut env: JNIEnv, _class: JClass, bitmap: JObject, points: JFloatArray, width: jfloat,
    r: jint, g: jint, b: jint, a: jint, smooth: jboolean,
) -> jboolean {
    if points.is_null() { return JNI_FALSE; }
    let Ok(count) = env.get_array_length(&points) else { return JNI_FALSE };
    if count < 4 || count % 2 != 0 { return JNI_FALSE; }
    let mut pts = Vec::new();
    if pts.try_reserve_exact(count as usize).is_err() { return JNI_FALSE; }
    pts.resize(count as usize, 0.0);
    if env.get_float_array_region(&points, 0, &mut pts).is_err() { return JNI_FALSE; }
    result(with_pixmap(&mut env, &bitmap, |pixmap| vector::smooth_stroke(pixmap, &pts, width, color(r,g,b,a), smooth != 0)))
}

#[no_mangle]
pub extern "system" fn Java_com_krinry_scancraft_cv_VectorEngine_nativeRenderStyledShape(
    mut env: JNIEnv, _class: JClass, bitmap: JObject, shape: jint,
    x1: jfloat, y1: jfloat, x2: jfloat, y2: jfloat, width: jfloat,
    sr: jint, sg: jint, sb: jint, sa: jint, fill: jint,
    r1: jint, g1: jint, b1: jint, a1: jint, r2: jint, g2: jint, b2: jint, a2: jint,
    dash: jint, corner: jfloat,
) -> jboolean {
    let shape = match shape { 0 | 1 | 5 => Shape::Rectangle, 2 => Shape::Ellipse, 3 => Shape::Line, 4 => Shape::Arrow, _ => return JNI_FALSE };
    let (c1, c2) = (color(r1,g1,b1,a1), color(r2,g2,b2,a2));
    let fill = match fill { 0 => Fill::None, 1 => Fill::Solid(c1), 2 => Fill::Linear(c1,c2), 3 => Fill::Radial(c1,c2), _ => return JNI_FALSE };
    let dash = match dash { 0 => Dash::Solid, 1 => Dash::Dashed, 2 => Dash::Dotted, _ => return JNI_FALSE };
    let style = ShapeStyle { shape, from: (x1,y1), to: (x2,y2), width, border: color(sr,sg,sb,sa), fill, dash, corner_radius: corner };
    result(with_pixmap(&mut env, &bitmap, |pixmap| vector::styled_shape(pixmap, &style)))
}

#[no_mangle]
pub extern "system" fn Java_com_krinry_scancraft_cv_VectorEngine_nativeApplySmudgeBlur(
    mut env: JNIEnv, _class: JClass, bitmap: JObject, left: jint, top: jint, right: jint, bottom: jint, radius: jint,
) -> jboolean {
    result(with_pixels(&mut env, &bitmap, |pixels, width, height, stride| {
        smudge_blur(pixels, width as usize, height as usize, stride, left, top, right, bottom, radius)
    }))
}
