//! Disc images (ISO 9660 with Rock Ridge or Joliet names), written for BFE. The folder tree sits
//! at the start and the files behind it, so files can be unpacked from the end and cut off. After a
//! cut the image is a normal one again: files that are out are listed as empty.
//!
//! An image may hold more than its ISO tree shows (UDF discs with a stub tree, Mac partitions).
//! Those are refused: everything that would be deleted must belong to a listed file.

use crate::engine::{Ctx, Format, Piece};
use crate::ser;
use crate::store::Store;
use crate::util::{check_stop, le32, member_rel, Error, Kind, Res};
use std::cell::Cell;
use std::collections::{HashMap, HashSet};
use std::fs::{self, File};
use std::io::{Read, Write};
use std::time::{Duration, UNIX_EPOCH};

const S: u64 = 2048;
/// Unlisted bytes that are ignored (padding, boot code); more must be all zeros.
const LOOSE: u64 = 4 << 20;

struct Item {
    /// First path is written, the others are links to it (files stored once).
    paths: Vec<String>,
    size: u64,
    extents: Vec<(u64, u64)>,
    /// Where the folder records naming this file are, in every tree.
    recs: Vec<u64>,
    mtime: u64,
    piece: usize,
}

pub struct Iso {
    pieces: Vec<Piece>,
    items: Vec<Item>,
    dirs: Vec<String>,
    empty: Vec<(String, u64)>,
    links: Vec<(String, String)>,
    /// Offsets of the volume descriptors, and of the ones that announce a UDF tree.
    volumes: Vec<u64>,
    udf: Vec<u64>,
    /// Records without data (empty files, links): their disc address may lie behind a cut.
    blank: Vec<u64>,
    /// Pieces from here on are already marked empty in the folder records.
    marked: Cell<usize>,
}

struct Rec {
    at: u64,
    extent: u64,
    size: u64,
    dir: bool,
    more: bool,
    mtime: u64,
    name: String,
    link: Option<String>,
    /// Rock Ridge: this entry stands for a folder kept elsewhere / is that folder's parking place.
    child: Option<u64>,
    parked: bool,
}

fn dmg(m: &str) -> Error {
    Error::new(Kind::Damaged, format!("disc image: {m}"))
}
fn unsup(m: &str) -> Error {
    Error::new(Kind::Unsupported, m.to_string())
}

fn date(b: &[u8]) -> u64 {
    // Days since 1970 from a civil date, then the zone (quarters of an hour).
    let (y, m, d) = (b[0] as i64 + 1900, b[1] as i64, b[2] as i64);
    if !(1..=12).contains(&m) || d < 1 {
        return 0;
    }
    let y2 = if m <= 2 { y - 1 } else { y };
    let era = y2.div_euclid(400);
    let yoe = y2 - era * 400;
    let doy = (153 * (if m > 2 { m - 3 } else { m + 9 }) + 2) / 5 + d - 1;
    let days = era * 146_097 + yoe * 365 + yoe / 4 - yoe / 100 + doy - 719_468;
    (days * 86400 + b[3] as i64 * 3600 + b[4] as i64 * 60 + b[5] as i64 - b[6] as i8 as i64 * 900).max(0) as u64
}

#[derive(Default)]
struct Susp {
    name: Vec<u8>,
    has_name: bool,
    link: Option<String>,
    child: Option<u64>,
    parked: bool,
}

