//! What the front-to-back decoders (bzip2, Zstandard, LZ4, one-block xz) share: a byte source that
//! knows its position, the restart interface, and the checksums those formats use.

use crate::ser;
use crate::store::Store;
use crate::util::{Error, Kind, Res};

/// Sequential bytes of the archive with the absolute position of the next one.
pub struct Src<'a> {
    store: &'a Store,
    buf: Vec<u8>,
    bpos: usize,
    /// Archive offset just after `buf`.
    next: u64,
    end: u64,
}

impl<'a> Src<'a> {
    pub fn at(store: &'a Store, pos: u64) -> Src<'a> {
        Src { store, buf: Vec::new(), bpos: 0, next: pos, end: store.len() }
    }
    pub fn tell(&self) -> u64 {
        self.next - (self.buf.len() - self.bpos) as u64
    }
    pub fn left(&self) -> u64 {
        self.end - self.tell()
    }
    pub fn at_end(&self) -> bool {
        self.left() == 0
    }
    fn fill(&mut self) -> Res<()> {
        let n = (self.end - self.next).min(1 << 18) as usize;
        if n == 0 {
            return Err(Error::new(Kind::Damaged, "compressed data ends early"));
        }
        self.buf.resize(n, 0);
        self.store.read_at(self.next, &mut self.buf)?;
        self.next += n as u64;
        self.bpos = 0;
        Ok(())
    }
    #[inline]
    pub fn byte(&mut self) -> Res<u8> {
        if self.bpos == self.buf.len() {
            self.fill()?;
        }
        let b = self.buf[self.bpos];
        self.bpos += 1;
        Ok(b)
    }
    pub fn bytes(&mut self, n: usize) -> Res<Vec<u8>> {
        if n as u64 > self.left() {
            return Err(Error::new(Kind::Damaged, "compressed data ends early"));
        }
        let mut v = Vec::with_capacity(n);
        while v.len() < n {
            if self.bpos == self.buf.len() {
                self.fill()?;
            }
            let k = (n - v.len()).min(self.buf.len() - self.bpos);
            v.extend_from_slice(&self.buf[self.bpos..self.bpos + k]);
            self.bpos += k;
        }
        Ok(v)
    }
    pub fn le32(&mut self) -> Res<u32> {
        let mut v = 0;
        for i in 0..4 {
            v |= (self.byte()? as u32) << (8 * i);
        }
        Ok(v)
    }
    /// The next bytes without taking them (fewer at the end of the archive).
    pub fn peek(&self, n: usize) -> Res<Vec<u8>> {
        self.store.read_vec(self.tell(), n.min(self.left() as usize))
    }
}

pub type Out<'a> = &'a mut dyn FnMut(&[u8]) -> Res<()>;

/// A decoder that works in steps and can continue later from the end of any step.
pub trait SeqDec {
    /// Decodes the next part (a header, a block, a chunk). False when the data has ended cleanly.
    fn step(&mut self, src: &mut Src, out: Out) -> Res<bool>;
    /// Bit position the next step starts at.
    fn bit_pos(&self, src: &Src) -> u64 {
        src.tell() * 8
    }
    /// Everything needed to continue from `bit_pos` without the bytes before it.
    fn save(&self, w: &mut ser::W);
    /// Roughly how many bytes `save` writes.
    fn save_cost(&self) -> u64;
}

/// Drops the front of a history buffer so at least `window` bytes stay; `align` keeps positions
/// congruent. Returns how many bytes went.
pub fn trim_history(hist: &mut Vec<u8>, window: usize, align: usize) -> usize {
    // Moving the tail costs as much as it copies: only do it when at least that much goes away.
    let spare = window.max(1 << 20);
    if hist.len() < window + spare {
        return 0;
    }
    let cut = (hist.len() - window) / align * align;
    hist.drain(..cut);
    cut
}

// ── Checksums ──

const P32: [u32; 5] = [0x9E37_79B1, 0x85EB_CA77, 0xC2B2_AE3D, 0x27D4_EB2F, 0x1656_67B1];

/// xxHash32, seed 0 (LZ4 frames).
pub struct Xxh32 {
    v: [u32; 4],
    buf: Vec<u8>,
    total: u64,
}

impl Xxh32 {
    pub fn new() -> Xxh32 {
        Xxh32 { v: [P32[0].wrapping_add(P32[1]), P32[1], 0, 0u32.wrapping_sub(P32[0])], buf: Vec::new(), total: 0 }
    }
    fn stripe(v: &mut [u32; 4], s: &[u8]) {
        for k in 0..4 {
            let x = u32::from_le_bytes(s[k * 4..k * 4 + 4].try_into().unwrap());
            v[k] = v[k].wrapping_add(x.wrapping_mul(P32[1])).rotate_left(13).wrapping_mul(P32[0]);
        }
    }
    pub fn update(&mut self, mut d: &[u8]) {
        self.total += d.len() as u64;
        if !self.buf.is_empty() {
            let n = (16 - self.buf.len()).min(d.len());
            self.buf.extend_from_slice(&d[..n]);
            d = &d[n..];
            if self.buf.len() < 16 {
                return;
            }
            Self::stripe(&mut self.v, &self.buf);
            self.buf.clear();
        }
        let mut c = d.chunks_exact(16);
        for s in &mut c {
            Self::stripe(&mut self.v, s);
        }
        self.buf.extend_from_slice(c.remainder());
    }
    pub fn value(&self) -> u32 {
        let v = &self.v;
        let mut h = if self.total >= 16 {
            v[0].rotate_left(1).wrapping_add(v[1].rotate_left(7)).wrapping_add(v[2].rotate_left(12)).wrapping_add(v[3].rotate_left(18))
        } else {
            P32[4]
        };
        h = h.wrapping_add(self.total as u32);
        let mut c = self.buf.chunks_exact(4);
        for s in &mut c {
            h = h.wrapping_add(u32::from_le_bytes(s.try_into().unwrap()).wrapping_mul(P32[2])).rotate_left(17).wrapping_mul(P32[3]);
        }
        for &b in c.remainder() {
            h = h.wrapping_add((b as u32).wrapping_mul(P32[4])).rotate_left(11).wrapping_mul(P32[0]);
        }
        h = (h ^ (h >> 15)).wrapping_mul(P32[1]);
        h = (h ^ (h >> 13)).wrapping_mul(P32[2]);
        h ^ (h >> 16)
    }
    pub fn save(&self, w: &mut ser::W) {
        for x in self.v {
            w.u32(x);
        }
        w.bytes(&self.buf).u64(self.total);
    }
    pub fn load(r: &mut ser::R) -> Res<Xxh32> {
        Ok(Xxh32 { v: [r.u32()?, r.u32()?, r.u32()?, r.u32()?], buf: r.bytes()?, total: r.u64()? })
    }
}

pub fn xxh32(d: &[u8]) -> u32 {
    let mut h = Xxh32::new();
    h.update(d);
    h.value()
}

const P64: [u64; 5] = [0x9E37_79B1_85EB_CA87, 0xC2B2_AE3D_27D4_EB4F, 0x1656_67B1_9E37_79F9, 0x85EB_CA77_C2B2_AE63, 0x27D4_EB2F_1656_67C5];

/// xxHash64, seed 0 (Zstandard frames).
pub struct Xxh64 {
    v: [u64; 4],
    buf: Vec<u8>,
    total: u64,
}

impl Xxh64 {
    pub fn new() -> Xxh64 {
        Xxh64 { v: [P64[0].wrapping_add(P64[1]), P64[1], 0, 0u64.wrapping_sub(P64[0])], buf: Vec::new(), total: 0 }
    }
    #[inline]
    fn round(acc: u64, x: u64) -> u64 {
        acc.wrapping_add(x.wrapping_mul(P64[1])).rotate_left(31).wrapping_mul(P64[0])
    }
    fn stripe(v: &mut [u64; 4], s: &[u8]) {
        for k in 0..4 {
            v[k] = Self::round(v[k], u64::from_le_bytes(s[k * 8..k * 8 + 8].try_into().unwrap()));
        }
    }
    pub fn update(&mut self, mut d: &[u8]) {
        self.total += d.len() as u64;
        if !self.buf.is_empty() {
            let n = (32 - self.buf.len()).min(d.len());
            self.buf.extend_from_slice(&d[..n]);
            d = &d[n..];
            if self.buf.len() < 32 {
                return;
            }
            Self::stripe(&mut self.v, &self.buf);
            self.buf.clear();
        }
        let mut c = d.chunks_exact(32);
        for s in &mut c {
            Self::stripe(&mut self.v, s);
        }
        self.buf.extend_from_slice(c.remainder());
    }
    pub fn value(&self) -> u64 {
        let v = &self.v;
        let mut h = if self.total >= 32 {
            let mut h = v[0].rotate_left(1).wrapping_add(v[1].rotate_left(7)).wrapping_add(v[2].rotate_left(12)).wrapping_add(v[3].rotate_left(18));
            for x in v {
                h = (h ^ Self::round(0, *x)).wrapping_mul(P64[0]).wrapping_add(P64[3]);
            }
            h
        } else {
            P64[4]
        };
        h = h.wrapping_add(self.total);
        let mut d = &self.buf[..];
        while d.len() >= 8 {
            h = (h ^ Self::round(0, u64::from_le_bytes(d[..8].try_into().unwrap()))).rotate_left(27).wrapping_mul(P64[0]).wrapping_add(P64[3]);
            d = &d[8..];
        }
        if d.len() >= 4 {
            h = (h ^ (u32::from_le_bytes(d[..4].try_into().unwrap()) as u64).wrapping_mul(P64[0])).rotate_left(23).wrapping_mul(P64[1]).wrapping_add(P64[2]);
            d = &d[4..];
        }
        for &b in d {
            h = (h ^ (b as u64).wrapping_mul(P64[4])).rotate_left(11).wrapping_mul(P64[0]);
        }
        h = (h ^ (h >> 33)).wrapping_mul(P64[1]);
        h = (h ^ (h >> 29)).wrapping_mul(P64[2]);
        h ^ (h >> 32)
    }
    pub fn save(&self, w: &mut ser::W) {
        for x in self.v {
            w.u64(x);
        }
        w.bytes(&self.buf).u64(self.total);
    }
    pub fn load(r: &mut ser::R) -> Res<Xxh64> {
        Ok(Xxh64 { v: [r.u64()?, r.u64()?, r.u64()?, r.u64()?], buf: r.bytes()?, total: r.u64()? })
    }
}

const fn crc64_table() -> [u64; 256] {
    let mut t = [0u64; 256];
    let mut i = 0;
    while i < 256 {
        let mut c = i as u64;
        let mut k = 0;
        while k < 8 {
            c = if c & 1 != 0 { (c >> 1) ^ 0xC96C_5795_D787_0F42 } else { c >> 1 };
            k += 1;
        }
        t[i] = c;
        i += 1;
    }
    t
}
static CRC64: [u64; 256] = crc64_table();

/// CRC-64 as xz uses it; `raw` starts at !0 and is inverted at the end.
pub fn crc64_update(raw: u64, data: &[u8]) -> u64 {
    data.iter().fold(raw, |c, &b| (c >> 8) ^ CRC64[((c ^ b as u64) & 0xFF) as usize])
}

/// SHA-256 (xz --check=sha256).
pub struct Sha256 {
    h: [u32; 8],
    buf: Vec<u8>,
    total: u64,
}

const K: [u32; 64] = [
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5, 0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3,
    0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174, 0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967, 0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13,
    0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85, 0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3, 0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208,
    0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
];

impl Sha256 {
    pub fn new() -> Sha256 {
        Sha256 {
            h: [0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19],
            buf: Vec::new(),
            total: 0,
        }
    }
    fn block(h: &mut [u32; 8], b: &[u8]) {
        let mut w = [0u32; 64];
        for i in 0..16 {
            w[i] = u32::from_be_bytes(b[i * 4..i * 4 + 4].try_into().unwrap());
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16].wrapping_add(s0).wrapping_add(w[i - 7]).wrapping_add(s1);
        }
        let mut s = *h;
        for i in 0..64 {
            let e = s[4];
            let t1 = s[7]
                .wrapping_add(e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25))
                .wrapping_add((e & s[5]) ^ (!e & s[6]))
                .wrapping_add(K[i])
                .wrapping_add(w[i]);
            let a = s[0];
            let t2 = (a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22)).wrapping_add((a & s[1]) ^ (a & s[2]) ^ (s[1] & s[2]));
            s = [t1.wrapping_add(t2), s[0], s[1], s[2], s[3].wrapping_add(t1), s[4], s[5], s[6]];
        }
        for i in 0..8 {
            h[i] = h[i].wrapping_add(s[i]);
        }
    }
    pub fn update(&mut self, mut d: &[u8]) {
        self.total += d.len() as u64;
        if !self.buf.is_empty() {
            let n = (64 - self.buf.len()).min(d.len());
            self.buf.extend_from_slice(&d[..n]);
            d = &d[n..];
            if self.buf.len() < 64 {
                return;
            }
            Self::block(&mut self.h, &self.buf);
            self.buf.clear();
        }
        let mut c = d.chunks_exact(64);
        for b in &mut c {
            Self::block(&mut self.h, b);
        }
        self.buf.extend_from_slice(c.remainder());
    }
    pub fn value(&self) -> [u8; 32] {
        let mut h = self.h;
        let mut t = self.buf.clone();
        t.push(0x80);
        while t.len() % 64 != 56 {
            t.push(0);
        }
        t.extend_from_slice(&(self.total * 8).to_be_bytes());
        for b in t.chunks_exact(64) {
            Self::block(&mut h, b);
        }
        let mut o = [0u8; 32];
        for i in 0..8 {
            o[i * 4..i * 4 + 4].copy_from_slice(&h[i].to_be_bytes());
        }
        o
    }
    pub fn save(&self, w: &mut ser::W) {
        for x in self.h {
            w.u32(x);
        }
        w.bytes(&self.buf).u64(self.total);
    }
    pub fn load(r: &mut ser::R) -> Res<Sha256> {
        let mut s = Sha256::new();
        for x in s.h.iter_mut() {
            *x = r.u32()?;
        }
        s.buf = r.bytes()?;
        s.total = r.u64()?;
        Ok(s)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn known_sums() {
        assert_eq!(xxh32(b""), 0x02CC_5D05);
        assert_eq!(xxh32(b"abc"), 0x32D1_53FF);
        let mut x = Xxh64::new();
        assert_eq!(x.value(), 0xEF46_DB37_51D8_E999);
        x.update(b"abc");
        assert_eq!(x.value(), 0x44BC_2CF5_AD77_0999);
        assert_eq!(!crc64_update(!0, b"123456789"), 0x995D_C9BB_DF19_39FA);
        let mut s = Sha256::new();
        s.update(b"abc");
        assert_eq!(s.value()[..4], [0xba, 0x78, 0x16, 0xbf]);
    }

    #[test]
    fn sums_dont_depend_on_the_split() {
        let d: Vec<u8> = (0..5000u32).map(|i| (i * 7 + i / 13) as u8).collect();
        let (mut a, mut b, mut c) = (Xxh32::new(), Xxh64::new(), Sha256::new());
        a.update(&d);
        b.update(&d);
        c.update(&d);
        for step in [1usize, 3, 17, 31, 64, 100] {
            let (mut a2, mut b2, mut c2) = (Xxh32::new(), Xxh64::new(), Sha256::new());
            for p in d.chunks(step) {
                a2.update(p);
                b2.update(p);
                c2.update(p);
                let mut w = ser::W::default();
                a2.save(&mut w);
                b2.save(&mut w);
                c2.save(&mut w);
                let mut r = ser::R::new(&w.0);
                a2 = Xxh32::load(&mut r).unwrap();
                b2 = Xxh64::load(&mut r).unwrap();
                c2 = Sha256::load(&mut r).unwrap();
            }
            assert_eq!((a.value(), b.value(), c.value()), (a2.value(), b2.value(), c2.value()));
        }
    }
}
