use tiny_skia::{
    Color, FillRule, LineCap, LineJoin, Mask, Paint, Path, PathBuilder, Pixmap, Rect, Stroke,
    Transform,
};

pub type Ink = u32;
pub const INK: Ink = 0x17263a;
pub const FOAM: Ink = 0xfff7e8;

fn color(rgb: Ink) -> Color {
    Color::from_rgba8((rgb >> 16) as u8, (rgb >> 8) as u8, rgb as u8, 255)
}

pub fn mix(a: Ink, b: Ink, weight: u32) -> Ink {
    let channel = |n: u32| (((a >> n) & 255) * (100 - weight) + ((b >> n) & 255) * weight) / 100;
    channel(16) << 16 | channel(8) << 8 | channel(0)
}

// Paths use the same 128-unit view box at both output resolutions.
pub struct Pen(PathBuilder);
pub fn at(x: f32, y: f32) -> Pen {
    let mut path = PathBuilder::new();
    path.move_to(x, y);
    Pen(path)
}

impl Pen {
    pub fn m(mut self, x: f32, y: f32) -> Self {
        self.0.move_to(x, y);
        self
    }
    pub fn l(mut self, x: f32, y: f32) -> Self {
        self.0.line_to(x, y);
        self
    }
    pub fn q(mut self, x: f32, y: f32, a: f32, b: f32) -> Self {
        self.0.quad_to(x, y, a, b);
        self
    }
    pub fn c(mut self, x: f32, y: f32, a: f32, b: f32, u: f32, v: f32) -> Self {
        self.0.cubic_to(x, y, a, b, u, v);
        self
    }
    pub fn end(self) -> Path {
        self.0.finish().expect("drawn path")
    }
    pub fn close(mut self) -> Path {
        self.0.close();
        self.end()
    }
}

pub fn oval(x: f32, y: f32, rx: f32, ry: f32) -> Path {
    PathBuilder::from_oval(Rect::from_xywh(x - rx, y - ry, 2. * rx, 2. * ry).unwrap()).unwrap()
}

fn paint(rgb: Ink) -> Paint<'static> {
    let mut p = Paint::default();
    p.set_color(color(rgb));
    p
}

pub struct Canvas {
    pub pixels: Pixmap,
    scale: Transform,
    clip: Option<Mask>,
}

impl Canvas {
    pub fn new(size: u32) -> Option<Self> {
        let s = size as f32 / 128.;
        Some(Self {
            pixels: Pixmap::new(size, size)?,
            scale: Transform::from_scale(s, s),
            clip: None,
        })
    }
    // Draw a small symbol in its own coordinates, independent of the sail shape.
    pub fn symbol(&mut self, x: f32, y: f32, size: f32, angle: f32, f: impl FnOnce(&mut Self)) {
        let old = self.scale;
        self.scale = old
            .pre_translate(x, y)
            .pre_scale(size, size)
            .pre_rotate(angle);
        f(self);
        self.scale = old;
    }
    pub fn background(&mut self, rgb: Ink) {
        self.pixels.fill(color(rgb))
    }
    pub fn inside(&mut self, path: &Path, f: impl FnOnce(&mut Self)) {
        let mut mask = Mask::new(self.pixels.width(), self.pixels.height()).unwrap();
        mask.fill_path(path, FillRule::Winding, true, self.scale);
        self.clip = Some(mask);
        f(self);
        self.clip = None;
    }
    pub fn fill(&mut self, path: &Path, rgb: Ink) {
        self.pixels.fill_path(
            path,
            &paint(rgb),
            FillRule::Winding,
            self.scale,
            self.clip.as_ref(),
        );
    }
    pub fn line(&mut self, path: &Path, rgb: Ink, width: f32) {
        let style = Stroke {
            width,
            line_cap: LineCap::Round,
            line_join: LineJoin::Round,
            ..Stroke::default()
        };
        self.pixels
            .stroke_path(path, &paint(rgb), &style, self.scale, self.clip.as_ref());
    }
    pub fn shape(&mut self, path: &Path, rgb: Ink, width: f32) {
        self.fill(path, rgb);
        self.line(path, INK, width);
    }
    pub fn dot(&mut self, x: f32, y: f32, r: f32, rgb: Ink) {
        self.fill(&oval(x, y, r, r), rgb)
    }
    pub fn shine(&mut self, x: f32, y: f32, r: f32, rgb: Ink) {
        self.fill(
            &at(x, y - r)
                .q(x, y, x + r * 0.8, y)
                .q(x, y, x, y + r)
                .q(x, y, x - r * 0.8, y)
                .q(x, y, x, y - r)
                .close(),
            rgb,
        );
    }
}
