//! Emblems share a 28-unit design space centered on the sail.
use super::*;

pub(super) fn draw(c: &mut Canvas, theme: u32, emblem: u32) {
    match theme {
        BITCOIN => bitcoin(c, emblem),
        LIGHTNING => lightning(c, emblem),
        ARK => ark(c, emblem),
        _ => unreachable!(),
    }
}

fn disc(c: &mut Canvas, fill: Ink) {
    c.shape(&oval(0., 0., 12.6, 12.6), fill, 1.85);
}

fn wings(c: &mut Canvas, color: Ink) {
    for d in [-1., 1.] {
        c.shape(
            &at(7. * d, -4.)
                .l(21. * d, -6.)
                .q(20. * d, 0., 16. * d, 0.)
                .q(15. * d, 5., 7. * d, 5.)
                .close(),
            color,
            1.8,
        );
        c.line(&at(16. * d, 0.).l(12. * d, 0.4).end(), INK, 1.6)
    }
}

// Two serifs, a double stem and two counters. No dependence on system fonts.
fn bitcoin_b(c: &mut Canvas, ink: Ink, outline: bool) {
    let b = at(-5.8, -6.6)
        .l(0.8, -6.6)
        .c(7., -6.6, 7., -0.9, 2., -0.5)
        .c(8.6, -0.4, 7.3, 6.6, 1., 6.6)
        .l(-5.8, 6.6)
        .m(-3.4, -6.6)
        .l(-3.4, 6.6)
        .m(-3.4, -0.4)
        .l(1.6, -0.4)
        .end();
    let stems = at(-2.3, -9.6)
        .l(-2.3, -7.)
        .m(1.5, -9.6)
        .l(1.5, -7.)
        .m(-2.3, 7.)
        .l(-2.3, 9.6)
        .m(1.5, 7.)
        .l(1.5, 9.6)
        .end();
    if outline {
        c.line(&b, FOAM, 6.);
        c.line(&stems, FOAM, 5.);
    }
    c.line(&stems, ink, 1.95);
    c.line(&b, ink, 3.1);
}

// Anonymous Satoshi. The question mark takes the place of the head.
fn satoshi(c: &mut Canvas) {
    let question = at(-5., -8.7)
        .c(-4., -14.5, 5.8, -14., 5., -8.6)
        .c(4.5, -5.7, 0., -6.2, 0., -3.9)
        .end();
    let jacket = at(-12., 12.)
        .q(-11.5, 5., -8., 4.)
        .l(-4.5, 2.5)
        .l(4.5, 2.5)
        .l(8., 4.)
        .q(11.5, 5., 12., 12.)
        .close();
    c.line(&question, FOAM, 6.7);
    c.dot(0., 0.7, 3.6, FOAM);
    c.line(&jacket, FOAM, 3.6);
    c.line(&question, INK, 3.6);
    c.dot(0., 0.7, 1.9, INK);
    c.fill(&jacket, INK);
    c.fill(&at(-5., 2.5).l(5., 2.5).l(0., 12.).close(), FOAM);
    c.fill(
        &at(-2., 4.)
            .l(2., 4.)
            .l(1., 6.)
            .l(2., 9.)
            .l(0., 12.)
            .l(-2., 9.)
            .l(-1., 6.)
            .close(),
        ORANGE,
    );
}

fn bitcoin(c: &mut Canvas, style: u32) {
    match style {
        8 => satoshi(c),
        0 | 1 | 3 | 7 => {
            let (color, scale) = match style {
                0 => (INK, 1.16),
                1 => {
                    disc(c, ORANGE);
                    (FOAM, 1.)
                }
                3 => {
                    wings(c, FOAM);
                    disc(c, GOLD);
                    (INK, 0.95)
                }
                _ => {
                    disc(c, INK);
                    (GOLD, 1.)
                }
            };
            c.symbol(0., 0., scale, 14., |c| bitcoin_b(c, color, style == 0));
        }
        2 | 5 => {
            // Racing numbers, in a roundel or sewn straight onto the canvas.
            if style == 5 {
                disc(c, INK);
            }
            let number = at(-9., -4.)
                .c(-8., -9., 1., -9., -0.6, -3.)
                .q(-1., -1., -10., 6.5)
                .l(-2.8, 6.5)
                .m(3., -4.5)
                .l(8., -7.5)
                .l(6., 6.5)
                .end();
            c.symbol(0., 0., if style == 5 { 0.82 } else { 1.2 }, 0., |c| {
                if style == 2 {
                    c.line(&number, FOAM, 7.);
                }
                c.line(&number, if style == 5 { GOLD } else { INK }, 3.75);
            });
        }
        _ => {
            let sats = at(0., -10.)
                .l(0., -6.)
                .m(0., 6.)
                .l(0., 10.)
                .m(-6., -5.3)
                .l(6., -5.3)
                .m(-6., 0.)
                .l(6., 0.)
                .m(-6., 5.3)
                .l(6., 5.3)
                .end();
            if style == 6 {
                disc(c, ORANGE);
                c.line(&sats, FOAM, 3.1);
            } else {
                c.line(&sats, FOAM, 6.4);
                c.line(&sats, INK, 3.3);
            }
        }
    }
}

pub(super) fn bolt(c: &mut Canvas, ink: Ink, edge: Ink, width: f32) {
    let path = at(4.8, -11.6)
        .l(-8.3, 1.8)
        .l(-1.5, 1.8)
        .l(-4.7, 11.6)
        .l(8.3, -1.8)
        .l(1.4, -1.8)
        .close();
    c.fill(&path, ink);
    c.line(&path, edge, width);
}

