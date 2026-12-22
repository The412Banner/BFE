//! Zstandard decoder (RFC 8878), written for BFE. A restart point at a block boundary carries the
//! window, the entropy tables later blocks may reuse, the three recent offsets and the checksum.

use crate::lz4::copy_match;
use crate::ser;
use crate::seq::{trim_history, Out, SeqDec, Src, Xxh64};
use crate::util::{human, Error, Kind, Res};

const MAGIC: u32 = 0xFD2F_B528;
const MAX_BLOCK: usize = 128 << 10;
/// Larger windows (zstd --long=30 and up) would need more memory than a phone should give.
const MAX_WINDOW: u64 = 512 << 20;

fn dmg() -> Error {
    Error::new(Kind::Damaged, "Zstandard data is damaged")
}
fn hibit(v: u32) -> u32 {
    31 - v.leading_zeros()
}

// ── Bits read from the end of a slice towards its start ──

struct Rev<'a> {
    d: &'a [u8],
    /// Bits not read yet; negative once more was read than there is (reads give zeros then).
    left: isize,
}

impl<'a> Rev<'a> {
    fn new(d: &'a [u8]) -> Res<Rev<'a>> {
        let last = *d.last().ok_or_else(dmg)?;
        if last == 0 {
            return Err(dmg());
        }
        Ok(Rev { d, left: (d.len() * 8) as isize - 8 + hibit(last as u32) as isize })
    }
    #[inline]
    fn at(&self, off: isize, n: u32) -> u64 {
        if n == 0 {
            return 0;
        }
        if off < 0 {
            let have = n as isize + off;
            return if have <= 0 { 0 } else { self.at(0, have as u32) << -off };
        }
        let b = off as usize >> 3;
        let w = if b + 8 <= self.d.len() {
            u64::from_le_bytes(self.d[b..b + 8].try_into().unwrap())
        } else {
            let mut t = [0u8; 8];
            let k = self.d.len().saturating_sub(b);
            t[..k].copy_from_slice(&self.d[b..b + k]);
            u64::from_le_bytes(t)
        };
        (w >> (off & 7)) & ((1u64 << n) - 1)
    }
    #[inline]
    fn read(&mut self, n: u32) -> u64 {
        self.left -= n as isize;
        self.at(self.left, n)
    }
}

// ── FSE tables ──

#[derive(Clone, Default)]
struct Fse {
    log: u32,
    /// Kept so a restart point can store the table compactly. Empty = no table yet.
    norm: Vec<i16>,
    /// (symbol, bits to read, base of the next state)
    t: Vec<(u8, u8, u16)>,
}

impl Fse {
    fn build(log: u32, norm: Vec<i16>) -> Res<Fse> {
        let size = 1usize << log;
        let mut t = vec![(0u8, 0u8, 0u16); size];
        let mut next = vec![0u32; norm.len()];
        let mut high = size;
        for (s, &n) in norm.iter().enumerate() {
            if n == -1 {
                high = high.checked_sub(1).ok_or_else(dmg)?;
                t[high].0 = s as u8;
                next[s] = 1;
            } else {
                next[s] = n as u32;
            }
        }
        let step = (size >> 1) + (size >> 3) + 3;
        let mut pos = 0;
        for (s, &n) in norm.iter().enumerate() {
            for _ in 0..n.max(0) {
                t[pos].0 = s as u8;
                loop {
                    pos = (pos + step) & (size - 1);
                    if pos < high || high == 0 {
                        break;
                    }
                }
            }
        }
        if pos != 0 {
            return Err(dmg());
        }
        for e in t.iter_mut() {
            let x = next[e.0 as usize];
            next[e.0 as usize] += 1;
            let nb = log.checked_sub(hibit(x.max(1))).ok_or_else(dmg)?;
            e.1 = nb as u8;
            e.2 = ((x << nb) as usize).checked_sub(size).ok_or_else(dmg)? as u16;
        }
        Ok(Fse { log, norm, t })
    }
    /// A table that always gives one symbol (stored as a single count with log 0).
    fn single(sym: u8) -> Fse {
        let mut norm = vec![0i16; sym as usize + 1];
        norm[sym as usize] = 1;
        Fse { log: 0, norm, t: vec![(sym, 0, 0)] }
    }
    /// Reads a table description; returns the table and the bytes used.
    fn read(d: &[u8], max_log: u32, max_sym: usize) -> Res<(Fse, usize)> {
        let mut bit = 0usize;
        let mut get = |n: u32, bit: &mut usize| -> Res<u32> {
            let mut v = 0u32;
            for i in 0..n as usize {
                let b = *bit + i;
                // Bits past the end read as zero here; the size check below catches a real overrun.
                v |= ((d.get(b >> 3).copied().unwrap_or(0) as u32 >> (b & 7)) & 1) << i;
            }
            *bit += n as usize;
            Ok(v)
        };
        let log = get(4, &mut bit)? + 5;
        if log > max_log {
            return Err(dmg());
        }
        let mut left = 1i32 << log;
        let mut norm = Vec::new();
        while left > 0 {
            if norm.len() > max_sym || bit > d.len() * 8 {
                return Err(dmg());
            }
            let n = hibit(left as u32 + 1) + 1;
            let mut v = get(n, &mut bit)?;
            let low = (1u32 << (n - 1)) - 1;
            let thr = (1u32 << n) - 1 - (left as u32 + 1);
            if v & low < thr {
                bit -= 1;
                v &= low;
            } else if v > low {
                v -= thr;
            }
            let p = v as i32 - 1;
            left -= p.abs();
            norm.push(p as i16);
            if p == 0 {
                loop {
                    let r = get(2, &mut bit)?;
                    norm.resize(norm.len() + r as usize, 0);
                    if r != 3 || norm.len() > max_sym + 1 {
                        break;
                    }
                }
            }
        }
        let used = bit.div_ceil(8);
        if left != 0 || norm.len() > max_sym + 1 || used > d.len() {
            return Err(dmg());
        }
        Ok((Fse::build(log, norm)?, used))
    }
    fn save(&self, w: &mut ser::W) {
        w.u8(self.log as u8).u64(self.norm.len() as u64);
        for &n in &self.norm {
            w.u32(n as i32 as u32);
        }
    }
    fn load(r: &mut ser::R) -> Res<Fse> {
        let log = r.u8()? as u32;
        let n = r.u64()? as usize;
        let mut norm = Vec::new();
        for _ in 0..n {
            norm.push(r.u32()? as i32 as i16);
        }
        if norm.is_empty() {
            Ok(Fse::default())
        } else if log == 0 {
            Ok(Fse::single((n - 1) as u8))
        } else {
            Fse::build(log, norm)
        }
    }
}

// ── Huffman table for literals ──

#[derive(Clone, Default)]
struct Huf {
    bits: u32,
    weights: Vec<u8>,
    t: Vec<(u8, u8)>,
}

impl Huf {
    /// `weights` without the implied last one.
    fn build(weights: Vec<u8>) -> Res<Huf> {
        let sum: u32 = weights.iter().map(|&w| if w > 0 { 1u32 << (w - 1) } else { 0 }).sum();
        if sum == 0 || weights.len() > 255 {
            return Err(dmg());
        }
        let bits = hibit(sum) + 1;
        let rest = (1u32 << bits) - sum;
        if bits > 11 || !rest.is_power_of_two() {
            return Err(dmg());
        }
        let mut all = weights.clone();
        all.push(hibit(rest) as u8 + 1);
        let mut t = Vec::with_capacity(1 << bits);
        for w in 1..=bits as u8 {
            for (s, &x) in all.iter().enumerate() {
                if x == w {
                    t.resize(t.len() + (1usize << (w - 1)), (s as u8, (bits + 1) as u8 - w));
                }
            }
        }
        if t.len() != 1 << bits {
            return Err(dmg());
        }
        Ok(Huf { bits, weights, t })
    }
    fn read(d: &[u8]) -> Res<(Huf, usize)> {
        let h = *d.first().ok_or_else(dmg)? as usize;
        if h >= 128 {
            let n = h - 127;
            let b = d.get(1..1 + n.div_ceil(2)).ok_or_else(dmg)?;
            let w = (0..n).map(|i| if i & 1 == 0 { b[i / 2] >> 4 } else { b[i / 2] & 15 }).collect::<Vec<_>>();
            if w.iter().any(|&x| x > 11) {
                return Err(dmg());
            }
            return Ok((Huf::build(w)?, 1 + n.div_ceil(2)));
        }
        let d = d.get(1..1 + h).ok_or_else(dmg)?;
        let (f, used) = Fse::read(d, 6, 255)?;
        let mut r = Rev::new(&d[used..])?;
        let (mut a, mut b) = (r.read(f.log) as usize, r.read(f.log) as usize);
        if r.left < 0 {
            return Err(dmg());
        }
        let mut w = Vec::new();
        loop {
            // Two states take turns; the bits run out in the middle of one's update.
            let (s, nb, base) = f.t[a];
            w.push(s);
            if (r.left as i64) < nb as i64 {
                w.push(f.t[b].0);
                break;
            }
            a = base as usize + r.read(nb as u32) as usize;
            std::mem::swap(&mut a, &mut b);
            if w.len() > 255 {
                return Err(dmg());
            }
        }
        if w.iter().any(|&x| x > 11) {
            return Err(dmg());
        }
        Ok((Huf::build(w)?, 1 + h))
    }
    fn decode(&self, d: &[u8], n: usize, out: &mut Vec<u8>) -> Res<()> {
        let mut r = Rev::new(d)?;
        for _ in 0..n {
            let (s, nb) = self.t[r.at(r.left - self.bits as isize, self.bits) as usize];
            r.left -= nb as isize;
            out.push(s);
        }
        if r.left != 0 {
            return Err(dmg());
        }
        Ok(())
    }
}

// ── Sequence codes ──

#[rustfmt::skip]
const LL: [(u32, u8); 36] = [
    (0,0),(1,0),(2,0),(3,0),(4,0),(5,0),(6,0),(7,0),(8,0),(9,0),(10,0),(11,0),(12,0),(13,0),(14,0),(15,0),
    (16,1),(18,1),(20,1),(22,1),(24,2),(28,2),(32,3),(40,3),(48,4),(64,6),(128,7),(256,8),(512,9),(1024,10),
    (2048,11),(4096,12),(8192,13),(16384,14),(32768,15),(65536,16),
];
#[rustfmt::skip]
const ML: [(u32, u8); 53] = [
    (3,0),(4,0),(5,0),(6,0),(7,0),(8,0),(9,0),(10,0),(11,0),(12,0),(13,0),(14,0),(15,0),(16,0),(17,0),(18,0),
    (19,0),(20,0),(21,0),(22,0),(23,0),(24,0),(25,0),(26,0),(27,0),(28,0),(29,0),(30,0),(31,0),(32,0),(33,0),(34,0),
    (35,1),(37,1),(39,1),(41,1),(43,2),(47,2),(51,3),(59,3),(67,4),(83,4),(99,5),(131,7),(259,8),(515,9),(1027,10),
    (2051,11),(4099,12),(8195,13),(16387,14),(32771,15),(65539,16),
];
#[rustfmt::skip]
const LL_DEF: [i16; 36] = [4,3,2,2,2,2,2,2,2,2,2,2,2,1,1,1,2,2,2,2,2,2,2,2,2,3,2,1,1,1,1,1,-1,-1,-1,-1];
#[rustfmt::skip]
const ML_DEF: [i16; 53] = [1,4,3,2,2,2,2,2,2,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,-1,-1,-1,-1,-1,-1,-1];
#[rustfmt::skip]
const OF_DEF: [i16; 29] = [1,1,1,1,1,1,2,2,2,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,-1,-1,-1,-1,-1];

pub struct Zstd {
    in_frame: bool,
    frames: u64,
    window: usize,
    checksum: bool,
    size: Option<u64>,
    done: u64,
    sum: Xxh64,
    huf: Huf,
    ll: Fse,
    of: Fse,
    ml: Fse,
    reps: [usize; 3],
    hist: Vec<u8>,
}

impl Zstd {
    pub fn new() -> Zstd {
        Zstd {
            in_frame: false,
            frames: 0,
            window: 0,
            checksum: false,
            size: None,
            done: 0,
            sum: Xxh64::new(),
            huf: Huf::default(),
            ll: Fse::default(),
            of: Fse::default(),
            ml: Fse::default(),
            reps: [1, 4, 8],
            hist: Vec::new(),
        }
    }