/// Rock Ridge fields of a record's system use area (and the areas it continues in).
fn susp(store: &Store, first: &[u8]) -> Res<Susp> {
    let mut o = Susp::default();
    let mut area = first.to_vec();
    let mut open = false; // the last symlink part continues in the next one
    for _ in 0..32 {
        let mut next = None;
        let mut p = 0;
        while p + 4 <= area.len() {
            let n = area[p + 2] as usize;
            if n < 4 || p + n > area.len() {
                break;
            }
            let f = &area[p..p + n];
            match &f[..2] {
                b"NM" if n > 5 && f[4] & 6 == 0 => {
                    o.name.extend_from_slice(&f[5..]);
                    o.has_name = true;
                }
                b"SL" if n > 5 => {
                    let l = o.link.get_or_insert_with(String::new);
                    let mut q = 5;
                    while q + 2 <= n {
                        let (fl, k) = (f[q], f[q + 1] as usize);
                        let text = String::from_utf8_lossy(f.get(q + 2..q + 2 + k).unwrap_or(&[])).to_string();
                        if !open && !l.is_empty() && !l.ends_with('/') {
                            l.push('/');
                        }
                        l.push_str(match fl & 0x0E {
                            2 => ".",
                            4 => "..",
                            8 => "/",
                            _ => &text,
                        });
                        open = fl & 1 != 0;
                        q += 2 + k;
                    }
                }
                b"CL" if n >= 12 => o.child = Some(le32(f, 4) as u64 * S),
                b"RE" => o.parked = true,
                b"CE" if n >= 28 => next = Some((le32(f, 4) as u64 * S + le32(f, 12) as u64, le32(f, 20) as usize)),
                b"ST" => break,
                _ => {}
            }
            p += n;
        }
        match next {
            Some((off, len)) if len <= 1 << 16 => area = store.read_vec(off, len)?,
            _ => break,
        }
    }
    Ok(o)
}

/// The records of one folder, without "." and "..".
fn folder(store: &Store, at: u64, size: u64, joliet: bool, rock: bool, skip: usize) -> Res<Vec<Rec>> {
    if size > 64 << 20 {
        return Err(dmg("a folder is too large"));
    }
    let d = store.read_vec(at, size as usize)?;
    let mut out = Vec::new();
    let mut p = 0usize;
    while p < d.len() {
        let n = d[p] as usize;
        if n == 0 {
            p = (p / S as usize + 1) * S as usize; // records never cross a sector
            continue;
        }
        let r = d.get(p..p + n).filter(|r| r.len() >= 34 && r.len() >= 33 + r[32] as usize).ok_or_else(|| dmg("a folder record is damaged"))?;
        let nl = r[32] as usize;
        let id = &r[33..33 + nl];
        let here = at + p as u64;
        p += n;
        if nl == 1 && id[0] < 2 {
            continue;
        }
        if r[26] != 0 || r[27] != 0 {
            return Err(unsup("this disc image stores files interleaved; unpack it normally"));
        }
        let mut x = Rec {
            at: here,
            extent: (le32(r, 2) as u64 + r[1] as u64) * S,
            size: le32(r, 10) as u64,
            dir: r[25] & 2 != 0,
            more: r[25] & 0x80 != 0,
            mtime: date(&r[18..25]),
            name: if joliet {
                String::from_utf16_lossy(&id.chunks_exact(2).map(|c| u16::from_be_bytes([c[0], c[1]])).collect::<Vec<_>>())
            } else {
                String::from_utf8_lossy(id).to_string()
            },
            link: None,
            child: None,
            parked: false,
        };
        let mut named = false;
        if rock {
            let from = 33 + nl + (nl + 1) % 2 + skip;
            let u = susp(store, r.get(from..).unwrap_or(&[]))?;
            if u.has_name {
                x.name = String::from_utf8_lossy(&u.name).to_string();
                named = true;
            }
            x.link = u.link;
            x.child = u.child;
            x.parked = u.parked;
        }
        if !named && !x.dir {
            if let Some(i) = x.name.rfind(';') {
                x.name.truncate(i);
            }
            if !joliet && x.name.ends_with('.') {
                x.name.pop();
            }
        }
        if x.name.contains('/') || x.name.is_empty() {
            return Err(Error::new(Kind::Unsafe, "the disc image has an unsafe file name"));
        }
        out.push(x);
    }
    Ok(out)
}

struct Found {
    path: String,
    size: u64,
    extents: Vec<(u64, u64)>,
    recs: Vec<u64>,
    mtime: u64,
}

