use super::*;

fn eye(c: &mut Canvas, x: f32, y: f32) {
    c.fill(&oval(x, y, 4.6, 5.65), INK);
    c.dot(x - 1.15, y - 1.9, 1.35, FOAM);
}

fn grin(c: &mut Canvas, wide: bool) {
    let (left, right, depth, tongue_y, tip) = if wide {
        (56., 72., 99., 92.5, 97.5)
    } else {
        (56.5, 71.5, 97.5, 91.5, 96.)
    };
    c.shape(
        &at(left, 86.)
            .q(64., 87., right, 86.)
            .c(right - 1., depth, left + 1., depth, left, 86.)
            .close(),
        INK,
        1.8,
    );
    c.fill(
        &at(59.5, tongue_y)
            .q(64., tongue_y - 3.5, 68.5, tongue_y)
            .q(64., tip, 59.5, tongue_y)
            .close(),
        0xff8387,
    );
}

pub(super) fn draw(c: &mut Canvas, eyes: u32, mouth: u32, theme: u32) {
    // The original super-happy face uses wider eyes and rosy cheeks.
    if (eyes, mouth) == (0, 6) {
        for x in [36., 92.] {
            c.fill(&oval(x, 90., 5.3, 2.55), 0xf46866);
        }
        for x in [46., 82.] {
            c.fill(&oval(x, 82.5, 5.7, 7.3), INK);
            c.dot(x - 1.5, 79.9, 1.9, FOAM);
        }
        return grin(c, true);
    }
    let offset = if matches!(eyes, 3 | 5) { 18.5 } else { 16. };
    for x in [64. - offset, 64. + offset] {
        let d = if x < 64. { 1. } else { -1. };
        match eyes {
            0 => eye(c, x, 82.),
            1 => {
                // A glance to starboard, one eyebrow slightly raised.
                eye(c, x + 2., 82.5);
                if x > 64. {
                    c.line(
                        &at(x - 4., 74.).q(x + 2., 71., x + 8., 74.).end(),
                        INK,
                        2.45,
                    );
                }
            }
            2 => {
                // Relaxed upper lids.
                c.fill(
                    &at(x - 4.8, 80.)
                        .l(x + 4.8, 80.)
                        .c(x + 5., 90., x - 5., 90., x - 4.8, 80.)
                        .close(),
                    INK,
                );
                c.line(&at(x - 6., 80.).q(x, 78.5, x + 6., 80.).end(), INK, 2.7);
                c.dot(x - 1.1, 82., 1.1, FOAM);
            }
            3 => {
                let lens = at(x - 10. * d, 77.)
                    .q(x, 75.6, x + 9.5 * d, 77.)
                    .l(x + 8. * d, 84.)
                    .q(x + 7. * d, 88., x, 88.)
                    .q(x - 8. * d, 88., x - 9. * d, 83.)
                    .close();
                c.shape(&lens, INK, 1.85);
                c.line(&at(x - 1., 78.8).l(x - 5., 84.).end(), 0x89c4ce, 2.3);
                c.line(&at(x + 3., 78.8).l(x - 1., 84.).end(), 0x89c4ce, 1.15);
            }
            4 => {
                eye(c, x, 83.75);
                c.line(&at(x - 6. * d, 74.5).l(x + 5. * d, 76.5).end(), INK, 2.7);
            }
            5 => {
                c.shape(&oval(x, 82., 8.4, 8.4), FOAM, 2.35);
                c.fill(&oval(x - 0.9, 82., 3.45, 4.35), INK);
                c.dot(x - 1.9, 80.5, 1.1, FOAM);
            }
            6 => {
                c.line(&at(x - 6., 81.).q(x, 86., x + 6., 81.).end(), INK, 3.25);
                c.line(&at(x - 4., 75.5).q(x, 74., x + 4., 75.5).end(), INK, 1.95);
            }
            7 => {
                c.dot(x, 82., 6.25, INK);
                if theme == LIGHTNING {
                    c.symbol(x, 82., 0.41, 0., |c| symbols::bolt(c, GOLD, INK, 0.5));
                } else {
                    c.shine(x - 0.5, 81., 3.9, 0xffdb83);
                }
            }
            8 if x < 64. => eye(c, x, 82.),
            8 => c.line(
                &at(x + 5., 78.).l(x - 5., 82.).l(x + 5., 85.).end(),
                INK,
                3.4,
            ),
            _ => c.line(
                &at(x - 5.5, 84.)
                    .c(x - 3.5, 76.5, x + 3.5, 76.5, x + 5.5, 84.)
                    .end(),
                INK,
                3.6,
            ),
        }
    }
    if matches!(eyes, 3 | 5) {
        c.line(&at(54., 80.5).q(64., 77., 74., 80.5).end(), INK, 2.45);
    }
    if theme == BITCOIN && matches!(eyes, 3 | 4) {
        for x in [64. - offset, 64. + offset] {
            c.symbol(x, if eyes == 3 { 82. } else { 83.75 }, 0.88, -6., |c| {
                c.fill(&oval(0., 0., 10., 1.25), 0xf14231);
                c.dot(0., 0., 2.85, 0xf14231);
                c.shine(0., 0., 3.7, FOAM);
            });
        }
    }
    let lip = match mouth {
        0 => at(59., 89.).l(69., 89.),
        1 => at(57.25, 87.5).q(64., 92.8, 70.75, 87.5),
        2 => at(57.5, 87.4).q(60., 89.5, 63., 89.5).l(69., 89.5),
        3 => at(58., 89.).q(65., 90., 70.5, 86.),
        4 => at(60., 88.5).q(64., 91., 68., 88.5),
        5 => at(59., 90.).l(65., 89.75).l(69., 87.6),
        _ => return grin(c, false),
    };
    c.line(&lip.end(), INK, 3.15);
}