fn lightning(c: &mut Canvas, style: u32) {
    match style {
        0 => {
            for x in [-6., 6.] {
                c.symbol(x, 0., 0.86, -10., |c| bolt(c, GOLD, INK, 2.35));
            }
        }
        1 | 4 | 7 => {
            let (bg, fg) = match style {
                1 => (VIOLET, FOAM),
                4 => (INK, GOLD),
                _ => (GOLD, INK),
            };
            disc(c, bg);
            c.symbol(0., 0., 0.82, 0., |c| bolt(c, fg, fg, 1.2));
        }
        2 => {
            for (x, y) in [(-13., -6.), (-18., 0.), (-14., 6.)] {
                let speed = at(x, y).l(x + 10., y).end();
                c.line(&speed, INK, 4.);
                c.line(&speed, GOLD, 1.3);
            }
            c.symbol(3., 0., 1.15, 0., |c| bolt(c, GOLD, INK, 2.1));
        }
        3 => {
            wings(c, FOAM);
            c.symbol(0., 0., 1.1, 0., |c| bolt(c, VIOLET, INK, 2.1));
        }
        5 => {
            c.symbol(0., 0., 1.16, 0., |c| bolt(c, GOLD, INK, 2.5));
        }
        _ => {
            c.shape(
                &at(-9., 2.)
                    .c(-17., 2., -16., -7., -9., -7.)
                    .c(-8., -15., 4., -16., 6., -8.)
                    .c(15., -10., 18., 2., 9., 2.)
                    .close(),
                FOAM,
                2.15,
            );
            c.symbol(0., 4., 0.78, 0., |c| bolt(c, GOLD, INK, 2.4));
        }
    }
}

fn ark(c: &mut Canvas, style: u32) {
    match style {
        0 | 7 => {
            // A breaking wave, with the arc of the setting sun behind it.
            let (water, sun) = if style == 0 {
                (TEAL, ORANGE)
            } else {
                (INK, GOLD)
            };
            c.shape(&oval(3., -2., 9., 9.), sun, 1.9);
            c.shape(
                &at(-15., 6.)
                    .c(-5., 4., -9., -11., 6., -5.)
                    .c(-3., -5., -1., 9., 15., 2.)
                    .q(10., 11., -2., 9.)
                    .q(-12., 9., -15., 6.)
                    .close(),
                water,
                2.,
            );
            c.line(&at(-8., 5.).q(-5., 3., -4., 0.).end(), FOAM, 2.);
            if style == 7 {
                c.shine(-9., -7., 4.5, FOAM);
            }
        }
        1 | 3 => {
            // The same sail-and-hull silhouette as the Ark payment option in Noah.
            let (sail, hull) = if style == 1 {
                (0x63e8db, FOAM)
            } else {
                (FOAM, ORANGE)
            };
            c.shape(&at(-1., -12.).l(10., 1.).l(-1., 1.).close(), sail, 2.1);
            c.shape(&at(-4., -7.).l(-4., 1.).l(-10., 1.).close(), INK, 1.6);
            c.shape(
                &at(-13., 3.).l(13., 3.).l(9., 9.).l(-9., 9.).close(),
                hull,
                2.2,
            );
            if style == 1 {
                c.line(
                    &at(-10., 11.).q(-5., 9., 0., 11.).q(6., 13., 10., 11.).end(),
                    TEAL,
                    2.,
                );
            } else {
                c.shape(&oval(-8., -6.5, 3.3, 3.3), GOLD, 1.65);
            }
        }
        2 | 6 => {
            // One root and four leaves, like the round tree in onboarding.
            let (edge, leaf, root) = if style == 2 {
                (FOAM, TEAL, ORANGE)
            } else {
                (INK, FOAM, ORANGE)
            };
            if style == 2 {
                disc(c, INK);
            }
            c.symbol(0., 0., if style == 2 { 0.74 } else { 1. }, 0., |c| {
                let branches = at(0., 7.)
                    .l(0., -1.)
                    .m(-11.4, -7.)
                    .l(-11.4, -1.)
                    .l(11.4, -1.)
                    .l(11.4, -7.)
                    .m(-3.8, -7.)
                    .l(-3.8, -1.)
                    .m(3.8, -7.)
                    .l(3.8, -1.)
                    .end();
                if style == 6 {
                    c.line(&branches, FOAM, 5.);
                }
                c.line(&branches, edge, 2.4);
                for x in [-11.4, -3.8, 3.8, 11.4] {
                    c.dot(x, -7., 3.55, edge);
                    c.dot(x, -7., 1.65, if x == 3.8 { root } else { leaf });
                }
                c.dot(0., 7., 4.8, edge);
                c.dot(0., 7., 2.7, root);
            });
        }
        _ => {
            // A little dragon-prowed longship above Noah's orange wake.
            if style == 5 {
                disc(c, INK);
            }
            let ship = if style == 5 { FOAM } else { INK };
            c.symbol(0., 0., if style == 5 { 0.68 } else { 1. }, 0., |c| {
                let sail = at(-8., -11.)
                    .q(13., -11., 7., -1.)
                    .q(1., -2., -7., 0.)
                    .q(-3., -4., -8., -11.)
                    .close();
                let hull = at(-14., -2.)
                    .c(-12., 4., 10., 5., 10., -5.)
                    .q(15., -6., 15., -2.)
                    .l(12., -2.)
                    .q(12., 8., 2., 7.)
                    .q(-12., 8., -14., -2.)
                    .close();
                let wake = at(-14., 11.).q(-6., 6., 2., 9.).q(9., 12., 15., 7.).end();
                if style == 4 {
                    c.line(&sail, FOAM, 3.);
                    c.line(&hull, FOAM, 3.);
                    c.line(&wake, FOAM, 5.);
                }
                c.fill(&sail, ship);
                c.fill(&hull, ship);
                c.line(&wake, ORANGE, 2.85);
            });
        }
    }
}
