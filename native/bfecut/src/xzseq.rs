//! xz read chunk by chunk, written for BFE: for files with one block (what `xz` makes by default),
//! very large blocks, or several streams. A restart point carries the dictionary and the decoder's
//! adaptive state, so it can sit between any two LZMA2 chunks (at most 2 MiB apart).

use crate::lzma::Lzma;
use crate::seq::{crc64_update, trim_history, Out, SeqDec, Sha256, Src};
use crate::util::{crc32, human, le32, Crc32, Error, Kind, Res};
use crate::{ser, stream::vli};

const MAGIC: [u8; 6] = [0xFD, b'7', b'z', b'X', b'Z', 0];
const MAX_DICT: u64 = 512 << 20;

fn dmg() -> Error {
    Error::new(Kind::Damaged, "xz data is damaged")
}

#[derive(Clone, Copy, PartialEq)]
enum St {
    Stream = 0,
    Block = 1,
    Chunks = 2,
}

pub struct XzSeq {
    st: St,
    streams: u64,
    check: u8,
    dict: usize,
    /// Offset of the block being read, and its unpacked size so far.
    block_at: u64,
    done: u64,
    blocks: u64,
    crc32: u32,
    crc64: u64,
    sha: Sha256,
    lzma: Option<Lzma>,
    hist: Vec<u8>,
}

impl XzSeq {
    pub fn new() -> XzSeq {
        XzSeq {
            st: St::Stream,
            streams: 0,
            check: 0,
            dict: 0,
            block_at: 0,
            done: 0,
            blocks: 0,
            crc32: Crc32::new().raw(),
            crc64: !0,
            sha: Sha256::new(),
            lzma: None,
            hist: Vec::new(),
        }
    }

    pub fn load(b: &[u8]) -> Res<XzSeq> {
        let mut r = ser::R::new(b);
        let mut z = XzSeq::new();
        z.st = match r.u8()? {
            0 => St::Stream,
            1 => St::Block,
            _ => St::Chunks,
        };
        z.streams = r.u64()?;
        z.check = r.u8()?;
        z.dict = r.u64()? as usize;
        z.block_at = r.u64()?;
        z.done = r.u64()?;
        z.blocks = r.u64()?;
        z.crc32 = r.u32()?;
        z.crc64 = r.u64()?;
        z.sha = Sha256::load(&mut r)?;
        if r.u8()? == 1 {
            z.lzma = Some(Lzma::load(&mut r)?);
        }
        z.hist = r.bytes()?;
        Ok(z)
    }

    fn check_len(&self) -> Res<usize> {
        match self.check {
            0 => Ok(0),
            1 => Ok(4),
            4 => Ok(8),
            10 => Ok(32),
            _ => Err(Error::new(Kind::Unsupported, "this .xz uses a check BFE doesn't know")),
        }
    }

    fn stream_header(&mut self, src: &mut Src) -> Res<bool> {
        // Streams may be padded with zeros, four at a time.
        while self.streams > 0 && src.left() >= 4 && src.peek(4)? == [0; 4] {
            src.bytes(4)?;
        }
        if src.at_end() && self.streams > 0 {
            return Ok(false);
        }
        let h = src.bytes(12)?;
        if h[..6] != MAGIC || crc32(&h[6..8]) != le32(&h, 8) {
            return Err(Error::new(Kind::Damaged, "xz header is damaged"));
        }
        self.check = h[7] & 15;
        self.check_len()?;
        self.blocks = 0;
        self.st = St::Block;
        Ok(true)
    }

    fn block_header(&mut self, src: &mut Src) -> Res<()> {
        self.block_at = src.tell();
        let n = src.byte()?;
        if n == 0 {
            return self.index(src);
        }
        let mut h = vec![n];
        h.extend(src.bytes((n as usize + 1) * 4 - 1)?);
        let body = h.len() - 4;
        if crc32(&h[..body]) != le32(&h, body) {
            return Err(Error::new(Kind::Damaged, "xz block header is damaged"));
        }
        let mut p = 2;
        for bit in [0x40, 0x80] {
            if h[1] & bit != 0 {
                vli(&h, &mut p)?;
            }
        }
        let (id, size) = (vli(&h, &mut p)?, vli(&h, &mut p)?);
        if h[1] & 3 != 0 || id != 0x21 || size != 1 {
            return Err(Error::new(Kind::Unsupported, "this .xz uses filters BFE can't decode in this mode"));
        }
        let d = *h.get(p).ok_or_else(dmg)? as u64 & 63;
        let dict = if d >= 40 { u32::MAX as u64 } else { (2 | (d & 1)) << (d / 2 + 11) };
        if dict > MAX_DICT {
            return Err(Error::new(Kind::Unsupported, format!("this .xz needs {} of memory to unpack; unpack it normally", human(dict))));
        }
        self.dict = dict as usize;
        self.done = 0;
        self.crc32 = Crc32::new().raw();
        self.crc64 = !0;
        self.sha = Sha256::new();
        self.lzma = None;
        self.hist = Vec::new();
        self.st = St::Chunks;
        Ok(())
    }

