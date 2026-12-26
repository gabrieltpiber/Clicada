//! Rows of a picture that is never held whole, and what lies past its border.

use std::ops::Range;

use crate::error::{Result, zeroed};

/// The most rows to read and expose at a time, however many are developed at once. In between, whoever
/// waits for the picture can call it off.
pub const BATCH: usize = 64;

/// Reflects a position that has left a side of `size` pixels back inside, repeating the edge pixel.
pub fn mirror(at: isize, size: usize) -> usize {
    let size = size as isize;
    if (0..size).contains(&at) {
        return at as usize;
    }
    let at = at.rem_euclid(2 * size);
    at.min(2 * size - 1 - at) as usize
}

/// The shortest run of real rows that holds every one of `positions`, some of which can be outside.
pub fn mirrored(positions: Range<isize>, size: usize) -> Range<usize> {
    positions
        .map(|at| mirror(at, size))
        .fold(size..0, |rows, row| rows.start.min(row)..rows.end.max(row + 1))
}

/// Keeps the latest rows put in, each until another one takes its place `capacity` rows on.
pub struct Ring<T> {
    width: usize,
    data: Vec<T>,
    held: Vec<Option<isize>>,
}

impl<T: Clone + Default> Ring<T> {
    pub fn new(width: usize, capacity: usize) -> Result<Self> {
        Ok(Self { width, data: zeroed(width * capacity)?, held: zeroed(capacity)? })
    }

    fn slot(&self, row: isize) -> usize {
        row.rem_euclid(self.held.len() as isize) as usize
    }

    pub fn holds(&self, row: isize) -> bool {
        self.held[self.slot(row)] == Some(row)
    }

    /// Room for `row`, with whatever was there before.
    pub fn put(&mut self, row: isize) -> &mut [T] {
        let slot = self.slot(row);
        self.held[slot] = Some(row);
        &mut self.data[slot * self.width..][..self.width]
    }

    /// [Room](Self::put) for each of a run of rows, in their order.
    ///
    /// # Panics
    ///
    /// If the last of them would take the place of the first.
    pub fn put_run(&mut self, rows: Range<isize>) -> impl Iterator<Item = &mut [T]> {
        assert!(rows.len() <= self.held.len(), "no room for rows {rows:?} at once");
        let first = self.slot(rows.start);
        for row in rows.clone() {
            let slot = self.slot(row);
            self.held[slot] = Some(row);
        }
        let (wrapped, next) = self.data.split_at_mut(first * self.width);
        next.chunks_mut(self.width).chain(wrapped.chunks_mut(self.width)).take(rows.len())
    }

    /// # Panics
    ///
    /// If the row is not held, rather than hand out another one.
    pub fn get(&self, row: isize) -> &[T] {
        assert!(self.holds(row), "row {row} is not held");
        &self.data[self.slot(row) * self.width..][..self.width]
    }

    pub fn get_mut(&mut self, row: isize) -> &mut [T] {
        assert!(self.holds(row), "row {row} is not held");
        self.put(row)
    }
}

/// A run of rows without gaps that moves down the picture.
pub struct Run<T> {
    width: usize,
    rows: Range<isize>,
    data: Vec<T>,
}

impl<T: Copy + Default> Run<T> {
    /// For runs of up to `capacity` rows.
    pub fn new(width: usize, capacity: usize) -> Result<Self> {
        Ok(Self { width, rows: 0..0, data: zeroed(width * capacity)? })
    }

    /// Moves on to `rows`, which start and end no earlier than before. Returns the first row that
    /// was not held yet, and room for it and those after it.
    pub fn move_to(&mut self, rows: Range<isize>) -> (isize, &mut [T]) {
        let mut fresh = rows.start;
        if self.rows.contains(&rows.start) {
            fresh = self.rows.end.min(rows.end);
            let from = (rows.start - self.rows.start) as usize * self.width;
            self.data.copy_within(from..from + (fresh - rows.start) as usize * self.width, 0);
        }
        let kept = (fresh - rows.start) as usize * self.width;
        let end = (rows.end - rows.start) as usize * self.width;
        self.rows = rows;
        (fresh, &mut self.data[kept..end])
    }

    pub fn row(&self, row: isize) -> &[T] {
        &self.data[(row - self.rows.start) as usize * self.width..][..self.width]
    }

    /// All rows held.
    pub fn all(&self) -> &[T] {
        &self.data[..self.rows.len() * self.width]
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mirrors_about_the_outer_edge_of_the_border() {
        let row: Vec<_> = (-7..10).map(|at| mirror(at, 3)).collect();
        assert_eq!(row, [0, 0, 1, 2, 2, 1, 0, 0, 1, 2, 2, 1, 0, 0, 1, 2, 2]);
        assert_eq!(mirrored(-2..2, 9), 0..2);
        assert_eq!(mirrored(7..13, 9), 5..9);
        assert_eq!(mirrored(-50..50, 9), 0..9);
    }

    #[test]
    fn keeps_rows_that_both_runs_share() {
        let mut run = Run::new(1, 4).unwrap();
        let mut fill = |rows: Range<isize>| {
            let (first, fresh) = run.move_to(rows);
            fresh.iter_mut().enumerate().for_each(|(at, row)| *row = first + at as isize);
            (first, run.all().to_vec())
        };
        assert_eq!(fill(-1..2), (-1, vec![-1, 0, 1]));
        assert_eq!(fill(3..6), (3, vec![3, 4, 5]));
        assert_eq!(fill(4..8), (6, vec![4, 5, 6, 7]));
        assert_eq!(fill(5..8), (8, vec![5, 6, 7]));
        assert_eq!(fill(20..22), (20, vec![20, 21]));
    }

    #[test]
    fn makes_room_for_a_run_that_wraps_around() {
        let mut ring = Ring::new(2, 5).unwrap();
        for rows in [-2..1, 1..6, 6..6, 6..10] {
            ring.put_run(rows.clone()).zip(rows).for_each(|(room, row)| room.fill(row));
        }
        assert!(!ring.holds(4));
        assert!((5..10).all(|row| ring.get(row) == [row; 2]));
    }

    #[test]
    #[should_panic(expected = "row 1 is not held")]
    fn does_not_hand_out_another_row() {
        let mut ring = Ring::<u8>::new(1, 3).unwrap();
        (1..5).for_each(|row| ring.put(row).fill(1));
        ring.get(1);
    }
}
