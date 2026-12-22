//! bzip2 decoder, written for BFE. Every block stands alone, so any block start is a restart point.

use crate::ser;
use crate::seq::{Out, SeqDec, Src};
use crate::util::{Error, Kind, Res};

const BLOCK: u64 = 0x3141_5926_5359;
const END: u64 = 0x1772_4538_5090;

const fn crc_table() -> [u32; 256] {
    let mut t = [0u32; 256];
    let mut i = 0;
    while i < 256 {
        let mut c = (i as u32) << 24;
        let mut k = 0;
        while k < 8 {
            c = if c & 0x8000_0000 != 0 { (c << 1) ^ 0x04C1_1DB7 } else { c << 1 };
            k += 1;
        }
        t[i] = c;
        i += 1;
    }
    t
}
static CRC: [u32; 256] = crc_table();

fn dmg() -> Error {
    Error::new(Kind::Damaged, "bzip2 data is damaged")
}

pub struct Bz2 {
    /// Block size of the stream being read (100k units); 0 between streams.
    level: u32,
    streams: u64,
    comb: u32,
    bitbuf: u64,
    bitcnt: u32,
}

struct Table {
    /// First-level lookup: symbol << 5 | length, 0 = longer than FAST bits.
    fast: Vec<u16>,
    limit: [i32; 22],
    base: [i32; 22],
    perm: Vec<u16>,
    max: u32,
}
const FAST: u32 = 10;

impl Table {
    fn new(lens: &[u8]) -> Res<Table> {
        let max = *lens.iter().max().unwrap() as u32;
        let mut perm = Vec::with_capacity(lens.len());
        let mut count = [0i32; 22];
        for l in 1..=20u8 {
            for (s, &x) in lens.iter().enumerate() {
                if x == l {
                    perm.push(s as u16);
                    count[l as usize] += 1;
                }
            }
        }
        let mut limit = [-1i32; 22];
        let mut base = [0i32; 22];
        let mut code = 0i32;
        let mut idx = 0i32;
        let mut fast = vec![0u16; 1 << FAST];
        for l in 1..=20usize {
            base[l] = idx - code;
            for _ in 0..count[l] {
                if code >= 1 << l {
                    return Err(dmg());
                }
                if l as u32 <= FAST {
                    let sh = FAST - l as u32;
                    let e = perm[idx as usize] << 5 | l as u16;
                    fast[(code as usize) << sh..((code as usize) + 1) << sh].fill(e);
                }
                code += 1;
                idx += 1;
            }
            limit[l] = code - 1;
            code <<= 1;
        }
        Ok(Table { fast, limit, base, perm, max })
    }
}

impl Bz2 {
    pub fn new() -> Bz2 {
        Bz2 { level: 0, streams: 0, comb: 0, bitbuf: 0, bitcnt: 0 }
    }

    /// Continues at `bit` (`src` must start at byte `bit / 8`).
    pub fn load(b: &[u8], bit: u64, src: &mut Src) -> Res<Bz2> {
        let mut r = ser::R::new(b);
        let mut z = Bz2 { level: r.u32()?, streams: r.u64()?, comb: r.u32()?, bitbuf: 0, bitcnt: 0 };
        if bit & 7 != 0 {
            z.bits(src, (bit & 7) as u32)?;
        }
        Ok(z)
    }

    #[inline]
    fn need(&mut self, src: &mut Src, n: u32) -> Res<()> {
        while self.bitcnt < n {
            self.bitbuf = self.bitbuf << 8 | src.byte()? as u64;
            self.bitcnt += 8;
        }
        Ok(())
    }
    #[inline]
    fn bits(&mut self, src: &mut Src, n: u32) -> Res<u32> {
        self.need(src, n)?;
        self.bitcnt -= n;
        Ok((self.bitbuf >> self.bitcnt) as u32 & ((1u64 << n) - 1) as u32)
    }

    #[inline]
    fn sym(&mut self, src: &mut Src, t: &Table) -> Res<usize> {
        // A block is always followed by a 48-bit marker and a checksum: 20 bits are always there.
        self.need(src, 20)?;
        let e = t.fast[(self.bitbuf >> (self.bitcnt - FAST)) as usize & ((1 << FAST) - 1)];
        if e != 0 {
            self.bitcnt -= (e & 31) as u32;
            return Ok((e >> 5) as usize);
        }
        for l in FAST + 1..=t.max.min(20) {
            let code = (self.bitbuf >> (self.bitcnt - l)) as i32 & ((1 << l) - 1);
            if code <= t.limit[l as usize] {
                self.bitcnt -= l;
                let i = code + t.base[l as usize];
                return t.perm.get(i as usize).map(|&s| s as usize).ok_or_else(dmg);
            }
        }
        Err(dmg())
    }

