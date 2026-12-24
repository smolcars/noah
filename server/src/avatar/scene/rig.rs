use super::*;

pub(super) fn draw(c: &mut Canvas, p: Palette, shape: u32, pattern: u32, flag: u32, emblem: u32) {
    let mast = at(61., 8.).l(61., 69.).end();
    c.line(&mast, INK, 5.);
    c.line(&mast, 0xc46a39, 1.6);
    let pennant = match flag {
        0 => at(61., 8.).q(70., 5., 82., 11.).l(61., 16.),
        1 => at(61., 8.)
            .q(71., 5., 84., 9.)
            .l(78., 13.)
            .l(82., 17.)
            .q(70., 13., 61., 17.),
        2 => at(61., 8.).q(50., 6., 40., 13.).q(51., 12., 61., 17.),
        3 => at(61., 8.)
            .c(70., 3., 76., 15., 87., 12.)
            .q(79., 19., 72., 16.)
            .q(65., 13., 61., 17.),
        _ => at(61., 7.).l(71., 6.).l(78., 11.).l(71., 16.).l(61., 16.),
    };
    c.shape(&pennant.close(), p.accent, 2.35);
    let direction = if flag == 2 { -1. } else { 1. };
    let x = 61. + direction * 6.;
    match p.theme {
        BITCOIN => c.line(&at(x, 9.6).l(x, 12.5).end(), FOAM, 2.3),
        LIGHTNING => c.fill(
            &at(x + direction, 8.)
                .l(x - direction * 3., 12.5)
                .l(x, 12.5)
                .l(x - direction, 16.)
                .l(x + direction * 4., 10.5)
                .l(x + direction, 10.5)
                .close(),
            INK,
        ),
        ARK => c.dot(x, 11.1, 1.92, INK),
        _ => {}
    }
    let sail = match shape {
        // Swept-back triangular sail from the longship silhouette.
        0 => at(26., 16.)
            .c(48., 20., 75., 19., 85., 30.)
            .q(98., 45., 87., 57.)
            .q(65., 51., 32., 59.)
            .q(50., 37., 26., 16.)
            .close(),
        1 => at(33., 23.)
            .q(61., 16., 89., 23.)
            .q(99., 40., 90., 57.)
            .q(63., 53., 32., 57.)
            .q(20., 40., 33., 23.)
            .close(),
        2 => at(32., 57.)
            .q(36., 45., 61., 19.)
            .q(85., 29., 92., 57.)
            .q(63., 54., 32., 57.)
            .close(),
        3 => at(35., 22.)
            .l(86., 22.)
            .q(90., 43., 94., 54.)
            .q(87., 61., 79., 54.)
            .q(71., 61., 62., 54.)
            .q(53., 61., 44., 54.)
            .q(35., 61., 29., 54.)
            .q(34., 40., 35., 22.)
            .close(),
        4 => at(31., 27.)
            .l(78., 20.)
            .q(92., 28., 91., 54.)
            .q(75., 54., 38., 59.)
            .q(38., 41., 29., 27.)
            .close(),
        _ => at(34., 20.)
            .q(63., 28., 91., 19.)
            .q(82., 40., 92., 57.)
            .q(63., 54., 31., 57.)
            .q(40., 41., 34., 20.)
            .close(),
    };
    c.fill(&sail, FOAM);
    c.inside(&sail, |c| {
        fabric(c, p, pattern);
        // The tucked lower edge and a narrow shadow on the leeward side.
        c.fill(
            &at(86., 15.)
                .q(98., 43., 80., 63.)
                .l(103., 63.)
                .l(103., 15.)
                .close(),
            mix(p.sail, INK, 25),
        );
    });
    c.line(&sail, INK, 3.05);
    let (x, y) = match shape {
        0 => (65., 40.),
        2 => (62., 42.),
        4 => (64., 39.5),
        _ => (61., 39.5),
    };
    if p.theme == 0 {
        badge(c, x, y, emblem);
    } else {
        let scale = match shape {
            // Leave room for the sloping edge above winged emblems.
            2 if emblem == 3 && p.theme != ARK => 0.67,
            2 => 0.8,
            0 | 5 => 0.87,
            _ => 0.92,
        };
        let y = if shape == 0 { y - 1. } else { y };
        c.symbol(x, y, scale, 0., |c| symbols::draw(c, p.theme, emblem));
    }
}

