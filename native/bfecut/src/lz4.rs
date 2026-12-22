//! LZ4 frame decoder (current and legacy frames), written for BFE. A block may reach back into the
//! last 64 KiB of output, so a restart point carries that much history.

use crate::ser;
use crate::seq::{trim_history, xxh32, Out, SeqDec, Src, Xxh32};
use crate::util::{Error, Kind, Res};

const MAGIC: u32 = 0x184D_2204;
const LEGACY: u32 = 0x184C_2102;
const WINDOW: usize = 65536;

fn dmg() -> Error {
    Error::new(Kind::Damaged, "LZ4 data is damaged")
}
fn skippable(m: u32) -> bool {
    m & 0xFFFF_FFF0 == 0x184D_2A50
}

pub struct Lz4 {
    /// 0 between frames, 1 in a frame, 2 in a legacy frame.
    st: u8,
    frames: u64,
    flg: u8,
    max_block: u32,
    size: Option<u64>,
    done: u64,
    sum: Xxh32,
    hist: Vec<u8>,
}

/// Decodes one block onto the end of `h` (which starts with the history it may refer to).
fn block(src: &[u8], h: &mut Vec<u8>, max: usize) -> Res<()> {
    let limit = h.len() + max;
    let mut p = 0;
    let ext = |p: &mut usize| -> Res<usize> {
        let mut n = 0usize;
        loop {
            let b = *src.get(*p).ok_or_else(dmg)?;
            *p += 1;
            n += b as usize;
            if b != 255 {
                return Ok(n);
            }
        }
    };
    loop {
        let tok = *src.get(p).ok_or_else(dmg)?;
        p += 1;
        let mut lit = (tok >> 4) as usize;
        if lit == 15 {
            lit += ext(&mut p)?;
        }
        let s = src.get(p..p + lit).ok_or_else(dmg)?;
        if h.len() + lit > limit {
            return Err(dmg());
        }
        h.extend_from_slice(s);
        p += lit;
        if p == src.len() {
            return Ok(());
        }
        let off = *src.get(p).ok_or_else(dmg)? as usize | (*src.get(p + 1).ok_or_else(dmg)? as usize) << 8;
        p += 2;
        let mut len = (tok & 15) as usize + 4;
        if len == 19 {
            len += ext(&mut p)?;
        }
        if off == 0 || off > h.len() || h.len() + len > limit {
            return Err(dmg());
        }
        copy_match(h, off, len);
    }
}

/// Appends `len` bytes from `off` bytes back (source and destination may overlap).
#[inline]
pub fn copy_match(h: &mut Vec<u8>, off: usize, len: usize) {
    let from = h.len() - off;
    if off >= len {
        h.extend_from_within(from..from + len);
    } else {
        // The pattern repeats every `off` bytes: append it in doubling pieces.
        let mut left = len;
        while left > 0 {
            let n = left.min(h.len() - from);
            h.extend_from_within(from..from + n);
            left -= n;
        }
    }
}

impl Lz4 {
    pub fn new() -> Lz4 {
        Lz4 { st: 0, frames: 0, flg: 0, max_block: 0, size: None, done: 0, sum: Xxh32::new(), hist: Vec::new() }
    }
    pub fn load(b: &[u8]) -> Res<Lz4> {
        let mut r = ser::R::new(b);
        Ok(Lz4 {
            st: r.u8()?,
            frames: r.u64()?,
            flg: r.u8()?,
            max_block: r.u32()?,
            size: if r.u8()? == 1 { Some(r.u64()?) } else { r.u64()?; None },
            done: r.u64()?,
            sum: Xxh32::load(&mut r)?,
            hist: r.bytes()?,
        })
    }

    /// Unpacked size, when the first frame states it and is the only one that can fit.
    pub fn stated_size(head: &[u8]) -> Option<u64> {
        if head.len() >= 14 && head[..4] == MAGIC.to_le_bytes() && head[4] & 8 != 0 {
            return Some(u64::from_le_bytes(head[6..14].try_into().unwrap()));
        }
        None
    }

