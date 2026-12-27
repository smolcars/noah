use super::draw::*;

mod face;
mod rig;
mod symbols;

const BITCOIN: u32 = 1;
const LIGHTNING: u32 = 2;
const ARK: u32 = 3;
const VIKING: u32 = 6;
const ORANGE: Ink = 0xfc821a;
const GOLD: Ink = 0xffce45;
const VIOLET: Ink = 0x6351c4;
const TEAL: Ink = 0x008f9f;

#[derive(Clone, Copy)]
struct Palette {
    theme: u32,
    sky: Ink,
    water: Ink,
    hull: Ink,
    sail: Ink,
    accent: Ink,
}

// Cool water separates the warm timber from the sky. Pale hulls keep the face legible.
const PALETTES: [[Ink; 5]; 16] = [
    // Sky       sea       hull      canvas    pennant
    [0x91dfed, 0x1682ac, 0xff942e, 0xff702a, 0xffcf46],
    [0xffc2b7, 0x5253a1, 0xffcf59, 0xeb5052, 0x79e4ce],
    [0xffdc81, 0x298895, 0x79dabc, 0x079695, 0xff7135],
    [0xb5adef, 0x5350ae, 0xffafb5, 0xa04ecc, 0xffce48],
    [0xb2e3fc, 0x3e70bc, 0xff835f, 0x3d69d9, 0xff6e45],
    [0x8bd9bf, 0x207a8d, 0xf8e0b7, 0xe54648, 0xffb634],
    [0xffae7e, 0x58478f, 0xffba46, 0x50419d, 0xff5992],
    [0x87bdf2, 0x176fa0, 0xa9e66a, 0x2e975d, 0xffbd26],
    [0xf9adc5, 0x8e4e94, 0xfda179, 0xe14179, 0x643b99],
    [0x9be4dc, 0x15829f, 0xffdb63, 0x393654, 0xff8238],
    [0xb6b9fc, 0x38559a, 0x9adeff, 0x3155b0, 0xff643a],
    [0xffdf9e, 0x418eab, 0xff856e, 0xff8b23, 0x26b9b1],
    [0xb4e3f6, 0x4162a4, 0xc5a0fd, 0x864ed1, 0xff6893],
    [0xcce89c, 0x318478, 0xffc77c, 0x008379, 0xff6f3c],
    [0x98c7ff, 0x3864b6, 0xf4d6aa, 0xbe4535, 0xffc14a],
    [0xf9d1e2, 0x624cab, 0x7ee1d3, 0x7e54cd, 0xff9651],
];

pub(super) fn paint(c: &mut Canvas, digits: [u32; 11]) {
    let [
        hull,
        sail,
        pattern,
        palette,
        flag,
        sky,
        waves,
        eyes,
        mouth,
        emblem,
        trim,
    ] = digits;
    // Each emblem belongs to one theme. Give each design one slot in the draw.
    let (theme, emblem) = match emblem {
        0..=5 => (0, emblem),
        6..=14 => (BITCOIN, emblem - 6),
        15..=22 => (LIGHTNING, emblem - 15),
        23..=30 => (ARK, emblem - 23),
        _ => unreachable!(),
    };
    let [sky_color, water, body, cloth, accent] = PALETTES[palette as usize];
    let mut p = Palette {
        theme,
        sky: mix(sky_color, 0xc1d1d2, 21),
        water: mix(water, 0x0d3351, 28),
        hull: mix(body, 0xc69867, 15),
        sail: mix(cloth, 0x203955, 13),
        accent,
    };
    match theme {
        BITCOIN => {
            p.accent = ORANGE;
            p.sail = [0xf17424, 0xe9542b, 0xee9925, 0x293d55][palette as usize % 4];
            p.hull = mix(p.hull, 0xff9b28, 34);
        }
        LIGHTNING => {
            p.accent = GOLD;
            p.sail = [0x7756c3, 0x454195, 0x3754ac, 0x8145b3][palette as usize % 4];
            p.sky = mix(p.sky, 0x8f8bde, 39);
            p.water = mix(p.water, 0x3c3384, 54);
        }
        ARK => {
            p.accent = 0x40cdbe;
            p.sail = [0x087d83, 0x1c558a, 0x11988a, 0x173f62][palette as usize % 4];
            p.water = mix(p.water, 0x027794, 40);
        }
        _ => {}
    }
    weather(c, p, sky, hull == VIKING);
    rig::draw(c, p, sail, pattern, flag, emblem);
    ship(c, p, hull, trim);
    face::draw(c, eyes, mouth, theme);
    sea(c, p, waves);
}

