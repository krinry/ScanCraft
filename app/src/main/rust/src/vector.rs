//! Rasterization primitives. All pixmaps must contain premultiplied RGBA bytes.
use tiny_skia::{Color, FillRule, GradientStop, LineCap, LineJoin, LinearGradient, Paint,
    Path, PathBuilder, PixmapMut, Point, RadialGradient, Rect, SpreadMode, Stroke,
    StrokeDash, Transform};

#[derive(Clone, Copy)]
pub enum Shape { Rectangle, Ellipse, Line, Arrow }
#[derive(Clone, Copy)]
pub enum Fill { None, Solid(Color), Linear(Color, Color), Radial(Color, Color) }
#[derive(Clone, Copy)]
pub enum Dash { Solid, Dashed, Dotted }

pub struct ShapeStyle {
    pub shape: Shape,
    pub from: (f32, f32),
    pub to: (f32, f32),
    pub width: f32,
    pub border: Color,
    pub fill: Fill,
    pub dash: Dash,
    pub corner_radius: f32,
}

fn stroke(width: f32, dash: Dash) -> Stroke {
    let dash = match dash {
        Dash::Solid => None,
        Dash::Dashed => StrokeDash::new(vec![width * 2.8, width * 1.8], 0.0),
        Dash::Dotted => StrokeDash::new(vec![1.5, width * 1.6], 0.0),
    };
    Stroke { width, line_cap: LineCap::Round, line_join: LineJoin::Round, dash, ..Stroke::default() }
}

/// Draw the bridge's midpoint quadratic spline (or an unsmoothed polyline).
pub fn smooth_stroke(pixmap: &mut PixmapMut<'_>, points: &[f32], width: f32, color: Color, smooth: bool) -> bool {
    if points.len() < 4 || points.len() % 2 != 0 || !width.is_finite() || width <= 0.0
        || points.iter().any(|p| !p.is_finite()) { return false; }
    let mut pb = PathBuilder::new();
    pb.move_to(points[0], points[1]);
    if smooth && points.len() >= 6 {
        for i in 1..points.len() / 2 - 1 {
            let (x, y) = (points[2 * i], points[2 * i + 1]);
            pb.quad_to(x, y, (x + points[2 * i + 2]) * 0.5, (y + points[2 * i + 3]) * 0.5);
        }
        pb.line_to(points[points.len() - 2], points[points.len() - 1]);
    } else {
        for point in points[2..].chunks_exact(2) { pb.line_to(point[0], point[1]); }
    }
    let Some(path) = pb.finish() else { return false };
    let mut paint = Paint::default();
    paint.set_color(color);
    paint.anti_alias = true;
    pixmap.stroke_path(&path, &paint, &stroke(width, Dash::Solid), Transform::identity(), None);
    true
}

fn geometry(style: &ShapeStyle) -> Option<Path> {
    let (x1, y1) = style.from;
    let (x2, y2) = style.to;
    let mut pb = PathBuilder::new();
    match style.shape {
        Shape::Rectangle => {
            let (l, t, r, b) = (x1.min(x2), y1.min(y2), x1.max(x2), y1.max(y2));
            if l == r || t == b { return None; }
            let rad = style.corner_radius.max(0.0).min((r - l) * 0.5).min((b - t) * 0.5);
            // Cubic approximation of quarter circles, matching rounded corners.
            let k = 0.5522848;
            pb.move_to(l + rad, t); pb.line_to(r - rad, t);
            pb.cubic_to(r - rad + rad*k, t, r, t + rad - rad*k, r, t + rad);
            pb.line_to(r, b - rad);
            pb.cubic_to(r, b - rad + rad*k, r - rad + rad*k, b, r - rad, b);
            pb.line_to(l + rad, b);
            pb.cubic_to(l + rad - rad*k, b, l, b - rad + rad*k, l, b - rad);
            pb.line_to(l, t + rad);
            pb.cubic_to(l, t + rad - rad*k, l + rad - rad*k, t, l + rad, t);
            pb.close();
        }
        Shape::Ellipse => {
            return PathBuilder::from_oval(Rect::from_xywh(x1.min(x2), y1.min(y2), (x2-x1).abs(), (y2-y1).abs())?);
        }
        Shape::Line | Shape::Arrow => {
            pb.move_to(x1, y1); pb.line_to(x2, y2);
            if matches!(style.shape, Shape::Arrow) {
                let (dx, dy) = (x2-x1, y2-y1);
                let len = dx.hypot(dy);
                if len > 0.001 {
                    let (ux, uy) = (dx/len, dy/len);
                    let al = 18.0_f32.max(style.width * 3.5);
                    let aw = 10.0_f32.max(style.width * 2.0);
                    pb.move_to(x2, y2); pb.line_to(x2-al*ux-aw*uy, y2-al*uy+aw*ux);
                    pb.move_to(x2, y2); pb.line_to(x2-al*ux+aw*uy, y2-al*uy-aw*ux);
                }
            }
        }
    }
    pb.finish()
}