    pub fn load(b: &[u8]) -> Res<Zstd> {
        let mut r = ser::R::new(b);
        let mut z = Zstd::new();
        z.in_frame = r.u8()? == 1;
        z.frames = r.u64()?;
        z.window = r.u64()? as usize;
        z.checksum = r.u8()? == 1;
        let has = r.u8()? == 1;
        let s = r.u64()?;
        z.size = has.then_some(s);
        z.done = r.u64()?;
        z.sum = Xxh64::load(&mut r)?;
        let w = r.bytes()?;
        if !w.is_empty() {
            z.huf = Huf::build(w)?;
        }
        z.ll = Fse::load(&mut r)?;
        z.of = Fse::load(&mut r)?;
        z.ml = Fse::load(&mut r)?;
        for x in z.reps.iter_mut() {
            *x = r.u64()? as usize;
        }
        z.hist = r.bytes()?;
        Ok(z)
    }

    /// Unpacked size stated by a frame header at the start of `h`.
    pub fn stated_size(h: &[u8]) -> Option<u64> {
        if h.len() < 18 || h[..4] != MAGIC.to_le_bytes() {
            return None;
        }
        Self::header(&h[4..]).ok().and_then(|x| x.1)
    }

    /// (window, content size, checksum flag, bytes used) of a frame header after its magic.
    fn header(h: &[u8]) -> Res<(u64, Option<u64>, bool, usize)> {
        let d = *h.first().ok_or_else(dmg)?;
        let single = d & 0x20 != 0;
        if d & 8 != 0 {
            return Err(dmg());
        }
        let mut p = 1;
        let mut window = 0u64;
        if !single {
            let b = *h.get(p).ok_or_else(dmg)? as u64;
            p += 1;
            let base = 1u64 << (10 + (b >> 3));
            window = base + base / 8 * (b & 7);
        }
        let mut dict = 0u64;
        for i in 0..[0, 1, 2, 4][(d & 3) as usize] {
            dict |= (*h.get(p).ok_or_else(dmg)? as u64) << (8 * i);
            p += 1;
        }
        if dict != 0 {
            return Err(Error::new(Kind::Unsupported, "this .zst needs an external dictionary"));
        }
        let n = match d >> 6 {
            0 => single as usize,
            1 => 2,
            2 => 4,
            _ => 8,
        };
        let mut size = None;
        if n > 0 {
            let mut v = 0u64;
            for i in 0..n {
                v |= (*h.get(p).ok_or_else(dmg)? as u64) << (8 * i);
                p += 1;
            }
            if n == 2 {
                v += 256;
            }
            size = Some(v);
            if single {
                window = v;
            }
        }
        Ok((window, size, d & 4 != 0, p))
    }