fn cloud(c: &mut Canvas, x: f32, y: f32, s: f32) {
    c.fill(
        &at(x - 17. * s, y)
            .q(x - 16. * s, y - 8. * s, x - 8. * s, y - 7. * s)
            .c(
                x - 5. * s,
                y - 20. * s,
                x + 10. * s,
                y - 16. * s,
                x + 10. * s,
                y - 6. * s,
            )
            .q(x + 18. * s, y - 6. * s, x + 19. * s, y)
            .close(),
        FOAM,
    )
}

fn bird(c: &mut Canvas, x: f32, y: f32, s: f32) {
    c.line(
        &at(x - s, y - 0.35 * s)
            .q(x - 0.3 * s, y - 0.4 * s, x, y + 0.2 * s)
            .q(x + 0.3 * s, y - 0.6 * s, x + s, y - 0.7 * s)
            .end(),
        INK,
        1.85,
    );
}

fn moon(c: &mut Canvas, x: f32, y: f32, r: f32, ink: Ink) {
    c.fill(
        &at(x + r * 0.12, y - r)
            .c(
                x - r * 1.55,
                y - r * 0.91,
                x - r * 1.15,
                y + r * 1.6,
                x + r * 0.32,
                y + r * 0.9,
            )
            .q(x + r * 0.86, y + r * 0.65, x + r, y + 0.09 * r)
            .c(
                x + 0.18 * r,
                y + 0.62 * r,
                x - 0.51 * r,
                y - 0.3 * r,
                x + 0.12 * r,
                y - r,
            )
            .close(),
        ink,
    );
}

