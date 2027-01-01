//! The queue between whoever has the song (a Java thread calling `write`) and the pump, which pulls from it through
//! [`stash_usbaudio::output::PcmSource`]. Whole frames only, on both sides: a frame is never split between two
//! transfers, and a write that does not fit is cut at a frame boundary and the caller offers the rest again.

use std::collections::VecDeque;

pub struct Ring {
    bytes: VecDeque<u8>,
    capacity: usize,
    frame_bytes: usize,
    ended: bool,
}

impl Default for Ring {
    fn default() -> Self {
        Self::new()
    }
}

impl Ring {
    /// A queue that takes nothing until [`Self::reset`] gives it a format.
    pub const fn new() -> Self {
        Self { bytes: VecDeque::new(), capacity: 0, frame_bytes: 1, ended: false }
    }

    /// Empties the queue and sizes it for a format: `capacity_frames` frames of `frame_bytes` each.
    pub fn reset(&mut self, frame_bytes: usize, capacity_frames: usize) {
        self.bytes.clear();
        self.frame_bytes = frame_bytes.max(1);
        self.capacity = self.frame_bytes * capacity_frames;
        self.ended = false;
    }

    /// Drops what is queued (a seek). The format and the end mark stay.
    pub fn clear(&mut self) {
        self.bytes.clear();
    }

    /// How many bytes of a write of `len` would be taken right now: whole frames, as many as fit. Nothing once the
    /// end has been marked.
    pub fn accepts(&self, len: usize) -> usize {
        if self.ended {
            return 0;
        }
        let free = self.capacity.saturating_sub(self.bytes.len());
        len.min(free) / self.frame_bytes * self.frame_bytes
    }

    /// Queues the whole frames of `data` that fit; returns the bytes taken.
    pub fn write(&mut self, data: &[u8]) -> usize {
        let take = self.accepts(data.len());
        self.bytes.extend(&data[..take]);
        take
    }

    /// Moves whole frames into `dst`; returns the bytes moved.
    pub fn read(&mut self, dst: &mut [u8]) -> usize {
        let take = dst.len().min(self.bytes.len()) / self.frame_bytes * self.frame_bytes;
        let (front, back) = self.bytes.as_slices();
        let from_front = take.min(front.len());
        dst[..from_front].copy_from_slice(&front[..from_front]);
        dst[from_front..take].copy_from_slice(&back[..take - from_front]);
        self.bytes.drain(..take);
        take
    }

    /// No more audio will be written: the output plays what is queued and reports that it has drained.
    pub fn end(&mut self) {
        self.ended = true;
    }

    /// The end was marked and everything before it has been read.
    pub fn finished(&self) -> bool {
        self.ended && self.bytes.len() < self.frame_bytes
    }

    pub fn len(&self) -> usize {
        self.bytes.len()
    }

    pub fn is_empty(&self) -> bool {
        self.bytes.is_empty()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_whole_frames_go_in_and_come_out() {
        let mut ring = Ring::new();
        assert_eq!(ring.write(&[1, 2, 3, 4]), 0, "no format yet: nothing is taken");
        ring.reset(4, 3);
        // Ten bytes offered: two frames taken, the half frame left with the caller.
        assert_eq!(ring.write(&[1, 2, 3, 4, 5, 6, 7, 8, 9, 10]), 8);
        // Room for one more frame only.
        assert_eq!(ring.write(&[9, 10, 11, 12, 13, 14, 15, 16]), 4);
        assert_eq!(ring.write(&[13, 14, 15, 16]), 0, "full");
        assert_eq!(ring.len(), 12);
        // A reader with room for a frame and a half gets one frame.
        let mut out = [0u8; 6];
        assert_eq!(ring.read(&mut out), 4);
        assert_eq!(out[..4], [1, 2, 3, 4]);
        let mut out = [0u8; 64];
        assert_eq!(ring.read(&mut out), 8);
        assert_eq!(out[..8], [5, 6, 7, 8, 9, 10, 11, 12]);
        assert!(ring.is_empty());
    }

    #[test]
    fn the_order_survives_wrapping_around() {
        let mut ring = Ring::new();
        ring.reset(2, 4);
        let mut next = 0u8;
        let mut expect = 0u8;
        for round in 0..50 {
            let chunk: Vec<u8> = (0..(2 + round % 3 * 2)).map(|_| {
                next = next.wrapping_add(1);
                next
            }).collect();
            let taken = ring.write(&chunk);
            // What was not taken is offered again next time, as a caller would.
            next = next.wrapping_sub((chunk.len() - taken) as u8);
            let mut out = [0u8; 4];
            let n = ring.read(&mut out);
            for byte in &out[..n] {
                expect = expect.wrapping_add(1);
                assert_eq!(*byte, expect);
            }
        }
    }

    #[test]
    fn the_end_is_reached_when_everything_before_it_was_read() {
        let mut ring = Ring::new();
        ring.reset(4, 8);
        ring.write(&[1; 8]);
        assert!(!ring.finished());
        ring.end();
        assert!(!ring.finished(), "two frames are still queued");
        assert_eq!(ring.write(&[2; 4]), 0, "nothing is taken after the end");
        let mut out = [0u8; 8];
        assert_eq!(ring.read(&mut out), 8);
        assert!(ring.finished());
        // A new format starts a new song.
        ring.reset(4, 8);
        assert!(!ring.finished());
        assert_eq!(ring.write(&[3; 4]), 4);
        ring.clear();
        assert!(ring.is_empty());
    }
}
