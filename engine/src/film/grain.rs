//! Develops film with the grain kernels.

use std::result;

use super::{Develop, Latent};
use crate::dng::Area;
use crate::grain::clouds::CloudDeveloper;
use crate::grain::{self, Developer, Region};

impl Develop for Developer<'_> {
    fn margin(&self, frame: Area) -> usize {
        assert_eq!(Region::from(frame), self.frame(), "the crystals belong to another frame");
        self.reach() as usize
    }

    /// Develops all layers at once, on the developer's own threads.
    fn develop<E>(
        &mut self,
        latent: &Latent,
        area: Area,
        sums: [&mut [u32]; 3],
        check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        self.develop_layers(latent.layers(), area.into(), sums, check_active)
    }
}

impl Develop for CloudDeveloper {
    fn margin(&self, frame: Area) -> usize {
        assert_eq!(
            Region::from(frame),
            self.clouds().frame(),
            "the grain belongs to another frame"
        );
        self.clouds().reach() as usize
    }

    /// Develops all layers at once, on the developer's own threads.
    fn develop<E>(
        &mut self,
        latent: &Latent,
        area: Area,
        sums: [&mut [u32]; 3],
        check_active: impl FnMut() -> result::Result<(), E>,
    ) -> result::Result<(), E> {
        self.develop_layers(latent.layers(), area.into(), sums, check_active)
    }
}

impl<'a> Latent<'a> {
    /// The red, green and blue layer, as the grain kernel takes them.
    pub fn layers(&self) -> [grain::Latent<'a>; 3] {
        let held = Region::from(self.area);
        self.codes.map(|codes| grain::Latent::new(held, codes, self.area.width))
    }
}

/// # Panics
///
/// If the area reaches further than any frame, which has at most 8192 pixels a side.
impl From<Area> for Region {
    fn from(Area { left, top, width, height }: Area) -> Self {
        let [x, y, width, height] = [left, top, width, height]
            .map(|side| u32::try_from(side).expect("a frame has at most 8192 pixels a side"));
        Self { x, y, width, height }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::film::Average;
    use crate::film::latent::code;
    use crate::grain::Grain;
    use crate::stock::N500T;

    /// Each layer gets its own light and crystals. If two were swapped, their averages would be too.
    #[test]
    fn agrees_with_film_without_grain_on_average() {
        let grain = Grain::new(&N500T, 7, 4000, 3000).unwrap();
        let mut developer = Developer::new(&grain, 2).unwrap();
        let area = Area { left: 1000, top: 500, width: 160, height: 160 };
        let margin = developer.margin(Area { left: 0, top: 0, width: 4000, height: 3000 });
        let held = Area {
            left: area.left - margin,
            top: area.top - margin,
            width: area.width + 2 * margin,
            height: area.height + 2 * margin,
        };
        let codes = [0.3, 1.0, 4.0].map(|light| vec![code(light); held.width * held.height]);
        let mean = |developer: &mut dyn FnMut([&mut [u32]; 3])| {
            let mut sums = [(); 3].map(|()| vec![0; area.width * area.height]);
            developer(sums.each_mut().map(Vec::as_mut_slice));
            sums.map(|sums| sums.iter().map(|&sum| f64::from(sum)).sum::<f64>() / sums.len() as f64)
        };
        let real = mean(&mut |sums| {
            let latent = Latent { area: held, codes: codes.each_ref().map(Vec::as_slice) };
            Develop::develop(&mut developer, &latent, area, sums, || Ok::<_, ()>(())).unwrap();
        });
        let average = mean(&mut |sums| {
            let codes = codes.each_ref().map(|codes| &codes[..area.width * area.height]);
            let latent = Latent { area, codes };
            let mut average = Average::new(&N500T).unwrap();
            average.develop(&latent, area, sums, || Ok::<_, ()>(())).unwrap();
        });
        for (real, average) in real.iter().zip(average) {
            assert!((real / average - 1.0).abs() < 0.01, "{real} is not about {average}");
        }
    }
}