#[derive(Default)]
struct Tree {
    files: Vec<Found>,
    dirs: Vec<String>,
    links: Vec<(String, String)>,
    blank: Vec<u64>,
    /// First byte after the folders.
    end: u64,
}

fn walk(store: &Store, root: (u64, u64), joliet: bool, rock: bool, skip: usize) -> Res<Tree> {
    let mut t = Tree::default();
    let mut seen = HashSet::new();
    let mut todo = vec![(root.0, root.1, String::new())];
    while let Some((at, size, path)) = todo.pop() {
        check_stop()?;
        if !seen.insert(at) || seen.len() > 1_000_000 {
            return Err(dmg("the folders loop"));
        }
        t.end = t.end.max(at + size.div_ceil(S) * S);
        let mut part: Option<Found> = None;
        let recs = folder(store, at, size, joliet, rock, skip)?;
        if !recs.is_empty() && recs.iter().all(|r| r.parked) {
            // Only a parking place for deep folders (rr_moved): not part of the contents.
            t.dirs.retain(|d| *d != path);
            continue;
        }
        for r in recs {
            if !r.dir && (r.size == 0 || r.link.is_some() || r.child.is_some()) {
                t.blank.push(r.at);
            }
            let name = if path.is_empty() { r.name.clone() } else { format!("{path}/{}", r.name) };
            if let Some(l) = r.link {
                t.links.push((name, l));
            } else if let Some(c) = r.child {
                // The real folder: its size is in its own "." record.
                let n = le32(&store.read_vec(c, 34)?, 10) as u64;
                t.dirs.push(name.clone());
                todo.push((c, n, name));
            } else if r.parked {
                continue;
            } else if r.dir {
                t.dirs.push(name.clone());
                todo.push((r.extent, r.size, name));
            } else {
                let f = part.get_or_insert_with(|| Found { path: name.clone(), size: 0, extents: Vec::new(), recs: Vec::new(), mtime: r.mtime });
                if f.path != name {
                    return Err(dmg("a file in parts is incomplete"));
                }
                f.size += r.size;
                f.recs.push(r.at);
                if r.size > 0 {
                    f.extents.push((r.extent, r.size));
                }
                if !r.more {
                    t.files.extend(part.take());
                }
            }
        }
        if part.is_some() {
            return Err(dmg("a file in parts is incomplete"));
        }
    }
    Ok(t)
}

impl Iso {
    pub fn looks_like(store: &Store) -> bool {
        store.len() > 17 * S && store.read_vec(16 * S, 6).is_ok_and(|b| b[..6] == *b"\x01CD001")
    }