    fn begin(&mut self, src: &mut Src) -> Res<bool> {
        if src.left() < 4 {
            return if self.frames > 0 { Ok(false) } else { Err(dmg()) };
        }
        let m = u32::from_le_bytes(src.peek(4)?.try_into().unwrap());
        if m == LEGACY {
            src.bytes(4)?;
            self.st = 2;
        } else if skippable(m) {
            src.bytes(4)?;
            let mut n = src.le32()? as usize;
            while n > 0 {
                let k = n.min(1 << 20);
                src.bytes(k)?;
                n -= k;
            }
            return Ok(true);
        } else if m == MAGIC {
            src.bytes(4)?;
            let mut d = src.bytes(2)?;
            let (flg, bd) = (d[0], d[1]);
            if flg >> 6 != 1 || flg & 2 != 0 || !(4..=7).contains(&(bd >> 4 & 7)) {
                return Err(dmg());
            }
            self.size = None;
            if flg & 8 != 0 {
                let s = src.bytes(8)?;
                self.size = Some(u64::from_le_bytes(s[..].try_into().unwrap()));
                d.extend(s);
            }
            if flg & 1 != 0 {
                return Err(Error::new(Kind::Unsupported, "this .lz4 needs an external dictionary"));
            }
            if src.byte()? != (xxh32(&d) >> 8) as u8 {
                return Err(Error::new(Kind::Damaged, "LZ4 frame header failed its check"));
            }
            self.flg = flg;
            self.max_block = 1 << (8 + 2 * (bd >> 4 & 7) as u32);
            self.st = 1;
        } else {
            return if self.frames > 0 { Ok(false) } else { Err(dmg()) };
        }
        self.done = 0;
        self.sum = Xxh32::new();
        self.hist.clear();
        Ok(true)
    }

    fn emit(&mut self, from: usize, out: Out) -> Res<()> {
        let new = &self.hist[from..];
        self.done += new.len() as u64;
        if self.st == 1 && self.flg & 4 != 0 {
            self.sum.update(new);
        }
        out(new)?;
        if self.st == 2 || self.flg & 0x20 != 0 {
            self.hist.clear(); // independent blocks
        } else {
            trim_history(&mut self.hist, WINDOW, 1);
        }
        Ok(())
    }
}

impl SeqDec for Lz4 {
    fn step(&mut self, src: &mut Src, out: Out) -> Res<bool> {
        if self.st == 0 {
            return self.begin(src);
        }
        if self.st == 2 {
            // Legacy frames have no end mark: they end with the file or at another frame.
            let next = if src.left() >= 4 { u32::from_le_bytes(src.peek(4)?.try_into().unwrap()) } else { 0 };
            if src.left() < 4 || next == MAGIC || next == LEGACY || skippable(next) {
                self.st = 0;
                self.frames += 1;
                return Ok(!src.at_end());
            }
            src.bytes(4)?;
            if next as usize > (8 << 20) + (8 << 20) / 255 + 16 {
                return Err(dmg());
            }
            let b = src.bytes(next as usize)?;
            block(&b, &mut self.hist, 8 << 20)?;
            self.emit(0, out)?;
            return Ok(true);
        }
        let n = src.le32()?;
        if n == 0 {
            if self.flg & 4 != 0 && src.le32()? != self.sum.value() {
                return Err(Error::new(Kind::Damaged, "LZ4 frame failed its check"));
            }
            if self.size.is_some_and(|s| s != self.done) {
                return Err(Error::new(Kind::Damaged, "LZ4 frame has the wrong size"));
            }
            self.st = 0;
            self.frames += 1;
            self.hist.clear();
            return Ok(true);
        }
        let (stored, len) = (n >> 31 == 1, (n & 0x7FFF_FFFF) as usize);
        if len > self.max_block as usize {
            return Err(dmg());
        }
        let b = src.bytes(len)?;
        if self.flg & 0x10 != 0 && src.le32()? != xxh32(&b) {
            return Err(Error::new(Kind::Damaged, "LZ4 block failed its check"));
        }
        let from = self.hist.len();
        if stored {
            self.hist.extend_from_slice(&b);
        } else {
            block(&b, &mut self.hist, self.max_block as usize)?;
        }
        self.emit(from, out)?;
        Ok(true)
    }
    fn save(&self, w: &mut ser::W) {
        w.u8(self.st).u64(self.frames).u8(self.flg).u32(self.max_block);
        w.u8(self.size.is_some() as u8).u64(self.size.unwrap_or(0)).u64(self.done);
        self.sum.save(w);
        w.bytes(&self.hist[self.hist.len().saturating_sub(WINDOW)..]);
    }
    fn save_cost(&self) -> u64 {
        self.hist.len().min(WINDOW) as u64
    }
}