fn weather(c: &mut Canvas, p: Palette, kind: u32, tall_prow: bool) {
    let lift = if tall_prow { 7. } else { 0. };
    let sky = match kind {
        3 => mix(p.sky, 0xff9976, 70),
        4 => mix(p.sail, 0x495082, 86),
        5 => mix(p.sky, 0x5393bd, 56),
        7 => mix(p.sail, 0x4a4a87, 71),
        _ => p.sky,
    };
    let sky = if p.theme == LIGHTNING && matches!(kind, 1 | 5) {
        mix(sky, 0x50419d, 54)
    } else {
        sky
    };
    c.background(sky);
    match kind {
        0 => {
            c.dot(21., 40., 11., 0xffde66);
            c.dot(21., 40., 8., FOAM);
            cloud(c, 12., 51., 0.72);
            bird(c, 100., 26. - lift, 5.2);
        }
        1 if p.theme == LIGHTNING => {
            cloud(c, 16., 33., 0.81);
            cloud(c, 113., 25., 0.9);
        }
        1 => {
            cloud(c, 19., 43., 0.84);
            cloud(c, 116., 52., 1.12);
            bird(c, 20., 26., 4.5);
            bird(c, 13., 31., 3.);
        }
        2 => {
            for (x, y, r) in [
                (21., 41., 9.),
                (109., 38., 7.),
                (98., 24., 4.),
                (32., 15., 4.),
                (8., 55., 3.),
            ] {
                c.shine(x, y, r, FOAM)
            }
            for (x, y) in [(13., 33.), (30., 46.), (115., 29.), (25., 25.)] {
                c.dot(x, y, 1.55, FOAM)
            }
        }
        3 => {
            c.dot(98., 43., 21., 0xffdf86);
            c.line(&at(82., 40.).l(128., 40.).end(), sky, 2.);
            c.line(&at(82., 47.).l(128., 47.).end(), sky, 3.);
            cloud(c, 11., 47., 1.05);
            cloud(c, 23., 52., 0.52);
            bird(c, 21., 30., 4.1);
        }
        4 => {
            moon(c, 22., 38., 10.8, 0xffe983);
            for (x, y, r) in [
                (11., 53., 3.),
                (28., 23., 4.),
                (41., 13., 2.8),
                (102., 31., 6.),
                (114., 42., 3.5),
                (112., 20., 2.5),
                (90., 13., 3.),
            ] {
                c.shine(x, y, r, FOAM)
            }
        }
        5 => {
            cloud(c, 18., 34., 0.8);
            cloud(c, 114., 32., 0.9);
            for (x, y) in [
                (12., 41.),
                (21., 39.),
                (97., 35.),
                (105., 34.),
                (121., 39.),
                (8., 55.),
                (121., 58.),
            ] {
                c.line(&at(x, y).l(x - 2., y + 5.).end(), FOAM, 2.3);
            }
        }
        6 => {
            // The wake in Noah's mark, repeated high in the sky as a gust.
            let wind = at(-3., 43.)
                .c(8., 43., 27., 29., 28., 38.)
                .q(29., 43., 23., 42.)
                .end();
            c.line(&wind, FOAM, 2.6);
            c.line(&at(5., 48.).l(17., 45.).end(), FOAM, 2.4);
            cloud(c, 108., 38., 0.7);
            bird(c, 98., 24. - lift, 4.);
        }
        _ => {
            c.fill(
                &at(-1., 40.)
                    .c(48., -5., 78., 60., 132., 22.)
                    .l(130., 68.)
                    .l(-1., 64.)
                    .close(),
                mix(sky, p.sky, 44),
            );
            c.fill(
                &at(-1., 51.)
                    .c(40., 18., 74., 72., 132., 34.)
                    .l(130., 80.)
                    .l(-1., 80.)
                    .close(),
                mix(sky, p.sky, 74),
            );
            for (x, y, r) in [
                (20., 32., 6.),
                (37., 14., 4.),
                (95., 24., 5.),
                (111., 37., 4.),
                (12., 46., 4.),
            ] {
                c.shine(x, y, r, 0xffe89b)
            }
        }
    }
    if p.theme == LIGHTNING && matches!(kind, 1 | 5) {
        c.symbol(18., 34. - lift, 0.66, 0., |c| {
            symbols::bolt(c, GOLD, INK, 1.8)
        });
        c.symbol(106., 27. - lift, 0.57, 0., |c| {
            symbols::bolt(c, GOLD, INK, 1.8)
        });
    }
    c.fill(
        &at(-2., 90.)
            .q(17., 80., 32., 88.)
            .l(85., 89.)
            .q(108., 78., 130., 85.)
            .l(130., 130.)
            .l(-2., 130.)
            .close(),
        mix(p.water, FOAM, 35),
    );
}