    pub fn open(store: &Store) -> Res<Iso> {
        let len = store.len();
        let (mut volumes, mut udf) = (Vec::new(), Vec::new());
        let (mut primary, mut joliet) = (None, None);
        let mut closed = false;
        let mut end = 0;
        for i in 16..80u64 {
            if (i + 1) * S > len {
                break;
            }
            let b = store.read_vec(i * S, S as usize)?;
            if &b[1..6] == b"CD001" && !closed {
                end = (i + 1) * S;
                match b[0] {
                    255 => closed = true,
                    1 | 2 => {
                        if b[128..130] != [0, 8] {
                            return Err(unsup("this disc image has an unusual sector size; unpack it normally"));
                        }
                        volumes.push(i * S);
                        let root = (le32(&b, 158) as u64 * S, le32(&b, 166) as u64);
                        if b[0] == 1 {
                            primary.get_or_insert(root);
                        } else if b[88] == b'%' && b[89] == b'/' && matches!(b[90], b'@' | b'C' | b'E') {
                            joliet.get_or_insert(root);
                        }
                    }
                    _ => {}
                }
            } else if matches!(&b[1..6], b"BEA01" | b"NSR02" | b"NSR03" | b"TEA01") {
                end = (i + 1) * S;
                udf.push(i * S);
            } else if closed {
                break;
            }
        }
        if !udf.is_empty() && len >= 257 * S {
            // The UDF anchor: 7-Zip goes by it alone.
            let b = store.read_vec(256 * S, 16)?;
            if b[..2] == [2, 0] && le32(&b, 12) == 256 {
                udf.push(256 * S);
                end = end.max(257 * S);
            }
        }
        let primary = primary.ok_or_else(|| dmg("it has no volume descriptor"))?;
        // Rock Ridge announces itself in the root folder's first record.
        let first = store.read_vec(primary.0, S.min(primary.1.max(34)) as usize)?;
        let n = first[0] as usize;
        let mut rock = false;
        let mut skip = 0;
        if n >= 41 && first.len() >= n && &first[34..36] == b"SP" && first[38..40] == [0xBE, 0xEF] {
            rock = true;
            skip = first[40] as usize;
        }
        let tree = walk(store, primary, false, rock, skip)?;
        let other = match joliet {
            Some(j) => Some(walk(store, j, true, false, 0)?),
            None => None,
        };
        end = end.max(tree.end).max(other.as_ref().map(|t| t.end).unwrap_or(0));
        let mut blank = tree.blank.clone();
        blank.extend(other.iter().flat_map(|t| &t.blank));
        let (main, second) = match other {
            Some(o) if !rock => (o, Some(tree)),
            o => (tree, o),
        };

        // One item per stored file; the same data under several names is unpacked once.
        let mut items: Vec<Item> = Vec::new();
        let mut empty = Vec::new();
        let mut by_start: HashMap<u64, usize> = HashMap::new();
        for f in main.files {
            if f.size == 0 {
                empty.push((f.path, f.mtime));
                continue;
            }
            if f.extents.iter().any(|&(o, n)| o + n > len) {
                return Err(dmg("it ends early (incomplete download?)"));
            }
            match by_start.get(&f.extents[0].0) {
                Some(&i) if items[i].extents == f.extents => {
                    items[i].paths.push(f.path);
                    items[i].recs.extend(f.recs);
                }
                Some(_) => return Err(unsup("files overlap in this disc image; unpack it normally")),
                None => {
                    by_start.insert(f.extents[0].0, items.len());
                    items.push(Item { paths: vec![f.path], size: f.size, extents: f.extents, recs: f.recs, mtime: f.mtime, piece: 0 });
                }
            }
        }
        for f in second.map(|t| t.files).unwrap_or_default() {
            if let Some(&i) = f.extents.first().and_then(|e| by_start.get(&e.0)) {
                items[i].recs.extend(f.recs);
            }
        }
        if items.is_empty() {
            return Err(unsup("this disc image has no files BFE can list; unpack it normally"));
        }

        // Pieces: files in disc order. Files that share a stretch, or lie before the end of the
        // folders, go together (the folders stay until the last piece).
        let span = |it: &Item| {
            let a = it.extents.iter().map(|e| e.0).min().unwrap();
            let b = it.extents.iter().map(|e| e.0 + e.1.div_ceil(S) * S).max().unwrap().min(len);
            (a, b)
        };
        items.sort_by_key(|it| span(it).0);
        let mut pieces: Vec<Piece> = Vec::new();
        let mut reach = end;
        for it in items.iter_mut() {
            let (a, b) = span(it);
            if pieces.is_empty() || a >= reach {
                let start = if a >= end { a } else { 0 };
                pieces.push(Piece { start, end: b, out: 0, label: it.paths[0].clone() });
            }
            reach = reach.max(b);
            let p = pieces.last_mut().unwrap();
            p.end = reach;
            p.out += it.size;
            it.piece = pieces.len() - 1;
        }

        // What belongs to no file must be nothing.
        let mut used: Vec<(u64, u64)> = items.iter().flat_map(|i| i.extents.iter().map(|e| (e.0, (e.0 + e.1.div_ceil(S) * S).min(len)))).collect();
        used.push((0, end));
        used.sort();
        used.push((len, len));
        let (mut at, mut loose) = (0u64, Vec::new());
        for (a, b) in used {
            if a > at {
                loose.push((at, a - at));
            }
            at = at.max(b);
        }
        let mut left = LOOSE;
        let hidden = || unsup("this disc image holds more than its file list shows (for example a UDF disc); unpack it normally");
        for (o, n) in loose {
            if n <= left {
                left -= n;
                continue;
            }
            if n > 512 << 20 {
                return Err(hidden());
            }
            let mut r = store.reader(o, n);
            let mut buf = vec![0u8; 1 << 20];
            loop {
                let k = r.read(&mut buf).map_err(|e| dmg(&e.to_string()))?;
                if k == 0 {
                    break;
                }
                if buf[..k].iter().any(|&b| b != 0) {
                    return Err(hidden());
                }
                check_stop()?;
            }
        }
        let marked = Cell::new(pieces.len());
        let iso = Iso { pieces, items, dirs: main.dirs, empty, links: main.links, volumes, udf, blank, marked };
        // Unsafe names are refused before anything is unpacked.
        for p in iso.items.iter().flat_map(|i| &i.paths).chain(&iso.dirs).chain(iso.empty.iter().map(|e| &e.0)).chain(iso.links.iter().map(|l| &l.0)) {
            member_rel(p)?;
        }
        Ok(iso)
    }