/// Draw a filled and/or stroked shape, composited over the existing pixels.
pub fn styled_shape(pixmap: &mut PixmapMut<'_>, style: &ShapeStyle) -> bool {
    let (x1, y1) = style.from;
    let (x2, y2) = style.to;
    if [x1, y1, x2, y2, style.width, style.corner_radius].iter().any(|v| !v.is_finite()) { return false; }
    let Some(path) = geometry(style) else { return false };
    let mut fill = Paint::default();
    fill.anti_alias = true;
    let stops = |a, b| vec![GradientStop::new(0.0, a), GradientStop::new(1.0, b)];
    let shader = match style.fill {
        Fill::None => None,
        Fill::Solid(color) => { fill.set_color(color); Some(fill.shader.clone()) },
        Fill::Linear(a, b) => LinearGradient::new(Point::from_xy(x1, y1), Point::from_xy(x2, y2), stops(a, b), SpreadMode::Pad, Transform::identity()),
        Fill::Radial(a, b) => {
            let center = Point::from_xy((x1+x2)*0.5, (y1+y2)*0.5);
            RadialGradient::new(center, center, (x2-x1).abs().max((y2-y1).abs())*0.5, stops(a, b), SpreadMode::Pad, Transform::identity())
        }
    };
    if let Some(shader) = shader {
        fill.shader = shader;
        pixmap.fill_path(&path, &fill, FillRule::Winding, Transform::identity(), None);
    }
    if style.width > 0.0 && style.border.alpha() > 0.0 {
        let mut paint = Paint::default(); paint.set_color(style.border); paint.anti_alias = true;
        pixmap.stroke_path(&path, &paint, &stroke(style.width, style.dash), Transform::identity(), None);
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;
    use tiny_skia::Pixmap;
    fn style(shape: Shape) -> ShapeStyle {
        ShapeStyle { shape, from: (8.0, 8.0), to: (56.0, 56.0), width: 2.0,
            border: Color::from_rgba8(255, 0, 0, 255), fill: Fill::None,
            dash: Dash::Solid, corner_radius: 0.0 }
    }
    #[test]
    fn stroke_and_arrow_modify_pixels() {
        let mut image = Pixmap::new(64, 64).unwrap();
        assert!(smooth_stroke(&mut image.as_mut(), &[2.0, 8.0, 16.0, 16.0, 30.0, 8.0], 3.0, Color::from_rgba8(0, 0, 255, 255), true));
        assert!(image.data().iter().any(|&x| x != 0));
        image.fill(Color::TRANSPARENT);
        assert!(styled_shape(&mut image.as_mut(), &style(Shape::Arrow)));
        assert!(image.data().iter().any(|&x| x != 0));
    }
    #[test]
    fn linear_gradient_and_dashed_border() {
        let mut image = Pixmap::new(64, 64).unwrap();
        let mut s = style(Shape::Rectangle);
        s.fill = Fill::Linear(Color::from_rgba8(255, 0, 0, 255), Color::from_rgba8(0, 0, 255, 255));
        s.dash = Dash::Dashed;
        assert!(styled_shape(&mut image.as_mut(), &s));
        let p = image.pixel(12, 12).unwrap();
        let q = image.pixel(50, 50).unwrap();
        assert!(p.red() > q.red());
        assert!(q.blue() > p.blue());
    }
    #[test]
    fn dashed_line_has_gaps_and_radial_fill_varies() {
        let mut image = Pixmap::new(64, 64).unwrap();
        let mut line = style(Shape::Line);
        line.from = (4.0, 16.0); line.to = (60.0, 16.0);
        line.width = 2.0; line.dash = Dash::Dashed;
        assert!(styled_shape(&mut image.as_mut(), &line));
        let alphas: Vec<_> = (5..59).map(|x| image.pixel(x, 16).unwrap().alpha()).collect();
        assert!(alphas.iter().any(|&a| a == 0));
        assert!(alphas.iter().any(|&a| a > 0));

        image.fill(Color::TRANSPARENT);
        let mut rect = style(Shape::Rectangle);
        rect.width = 0.0;
        rect.fill = Fill::Radial(Color::from_rgba8(255, 0, 0, 255), Color::from_rgba8(0, 0, 255, 255));
        assert!(styled_shape(&mut image.as_mut(), &rect));
        assert!(image.pixel(32, 32).unwrap().red() > image.pixel(10, 10).unwrap().red());
    }
    #[test]
    fn rejects_bad_stroke_inputs() {
        let mut image = Pixmap::new(10, 10).unwrap();
        let color = Color::from_rgba8(255, 255, 255, 255);
        assert!(!smooth_stroke(&mut image.as_mut(), &[1.0, 1.0, 2.0], 1.0, color, false));
        assert!(!smooth_stroke(&mut image.as_mut(), &[1.0, 1.0, f32::NAN, 2.0], 1.0, color, false));
        assert!(!smooth_stroke(&mut image.as_mut(), &[1.0, 1.0, 2.0, 2.0], 0.0, color, false));
    }

}