    fn block(&mut self, src: &mut Src, out: Out) -> Res<()> {
        let want = self.bits(src, 32)?;
        if self.bits(src, 1)? != 0 {
            return Err(Error::new(Kind::Unsupported, "this .bz2 comes from a very old bzip2 (randomised blocks)"));
        }
        let orig = self.bits(src, 24)? as usize;
        let groups = self.bits(src, 16)?;
        let mut mtf = Vec::with_capacity(256);
        for g in 0..16u32 {
            if groups & (0x8000 >> g) != 0 {
                let m = self.bits(src, 16)?;
                for k in 0..16u32 {
                    if m & (0x8000 >> k) != 0 {
                        mtf.push((g * 16 + k) as u8);
                    }
                }
            }
        }
        if mtf.is_empty() {
            return Err(dmg());
        }
        let alpha = mtf.len() + 2;
        let ntab = self.bits(src, 3)? as usize;
        let nsel = self.bits(src, 15)? as usize;
        if !(2..=6).contains(&ntab) || nsel == 0 {
            return Err(dmg());
        }
        let mut order: Vec<u8> = (0..ntab as u8).collect();
        let mut sel = Vec::with_capacity(nsel);
        for _ in 0..nsel {
            let mut j = 0;
            while self.bits(src, 1)? == 1 {
                j += 1;
                if j >= ntab {
                    return Err(dmg());
                }
            }
            let t = order.remove(j);
            order.insert(0, t);
            sel.push(t);
        }
        let mut tables = Vec::with_capacity(ntab);
        for _ in 0..ntab {
            let mut l = self.bits(src, 5)? as i32;
            let mut lens = vec![0u8; alpha];
            for x in lens.iter_mut() {
                loop {
                    if !(1..=20).contains(&l) {
                        return Err(dmg());
                    }
                    if self.bits(src, 1)? == 0 {
                        break;
                    }
                    l += if self.bits(src, 1)? == 0 { 1 } else { -1 };
                }
                *x = l as u8;
            }
            tables.push(Table::new(&lens)?);
        }
        // Symbols → the sorted-rotation text (`tt`, low 8 bits), counting bytes on the way.
        let cap = self.level as usize * 100_000;
        let mut tt: Vec<u32> = Vec::with_capacity(cap);
        let mut count = [0u32; 256];
        let eob = alpha - 1;
        let (mut run, mut weight) = (0usize, 1usize);
        let mut gi = 0;
        'all: loop {
            let t = &tables[*sel.get(gi).ok_or_else(dmg)? as usize];
            gi += 1;
            for _ in 0..50 {
                let s = self.sym(src, t)?;
                if s < 2 {
                    run += weight << s;
                    weight <<= 1;
                    if run > cap {
                        return Err(dmg());
                    }
                    continue;
                }
                if run > 0 {
                    if tt.len() + run > cap {
                        return Err(dmg());
                    }
                    let b = mtf[0];
                    count[b as usize] += run as u32;
                    tt.resize(tt.len() + run, b as u32);
                    run = 0;
                    weight = 1;
                }
                if s == eob {
                    break 'all;
                }
                let b = mtf[s - 1];
                mtf.copy_within(0..s - 1, 1);
                mtf[0] = b;
                if tt.len() >= cap {
                    return Err(dmg());
                }
                count[b as usize] += 1;
                tt.push(b as u32);
            }
        }
        let n = tt.len();
        if n == 0 || orig >= n {
            return Err(dmg());
        }
        // Undo the sorting: link every byte to the one that follows it.
        let mut start = [0u32; 256];
        let mut sum = 0;
        for i in 0..256 {
            start[i] = sum;
            sum += count[i];
        }
        for i in 0..n {
            let b = (tt[i] & 0xFF) as usize;
            tt[start[b] as usize] |= (i as u32) << 8;
            start[b] += 1;
        }
        // Undo the first run-length step: four equal bytes are followed by a repeat count.
        let mut crc = !0u32;
        let mut buf: Vec<u8> = Vec::with_capacity((1 << 16) + 256);
        let mut p = tt[orig] >> 8;
        let (mut same, mut last) = (0, 256u32);
        for _ in 0..n {
            let e = tt[p as usize];
            let b = e & 0xFF;
            p = e >> 8;
            if same == 4 {
                for _ in 0..b {
                    crc = (crc << 8) ^ CRC[((crc >> 24) ^ last) as usize];
                }
                buf.resize(buf.len() + b as usize, last as u8);
                same = 0;
                last = 256;
            } else {
                same = if b == last { same + 1 } else { 1 };
                last = b;
                crc = (crc << 8) ^ CRC[((crc >> 24) ^ b) as usize];
                buf.push(b as u8);
            }
            if buf.len() >= 1 << 16 {
                out(&buf)?;
                buf.clear();
            }
        }
        out(&buf)?;
        if !crc != want {
            return Err(Error::new(Kind::Damaged, "bzip2 block failed its CRC check"));
        }
        self.comb = self.comb.rotate_left(1) ^ want;
        Ok(())
    }
}

impl SeqDec for Bz2 {
    fn step(&mut self, src: &mut Src, out: Out) -> Res<bool> {
        if self.level == 0 {
            if src.at_end() {
                return if self.streams > 0 { Ok(false) } else { Err(dmg()) };
            }
            let h = src.peek(4)?;
            if h.len() < 4 || &h[..3] != b"BZh" || !(b'1'..=b'9').contains(&h[3]) {
                // Padding or something else after the last stream: bzip2 ignores it too.
                return if self.streams > 0 { Ok(false) } else { Err(dmg()) };
            }
            src.bytes(4)?;
            self.level = (h[3] - b'0') as u32;
            self.comb = 0;
            return Ok(true);
        }
        let magic = (self.bits(src, 24)? as u64) << 24 | self.bits(src, 24)? as u64;
        match magic {
            BLOCK => self.block(src, out)?,
            END => {
                if self.bits(src, 32)? != self.comb {
                    return Err(Error::new(Kind::Damaged, "bzip2 stream failed its CRC check"));
                }
                self.bitcnt -= self.bitcnt % 8;
                // Whole bytes are never left over: at most 7 bits are read ahead of a marker.
                debug_assert_eq!(self.bitcnt, 0);
                self.level = 0;
                self.streams += 1;
            }
            _ => return Err(dmg()),
        }
        Ok(true)
    }
    fn bit_pos(&self, src: &Src) -> u64 {
        src.tell() * 8 - self.bitcnt as u64
    }
    fn save(&self, w: &mut ser::W) {
        w.u32(self.level).u64(self.streams).u32(self.comb);
    }
    fn save_cost(&self) -> u64 {
        16
    }
}