    pub fn from_snapshot(b: &[u8]) -> Res<Iso> {
        let mut r = ser::R::new(b);
        fn list<T>(r: &mut ser::R, f: impl Fn(&mut ser::R) -> Res<T>) -> Res<Vec<T>> {
            (0..r.u64()?).map(|_| f(r)).collect()
        }
        let pieces = list(&mut r, |r| Ok(Piece { start: r.u64()?, end: r.u64()?, out: r.u64()?, label: r.str()? }))?;
        let items = list(&mut r, |r| {
            Ok(Item {
                paths: list(r, |r| r.str())?,
                size: r.u64()?,
                extents: list(r, |r| Ok((r.u64()?, r.u64()?)))?,
                recs: list(r, |r| r.u64())?,
                mtime: r.u64()?,
                piece: r.u64()? as usize,
            })
        })?;
        let marked = Cell::new(pieces.len());
        Ok(Iso {
            pieces,
            items,
            dirs: list(&mut r, |r| r.str())?,
            empty: list(&mut r, |r| Ok((r.str()?, r.u64()?)))?,
            links: list(&mut r, |r| Ok((r.str()?, r.str()?)))?,
            volumes: list(&mut r, |r| r.u64())?,
            udf: list(&mut r, |r| r.u64())?,
            blank: list(&mut r, |r| r.u64())?,
            marked,
        })
    }
}