    fn begin(&mut self, src: &mut Src) -> Res<bool> {
        if src.left() < 4 {
            return if self.frames > 0 { Ok(false) } else { Err(dmg()) };
        }
        let h = src.peek(18)?;
        let m = u32::from_le_bytes(h[..4].try_into().unwrap());
        if m & 0xFFFF_FFF0 == 0x184D_2A50 {
            src.bytes(4)?;
            let mut n = src.le32()? as usize;
            while n > 0 {
                let k = n.min(1 << 20);
                src.bytes(k)?;
                n -= k;
            }
            return Ok(true);
        }
        if m != MAGIC {
            return if self.frames > 0 { Ok(false) } else { Err(dmg()) };
        }
        let (window, size, checksum, used) = Self::header(&h[4..])?;
        if window > MAX_WINDOW {
            return Err(Error::new(
                Kind::Unsupported,
                format!("this .zst needs {} of memory to unpack; unpack it normally", human(window)),
            ));
        }
        src.bytes(4 + used)?;
        let frames = self.frames;
        *self = Zstd::new();
        self.frames = frames;
        self.in_frame = true;
        self.window = window as usize;
        self.size = size;
        self.checksum = checksum;
        Ok(true)
    }

    fn literals(&mut self, d: &[u8]) -> Res<(Vec<u8>, usize)> {
        let b0 = *d.first().ok_or_else(dmg)? as usize;
        let sf = b0 >> 2 & 3;
        let get = |n: usize| -> Res<usize> { Ok(d.get(..n).ok_or_else(dmg)?.iter().rev().fold(0usize, |a, &b| a << 8 | b as usize)) };
        if b0 & 3 < 2 {
            let (n, h) = match sf {
                0 | 2 => (b0 >> 3, 1),
                1 => (get(2)? >> 4, 2),
                _ => (get(3)? >> 4, 3),
            };
            if n > MAX_BLOCK {
                return Err(dmg());
            }
            return if b0 & 3 == 0 {
                Ok((d.get(h..h + n).ok_or_else(dmg)?.to_vec(), h + n))
            } else {
                Ok((vec![*d.get(h).ok_or_else(dmg)?; n], h + 1))
            };
        }
        let (h, w) = [(3, 10), (3, 10), (4, 14), (5, 18)][sf];
        let v = get(h)? >> 4;
        let (n, c) = (v & ((1 << w) - 1), v >> w);
        let mut b = d.get(h..h + c).ok_or_else(dmg)?;
        if n > MAX_BLOCK {
            return Err(dmg());
        }
        if b0 & 3 == 2 {
            let (t, used) = Huf::read(b)?;
            self.huf = t;
            b = &b[used..];
        } else if self.huf.t.is_empty() {
            return Err(dmg());
        }
        let mut out = Vec::with_capacity(n);
        if sf == 0 {
            self.huf.decode(b, n, &mut out)?;
        } else {
            if b.len() < 6 {
                return Err(dmg());
            }
            let s = |i: usize| b[i] as usize | (b[i + 1] as usize) << 8;
            let (a1, a2, a3) = (s(0), s(2), s(4));
            let b = &b[6..];
            let each = n.div_ceil(4);
            let last = n.checked_sub(each * 3).ok_or_else(dmg)?;
            if a1 + a2 + a3 > b.len() {
                return Err(dmg());
            }
            self.huf.decode(&b[..a1], each, &mut out)?;
            self.huf.decode(&b[a1..a1 + a2], each, &mut out)?;
            self.huf.decode(&b[a1 + a2..a1 + a2 + a3], each, &mut out)?;
            self.huf.decode(&b[a1 + a2 + a3..], last, &mut out)?;
        }
        Ok((out, h + c))
    }