    fn index(&mut self, src: &mut Src) -> Res<()> {
        let mut v = vec![0u8];
        let mut num = |src: &mut Src| -> Res<u64> {
            let at = v.len();
            loop {
                let b = src.byte()?;
                v.push(b);
                if b & 0x80 == 0 {
                    let mut p = at;
                    return vli(&v, &mut p);
                }
                if v.len() - at > 9 {
                    return Err(dmg());
                }
            }
        };
        let n = num(src)?;
        if n != self.blocks {
            return Err(Error::new(Kind::Damaged, "xz index doesn't match the blocks"));
        }
        for _ in 0..n {
            num(src)?;
            num(src)?;
        }
        while v.len() % 4 != 0 {
            v.push(src.byte()?);
        }
        if crc32(&v) != src.le32()? {
            return Err(Error::new(Kind::Damaged, "xz index is damaged"));
        }
        let f = src.bytes(12)?;
        if &f[10..] != b"YZ" || crc32(&f[4..10]) != le32(&f, 0) || (le32(&f, 4) as usize + 1) * 4 != v.len() + 4 {
            return Err(Error::new(Kind::Damaged, "xz footer is damaged"));
        }
        self.streams += 1;
        self.st = St::Stream;
        Ok(())
    }

    fn block_end(&mut self, src: &mut Src) -> Res<()> {
        while (src.tell() - self.block_at) % 4 != 0 {
            src.byte()?;
        }
        let ck = src.bytes(self.check_len()?)?;
        let ok = match self.check {
            1 => Crc32::from_raw(self.crc32).value().to_le_bytes()[..] == ck[..],
            4 => (!self.crc64).to_le_bytes()[..] == ck[..],
            10 => self.sha.value()[..] == ck[..],
            _ => true,
        };
        if !ok {
            return Err(Error::new(Kind::Damaged, "xz block failed its check"));
        }
        self.blocks += 1;
        self.lzma = None;
        self.hist = Vec::new();
        self.st = St::Block;
        Ok(())
    }

    fn chunk(&mut self, src: &mut Src, out: Out) -> Res<()> {
        let c = src.byte()?;
        if c == 0 {
            return self.block_end(src);
        }
        if (3..0x80).contains(&c) || (self.done == 0 && c != 1 && c < 0xE0) {
            return Err(dmg());
        }
        if c == 1 || c >= 0xE0 {
            // The dictionary starts over: positions count from here again.
            self.hist.clear();
        }
        let from = self.hist.len();
        if c < 0x80 {
            let h = src.bytes(2)?;
            let n = ((h[0] as usize) << 8 | h[1] as usize) + 1;
            self.hist.extend(src.bytes(n)?);
        } else {
            let h = src.bytes(4)?;
            let n = ((c as usize & 0x1F) << 16 | (h[0] as usize) << 8 | h[1] as usize) + 1;
            let packed = ((h[2] as usize) << 8 | h[3] as usize) + 1;
            match c >> 5 & 3 {
                0 => {}
                1 => self.lzma.as_mut().ok_or_else(dmg)?.reset(),
                _ => self.lzma = Some(Lzma::new(src.byte()?)?),
            }
            let b = src.bytes(packed)?;
            self.lzma.as_mut().ok_or_else(dmg)?.run(&b, 0, &mut self.hist, Some(n), 0)?;
        }
        let new = &self.hist[from..];
        self.done += new.len() as u64;
        match self.check {
            1 => {
                let mut k = Crc32::from_raw(self.crc32);
                k.update(new);
                self.crc32 = k.raw();
            }
            4 => self.crc64 = crc64_update(self.crc64, new),
            10 => self.sha.update(new),
            _ => {}
        }
        out(new)?;
        // Literal and match contexts use the position modulo 16 at most.
        trim_history(&mut self.hist, self.dict, 16);
        Ok(())
    }

    /// Bytes to keep: the dictionary, rounded so positions stay the same modulo 16.
    fn kept(&self) -> &[u8] {
        let cut = self.hist.len().saturating_sub(self.dict) / 16 * 16;
        &self.hist[cut..]
    }
}

impl SeqDec for XzSeq {
    fn step(&mut self, src: &mut Src, out: Out) -> Res<bool> {
        match self.st {
            St::Stream => return self.stream_header(src),
            St::Block => self.block_header(src)?,
            St::Chunks => self.chunk(src, out)?,
        }
        Ok(true)
    }
    fn save(&self, w: &mut ser::W) {
        w.u8(self.st as u8).u64(self.streams).u8(self.check).u64(self.dict as u64).u64(self.block_at).u64(self.done).u64(self.blocks);
        w.u32(self.crc32).u64(self.crc64);
        self.sha.save(w);
        w.u8(self.lzma.is_some() as u8);
        if let Some(z) = &self.lzma {
            z.save(w);
        }
        w.bytes(self.kept());
    }
    fn save_cost(&self) -> u64 {
        self.kept().len() as u64
    }
}