impl Format for Iso {
    fn kind(&self) -> &'static str {
        "iso"
    }
    fn pieces(&self) -> &[Piece] {
        &self.pieces
    }

    fn extract(&mut self, store: &mut Store, i: usize, ctx: &mut Ctx) -> Res<()> {
        let from = self.items.partition_point(|x| x.piece < i);
        for it in self.items[from..].iter().take_while(|x| x.piece == i) {
            let Some(rel) = member_rel(&it.paths[0])? else { continue };
            let dst = ctx.stage_path(&rel);
            if let Some(p) = dst.parent() {
                fs::create_dir_all(p)?;
            }
            let mut f = File::create(&dst)?;
            let mut buf = vec![0u8; 1 << 20];
            for &(o, n) in &it.extents {
                let mut r = store.reader(o, n);
                loop {
                    let k = r.read(&mut buf).map_err(|e| dmg(&e.to_string()))?;
                    if k == 0 {
                        break;
                    }
                    f.write_all(&buf[..k])?;
                    check_stop()?;
                }
            }
            let _ = f.set_modified(UNIX_EPOCH + Duration::from_secs(it.mtime));
            ctx.add_file(rel);
            for p in &it.paths[1..] {
                if let Some(rel) = member_rel(p)? {
                    ctx.add_link('H', it.paths[0].clone(), rel);
                }
            }
        }
        Ok(())
    }

    fn rewrite(&self, store: &mut Store, keep: usize) -> Res<()> {
        let end = if keep < self.pieces.len() { self.pieces[keep].start.max(S * 17) } else { return Ok(()) };
        for it in &self.items[self.items.partition_point(|x| x.piece < keep)..] {
            if it.piece >= self.marked.get() {
                break;
            }
            for &r in &it.recs {
                store.write_at(r + 2, &[0u8; 16])?; // where it is and its size, in both byte orders
            }
        }
        if self.marked.get() == self.pieces.len() {
            for &r in self.blank.iter().filter(|&&r| r + 18 <= end) {
                store.write_at(r + 2, &[0u8; 16])?;
            }
        }
        let n = (end / S) as u32;
        for &v in &self.volumes {
            store.write_at(v + 80, &n.to_le_bytes())?;
            store.write_at(v + 84, &n.to_be_bytes())?;
        }
        // The UDF tree isn't kept up to date: without its announcement programs use the ISO one.
        for &u in self.udf.iter().filter(|&&u| u < end) {
            store.write_at(u, &[0u8; S as usize])?;
        }
        store.sync()?;
        store.set_len(end)?;
        store.sync()?;
        self.marked.set(keep);
        Ok(())
    }

    fn verify(&mut self, store: &mut Store, _ctx: &mut Ctx) -> Res<()> {
        // No checksums in a disc image: read it all once, so an unreadable download shows up now.
        let mut buf = vec![0u8; 1 << 20];
        let mut r = store.reader(0, store.len());
        while r.read(&mut buf).map_err(|e| dmg(&e.to_string()))? > 0 {
            check_stop()?;
        }
        Ok(())
    }

    fn finish(&mut self, ctx: &mut Ctx) -> Res<()> {
        for d in &self.dirs {
            if let Some(rel) = member_rel(d)? {
                ctx.add_dir(rel);
            }
        }
        for (p, t) in &self.empty {
            let Some(rel) = member_rel(p)? else { continue };
            let dst = ctx.stage_path(&rel);
            if let Some(d) = dst.parent() {
                fs::create_dir_all(d)?;
            }
            let _ = File::create(&dst)?.set_modified(UNIX_EPOCH + Duration::from_secs(*t));
            ctx.add_file(rel);
        }
        for (p, target) in &self.links {
            if let Some(rel) = member_rel(p)? {
                ctx.add_link('S', target.clone(), rel);
            }
        }
        Ok(())
    }

    fn snapshot(&self) -> Vec<u8> {
        let mut w = ser::W::default();
        w.u64(self.pieces.len() as u64);
        for p in &self.pieces {
            w.u64(p.start).u64(p.end).u64(p.out).str(&p.label);
        }
        w.u64(self.items.len() as u64);
        for i in &self.items {
            w.u64(i.paths.len() as u64);
            i.paths.iter().for_each(|p| {
                w.str(p);
            });
            w.u64(i.size).u64(i.extents.len() as u64);
            for e in &i.extents {
                w.u64(e.0).u64(e.1);
            }
            w.u64(i.recs.len() as u64);
            for &r in &i.recs {
                w.u64(r);
            }
            w.u64(i.mtime).u64(i.piece as u64);
        }
        w.u64(self.dirs.len() as u64);
        for d in &self.dirs {
            w.str(d);
        }
        w.u64(self.empty.len() as u64);
        for (p, t) in &self.empty {
            w.str(p).u64(*t);
        }
        w.u64(self.links.len() as u64);
        for (p, t) in &self.links {
            w.str(p).str(t);
        }
        for l in [&self.volumes, &self.udf, &self.blank] {
            w.u64(l.len() as u64);
            for &v in l {
                w.u64(v);
            }
        }
        w.0
    }
}