// Each hull shares a flat space for the face but has a different sheer and prow.
fn ship(c: &mut Canvas, p: Palette, hull: u32, trim: u32) {
    let body = match hull {
        0 => at(12., 51.)
            .q(26., 66., 57., 65.)
            .c(84., 65., 101., 65., 100., 44.)
            .l(99., 35.)
            .l(106., 39.)
            .q(116., 38., 119., 47.)
            .l(112., 50.)
            .l(107., 47.)
            .c(111., 62., 125., 88., 85., 109.)
            .l(50., 111.)
            .q(10., 100., 12., 51.)
            .close(),
        1 => at(23., 53.)
            .q(16., 57., 27., 61.)
            .q(62., 71., 101., 60.)
            .q(110., 55., 103., 51.)
            .c(93., 51., 99., 38., 109., 43.)
            .c(125., 53., 110., 102., 85., 109.)
            .l(44., 110.)
            .c(16., 100., -2., 45., 19., 44.)
            .c(28., 43., 31., 53., 23., 53.)
            .close(),
        2 => at(9., 57.)
            .l(45., 65.)
            .l(83., 65.)
            .l(119., 53.)
            .l(102., 95.)
            .l(85., 109.)
            .l(43., 109.)
            .l(26., 95.)
            .close(),
        3 => at(15., 63.)
            .q(23., 66., 67., 65.)
            .q(94., 65., 97., 52.)
            .c(100., 33., 114., 34., 118., 45.)
            .l(124., 49.)
            .q(121., 53., 114., 53.)
            .q(110., 54., 113., 65.)
            .q(117., 101., 80., 110.)
            .l(46., 110.)
            .c(21., 104., 15., 76., 15., 63.)
            .close(),
        4 => at(13., 56.)
            .q(12., 51., 17., 52.)
            .l(32., 62.)
            .q(35., 65., 43., 65.)
            .l(84., 65.)
            .q(91., 65., 95., 61.)
            .l(110., 51.)
            .q(118., 46., 116., 56.)
            .l(110., 84.)
            .q(107., 107., 83., 109.)
            .l(45., 110.)
            .q(16., 108., 13., 56.)
            .close(),
        VIKING => at(23., 52.)
            .c(32., 39., 10., 34., 9., 49.)
            .c(7., 75., 21., 103., 47., 110.)
            .l(81., 110.)
            .c(107., 103., 119., 76., 111., 47.)
            .l(119., 50.)
            .l(123., 42.)
            .l(113., 35.)
            .q(106., 32., 99., 38.)
            .c(103., 55., 97., 65., 65., 65.)
            .q(26., 65., 18., 52.)
            .q(15., 45., 23., 52.)
            .close(),
        _ => at(11., 49.)
            .q(16., 44., 22., 53.)
            .q(28., 67., 45., 66.)
            .l(77., 65.)
            .c(103., 66., 88., 48., 106., 46.)
            .l(117., 43.)
            .q(108., 52., 113., 65.)
            .q(119., 98., 77., 111.)
            .l(46., 110.)
            .c(12., 102., 20., 68., 11., 49.)
            .close(),
    };
    let shadow = mix(p.hull, 0x8e2839, 30);
    c.fill(&body, p.hull);
    c.inside(&body, |c| {
        c.fill(
            &at(4., 56.)
                .c(29., 110., 88., 116., 111., 64.)
                .l(129., 126.)
                .l(5., 126.)
                .close(),
            shadow,
        );
        let rail = at(8., 54.)
            .q(29., 71., 64., 68.)
            .q(100., 68., 119., 51.)
            .end();
        match trim {
            0 => c.line(&rail, mix(p.hull, FOAM, 64), 3.),
            1 => {
                c.line(&rail, INK, 5.5);
                c.line(&rail, FOAM, 2.4);
            }
            2 if hull == VIKING => {
                for x in [34., 41., 87., 94.] {
                    c.dot(x, 70., 2., INK);
                }
            }
            2 => {
                for x in [28., 35., 93., 100.] {
                    c.dot(x, if x == 28. || x == 100. { 69.5 } else { 71. }, 2.0, INK);
                }
            }
            _ => {
                c.line(&rail, shadow, 4.);
                for i in 0..8 {
                    let x = 36. + i as f32 * 8.;
                    c.line(&at(x, 65.).l(x - 2., 69.).end(), FOAM, 2.75);
                }
            }
        }
        // A sliver of reflected light along the left edge.
        c.line(
            &at(20., 68.).q(21., 76., 26., 82.).end(),
            mix(p.hull, FOAM, 65),
            2.8,
        );
    });
    c.line(&body, INK, 3.35);
    match hull {
        0 => {
            c.dot(106., 42.7, 1.65, INK);
            c.line(&at(105., 54.).q(105., 59., 102., 62.).end(), INK, 2.);
        }
        1 => {
            c.dot(17., 50., 1.9, INK);
            c.dot(106., 47., 1.8, INK);
        }
        2 => {
            c.line(&at(11., 58.).l(30., 76.).l(35., 65.).end(), INK, 2.3);
            c.line(&at(117., 55.).l(98., 76.).l(93., 63.).end(), INK, 2.3);
        }
        3 => {
            c.dot(109., 45., 2.25, INK);
            c.line(&at(116., 48.).l(122., 49.).end(), INK, 1.7);
        }
        4 => {
            for x in [18., 110.] {
                c.shape(&oval(x, 73., 6., 7.), FOAM, 2.5);
                c.dot(x, 73., 2.9, INK);
            }
        }
        VIKING => {
            // Carved dragon prow and a pair of quartered shields.
            c.shape(
                &at(100., 40.)
                    .q(94., 33., 96., 25.)
                    .q(100., 32., 109., 34.)
                    .close(),
                GOLD,
                2.5,
            );
            c.dot(108., 40., 2., INK);
            c.line(&at(117., 44.).l(121., 45.).end(), INK, 1.8);
            for x in [20., 108.] {
                c.symbol(x, 76., 1., 12., |c| {
                    c.shape(&oval(0., 0., 10., 10.), FOAM, 2.8);
                    for d in [-1., 1.] {
                        c.fill(
                            &at(0., 0.)
                                .l(9. * d, 0.)
                                .c(9. * d, 5. * d, 5. * d, 9. * d, 0., 9. * d)
                                .close(),
                            0xd94437,
                        );
                    }
                    c.shape(&oval(0., 0., 3.3, 3.3), GOLD, 1.8);
                });
            }
        }
        _ => {
            c.line(&at(99., 63.).q(100., 55., 106., 54.).end(), INK, 2.75);
            c.dot(19., 56., 1.9, INK);
        }
    }
}