    fn compressed(&mut self, d: &[u8]) -> Res<()> {
        let (lits, mut p) = self.literals(d)?;
        let b0 = *d.get(p).ok_or_else(dmg)? as usize;
        p += 1;
        let nseq = if b0 < 128 {
            b0
        } else if b0 < 255 {
            p += 1;
            (b0 - 128) << 8 | *d.get(p - 1).ok_or_else(dmg)? as usize
        } else {
            p += 2;
            (*d.get(p - 2).ok_or_else(dmg)? as usize | (*d.get(p - 1).ok_or_else(dmg)? as usize) << 8) + 0x7F00
        };
        let start = self.hist.len();
        if nseq == 0 {
            if p != d.len() {
                return Err(dmg());
            }
            self.hist.extend_from_slice(&lits);
            return Ok(());
        }
        let modes = *d.get(p).ok_or_else(dmg)?;
        p += 1;
        fn table(t: &mut Fse, mode: u8, d: &[u8], p: &mut usize, def: &[i16], def_log: u32, max_log: u32, max_sym: usize) -> Res<()> {
            match mode & 3 {
                0 => *t = Fse::build(def_log, def.to_vec())?,
                1 => {
                    let s = *d.get(*p).ok_or_else(dmg)?;
                    if s as usize > max_sym {
                        return Err(dmg());
                    }
                    *p += 1;
                    *t = Fse::single(s);
                }
                2 => {
                    let (f, used) = Fse::read(d.get(*p..).ok_or_else(dmg)?, max_log, max_sym)?;
                    *p += used;
                    *t = f;
                }
                _ => {
                    if t.t.is_empty() {
                        return Err(dmg());
                    }
                }
            }
            Ok(())
        }
        table(&mut self.ll, modes >> 6, d, &mut p, &LL_DEF, 6, 9, 35)?;
        table(&mut self.of, modes >> 4, d, &mut p, &OF_DEF, 5, 8, 31)?;
        table(&mut self.ml, modes >> 2, d, &mut p, &ML_DEF, 6, 9, 52)?;
        let mut r = Rev::new(d.get(p..).ok_or_else(dmg)?)?;
        let mut sl = r.read(self.ll.log) as usize;
        let mut so = r.read(self.of.log) as usize;
        let mut sm = r.read(self.ml.log) as usize;
        let mut lp = 0;
        for i in 0..nseq {
            let (lc, lnb, lbase) = self.ll.t[sl];
            let (oc, onb, obase) = self.of.t[so];
            let (mc, mnb, mbase) = self.ml.t[sm];
            let ov = (1usize << oc) + r.read(oc as u32) as usize;
            let (mb, mx) = ML[mc as usize];
            let mlen = mb as usize + r.read(mx as u32) as usize;
            let (lb, lx) = LL[lc as usize];
            let llen = lb as usize + r.read(lx as u32) as usize;
            if i + 1 < nseq {
                sl = lbase as usize + r.read(lnb as u32) as usize;
                sm = mbase as usize + r.read(mnb as u32) as usize;
                so = obase as usize + r.read(onb as u32) as usize;
            }
            if r.left < 0 {
                return Err(dmg());
            }
            let off = if ov > 3 {
                self.reps = [ov - 3, self.reps[0], self.reps[1]];
                ov - 3
            } else {
                match ov + (llen == 0) as usize {
                    1 => self.reps[0],
                    2 => {
                        self.reps.swap(0, 1);
                        self.reps[0]
                    }
                    k => {
                        let o = if k == 3 { self.reps[2] } else { self.reps[0].wrapping_sub(1) };
                        self.reps = [o, self.reps[0], self.reps[1]];
                        o
                    }
                }
            };
            self.hist.extend_from_slice(lits.get(lp..lp + llen).ok_or_else(dmg)?);
            lp += llen;
            if off == 0 || off > self.hist.len() || self.hist.len() + mlen > start + MAX_BLOCK {
                return Err(dmg());
            }
            copy_match(&mut self.hist, off, mlen);
        }
        if r.left != 0 {
            return Err(dmg());
        }
        self.hist.extend_from_slice(&lits[lp..]);
        if self.hist.len() > start + MAX_BLOCK {
            return Err(dmg());
        }
        Ok(())
    }
}

impl SeqDec for Zstd {
    fn step(&mut self, src: &mut Src, out: Out) -> Res<bool> {
        if !self.in_frame {
            return self.begin(src);
        }
        let h = src.bytes(3)?;
        let h = h[0] as usize | (h[1] as usize) << 8 | (h[2] as usize) << 16;
        let n = h >> 3;
        let from = self.hist.len();
        if n > MAX_BLOCK {
            return Err(dmg());
        }
        match h >> 1 & 3 {
            0 => self.hist.extend(src.bytes(n)?),
            1 => {
                let b = src.byte()?;
                self.hist.resize(from + n, b);
            }
            2 => {
                let d = src.bytes(n)?;
                self.compressed(&d)?;
            }
            _ => return Err(dmg()),
        }
        let new = &self.hist[from..];
        self.done += new.len() as u64;
        if self.checksum {
            self.sum.update(new);
        }
        out(new)?;
        trim_history(&mut self.hist, self.window, 1);
        if h & 1 == 1 {
            if self.checksum && src.le32()? != self.sum.value() as u32 {
                return Err(Error::new(Kind::Damaged, "Zstandard frame failed its check"));
            }
            if self.size.is_some_and(|s| s != self.done) {
                return Err(Error::new(Kind::Damaged, "Zstandard frame has the wrong size"));
            }
            self.in_frame = false;
            self.frames += 1;
            self.hist = Vec::new();
        }
        Ok(true)
    }
    fn save(&self, w: &mut ser::W) {
        w.u8(self.in_frame as u8).u64(self.frames).u64(self.window as u64).u8(self.checksum as u8);
        w.u8(self.size.is_some() as u8).u64(self.size.unwrap_or(0)).u64(self.done);
        self.sum.save(w);
        w.bytes(&self.huf.weights);
        self.ll.save(w);
        self.of.save(w);
        self.ml.save(w);
        for x in self.reps {
            w.u64(x as u64);
        }
        w.bytes(&self.hist[self.hist.len().saturating_sub(self.window)..]);
    }
    fn save_cost(&self) -> u64 {
        self.hist.len().min(self.window) as u64
    }
}