fn fabric(c: &mut Canvas, p: Palette, style: u32) {
    let mid = mix(p.sail, FOAM, 40);
    let cloth = at(22., 13.).l(104., 13.).l(104., 68.).l(22., 68.).close();
    match style {
        0 => {
            for x in [25., 47., 69., 91.] {
                c.line(&at(x, 12.).q(x + 12., 35., x + 3., 69.).end(), p.sail, 11.);
            }
        }
        1 => {
            c.fill(&cloth, p.sail);
            c.fill(
                &at(22., 32.)
                    .q(60., 25., 101., 31.)
                    .l(101., 48.)
                    .q(65., 43., 22., 51.)
                    .close(),
                FOAM,
            );
        }
        2 => {
            c.fill(&cloth, p.sail);
            c.line(&at(22., 54.).q(61., 48., 100., 50.).end(), FOAM, 4.3);
            c.line(&at(22., 61.).q(61., 55., 100., 57.).end(), mid, 2.6);
        }
        3 => {
            c.fill(&cloth, p.sail);
            for x in [9., 43., 77.] {
                c.line(&at(x, 65.).l(x + 39., 13.).end(), FOAM, 12.);
            }
        }
        4 => {
            for i in 0..6 {
                for j in 0..5 {
                    if (i + j) % 2 == 0 {
                        let (x, y) = (i as f32 * 13. + 21. + j as f32, j as f32 * 11. + 14.);
                        c.fill(
                            &at(x, y)
                                .l(x + 13., y)
                                .l(x + 14., y + 11.)
                                .l(x + 1., y + 11.)
                                .close(),
                            p.sail,
                        );
                    }
                }
            }
        }
        5 => {
            c.fill(
                &at(21., 11.)
                    .l(60., 11.)
                    .q(71., 45., 60., 68.)
                    .l(21., 68.)
                    .close(),
                p.sail,
            );
            c.line(&at(83., 11.).q(96., 41., 83., 66.).end(), p.sail, 9.);
        }
        6 => {
            c.fill(&cloth, p.sail);
            c.fill(
                &at(21., 20.)
                    .l(63., 40.)
                    .l(105., 17.)
                    .l(105., 5.)
                    .l(21., 5.)
                    .close(),
                mid,
            );
            c.fill(&at(20., 67.).l(64., 38.).l(107., 68.).close(), FOAM);
        }
        _ => {
            c.line(&at(22., 26.).q(65., 17., 99., 23.).end(), p.sail, 11.);
            c.fill(
                &at(22., 45.)
                    .q(58., 62., 99., 40.)
                    .l(99., 69.)
                    .l(22., 69.)
                    .close(),
                p.sail,
            );
        }
    }
}

fn badge(c: &mut Canvas, x: f32, y: f32, kind: u32) {
    let gold = 0xffda4b;
    match kind {
        0 => (),
        1 => c.shape(
            &at(x + 4., y - 11.)
                .l(x - 8., y + 1.)
                .l(x - 1., y + 1.)
                .l(x - 4., y + 11.)
                .l(x + 8., y - 1.)
                .l(x + 1., y - 1.)
                .close(),
            gold,
            2.1,
        ),
        2 => c.shape(
            &at(x, y + 9.)
                .c(x - 20., y - 5., x - 6., y - 13., x, y - 5.)
                .c(x + 6., y - 13., x + 20., y - 5., x, y + 9.)
                .close(),
            0xff6575,
            2.2,
        ),
        3 => c.shape(
            &at(x, y - 10.)
                .l(x + 3., y - 3.5)
                .l(x + 10., y - 3.)
                .l(x + 5., y + 2.)
                .l(x + 6., y + 9.)
                .l(x, y + 5.5)
                .l(x - 6., y + 9.)
                .l(x - 5., y + 2.)
                .l(x - 10., y - 3.)
                .l(x - 3., y - 3.5)
                .close(),
            gold,
            1.95,
        ),
        4 => {
            for (ink, w) in [(FOAM, 5.1), (INK, 2.7)] {
                c.line(&oval(x, y - 6.5, 2.9, 2.9), ink, w);
                c.line(&at(x, y - 3.6).l(x, y + 8.).end(), ink, w);
                c.line(
                    &at(x - 8., y + 2.)
                        .q(x - 6.5, y + 7., x, y + 8.)
                        .q(x + 6.5, y + 7., x + 8., y + 2.)
                        .end(),
                    ink,
                    w,
                );
                c.line(&at(x - 4.5, y - 1.).l(x + 4.5, y - 1.).end(), ink, w);
            }
        }
        5 => {
            c.dot(x, y, 10., INK);
            moon(c, x - 0.5, y, 7.1, gold);
            c.shine(x + 3.5, y - 3., 3.2, FOAM);
        }
        6 => {
            c.dot(x, y, 10., INK);
            c.shine(x - 1.7, y + 0.5, 8., FOAM);
            c.shine(x + 4., y - 3., 3.2, gold);
        }
        _ => {
            c.shape(&oval(x, y, 9.5, 9.5), FOAM, 2.);
            c.fill(
                &at(x - 8., y + 1.)
                    .q(x - 5., y - 6., x + 5., y - 5.)
                    .q(x, y - 4., x + 1., y)
                    .q(x + 5., y + 3., x + 8., y - 1.)
                    .q(x + 6., y + 8., x, y + 8.)
                    .q(x - 7., y + 8., x - 8., y + 1.)
                    .close(),
                0x2869b7,
            )
        }
    }
}