fn sea(c: &mut Canvas, p: Palette, kind: u32) {
    let front = match kind {
        0 => at(-4., 100.)
            .c(22., 115., 39., 94., 66., 103.)
            .q(97., 115., 132., 94.),
        1 => at(-4., 101.)
            .q(13., 89., 32., 102.)
            .q(49., 113., 64., 102.)
            .q(80., 113., 96., 102.)
            .q(112., 90., 132., 99.),
        2 => at(-4., 101.)
            .q(11., 106., 26., 98.)
            .c(48., 123., 79., 83., 107., 104.)
            .q(119., 110., 132., 104.),
        _ => at(-4., 94.)
            .c(21., 92., 19., 107., 39., 105.)
            .c(56., 102., 59., 110., 74., 105.)
            .q(95., 96., 107., 102.)
            .q(120., 105., 132., 91.),
    }
    .l(132., 134.)
    .l(-4., 134.)
    .close();
    c.fill(&front, p.water);
    c.line(&front, FOAM, 4.5);
    let wake = match kind {
        _ if p.theme == LIGHTNING => at(24., 119.)
            .l(68., 111.)
            .l(62., 116.)
            .l(105., 112.)
            .l(54., 123.)
            .l(59., 117.),
        // The curled orange wake from Noah's app icon.
        _ if p.theme == ARK => at(20., 120.)
            .c(37., 109., 58., 106., 77., 113.)
            .c(60., 116., 82., 124., 107., 115.)
            .c(72., 136., 62., 107., 20., 120.),
        0 => at(25., 115.)
            .c(52., 93., 67., 129., 101., 112.)
            .q(84., 126., 61., 117.)
            .q(40., 108., 25., 115.),
        1 => at(30., 112.)
            .q(46., 124., 64., 112.)
            .q(82., 123., 99., 112.)
            .q(86., 130., 64., 119.)
            .q(45., 130., 30., 112.),
        2 => at(33., 118.)
            .c(56., 120., 67., 102., 90., 110.)
            .q(80., 110., 74., 116.)
            .q(59., 125., 33., 118.),
        _ => at(25., 114.)
            .c(46., 106., 53., 122., 83., 111.)
            .c(75., 123., 45., 114., 49., 121.)
            .q(38., 113., 25., 114.),
    };
    let ink = match p.theme {
        LIGHTNING => GOLD,
        ARK => ORANGE,
        _ => mix(p.water, FOAM, 54),
    };
    c.fill(&wake.close(), ink);
    if p.theme == BITCOIN {
        for (x, y) in [(27., 108.), (94., 117.)] {
            c.shine(x, y, 4.8, GOLD);
        }
    }
    c.dot(22., 100., 2.1, FOAM);
    c.dot(109., 97., 2.4, FOAM);
    c.dot(114., 92., 1.45, FOAM);
}
