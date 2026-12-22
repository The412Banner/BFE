#!/usr/bin/env bash
# Disc images: unpacked from the end, stopped at every kind of step and continued, put back halfway
# (7-Zip must then read what is left), and images with unlisted data refused.
#   tests/iso.sh <bfecut binary>        needs genisoimage, xorriso, 7z
set -euo pipefail
B=$(realpath "$1"); W=$(mktemp -d); trap 'rm -rf "$W"' EXIT; export B W
S="$W/src"; mkdir -p "$S/a/b/c/d/e/f/g/h/i" "$S/empty folder" "$W/i"
head -c 6000000 /dev/urandom > "$S/big.bin"; seq 1 300000 > "$S/a/text with spaces.txt"
for i in $(seq 1 40); do head -c $((i * 777)) /dev/urandom > "$S/a/b/n$i.dat"; done
echo deep > "$S/a/b/c/d/e/f/g/h/i/deep file.txt"; : > "$S/a/none.txt"; : > "$S/zzz empty.txt"; ln "$S/big.bin" "$S/a/same.bin"
sums() { (cd "$1" && find . -type f ! -path './.bfe-inplace/*' -print0 | sort -z | xargs -0 sha256sum; find . -type d ! -path './.bfe-inplace*' | sort) | sha256sum; }
export -f sums
sums "$S" > "$W/want"
G="genisoimage -quiet -V T"
$G -r -o "$W/i/rock.iso" "$S" 2> /dev/null &
$G -r -J -joliet-long -o "$W/i/both.iso" "$S" 2> /dev/null &
$G -J -joliet-long -D -o "$W/i/joliet.iso" "$S" 2> /dev/null &
$G -r -J -joliet-long -udf -o "$W/i/bridge.iso" "$S" 2> /dev/null &
xorriso -as mkisofs -quiet -r -V T -o "$W/i/xorriso.iso" "$S" 2> /dev/null &
wait
one() {
  local a=$1 d="$W/$1.d" n=0 r; mkdir "$d"
  cp "$W/i/$a" "$d/s.iso"
  "$B" run "$d/s.iso" --dest "$d/s" --keep-free 0 > "$d/log" || { echo "FAIL $a straight: $(tail -1 "$d/log")"; return 1; }
  [ "$(sums "$d/s")" = "$(cat "$W/want")" ] && [ ! -e "$d/s.iso" ] || { echo "FAIL $a straight: differs"; diff <(cd "$W/src" && find . | sort) <(cd "$d/s" && find . | sort) | head; return 1; }
  cp "$W/i/$a" "$d/k.iso"
  while [ -e "$d/k.iso" ]; do
    n=$((n + 1)); r=0
    BFECUT_DIE_AT=$((n == 1 ? RANDOM % 5 + 1 : RANDOM % 40 + 1)) "$B" run "$d/k.iso" --dest "$d/k" --keep-free 0 --eager > "$d/log" || r=$?
    [ $r = 0 ] || [ $r = 99 ] || { echo "FAIL $a stopped (run $n, exit $r): $(tail -1 "$d/log")"; return 1; }
  done
  [ $n -ge 2 ] && [ "$(sums "$d/k")" = "$(cat "$W/want")" ] || { echo "FAIL $a stopped: differs after $n runs"; return 1; }
  # Put back halfway: what is out plus what 7-Zip gets from the rest is everything.
  cp "$W/i/$a" "$d/p.iso"; r=0
  BFECUT_DIE_AT=100 "$B" run "$d/p.iso" --dest "$d/p" --keep-free 0 --eager > "$d/log" || r=$?
  [ $r = 99 ] || { echo "FAIL $a put back: not stopped"; return 1; }
  "$B" abandon "$d/p.iso" --dest "$d/p" > "$d/log"
  [ "$(stat -c %s "$d/p.iso")" -lt "$(stat -c %s "$W/i/$a")" ] || { echo "FAIL $a put back: not smaller"; return 1; }
  7z t "$d/p.iso" > "$d/7z" 2>&1 || { echo "FAIL $a put back: 7-Zip can't read it"; grep -v "^$" "$d/7z" | tail -25; return 1; }
  "$B" run "$d/p.iso" --dest "$d/rest" --keep-free 0 > "$d/log" || { echo "FAIL $a put back: rest: $(tail -1 "$d/log")"; return 1; }
  # Files that were already out come back empty from the rest: take the real ones.
  (cd "$d/p" && find . -type f -size +0 -print0 | xargs -0 -I{} cp --parents {} ../rest/)
  [ "$(sums "$d/rest")" = "$(cat "$W/want")" ] || { echo "FAIL $a put back: something is missing"; return 1; }
  echo "ok   $a ($n runs)"
}
export -f one
bad=0; ls "$W/i" | xargs -P 5 -n 1 bash -c 'one "$1"' _ || bad=1
# 8 MB nobody lists must stop it; the same in zeros is padding.
refuse() { "$B" plan "$1" --dest "$W/no" --keep-free 0 | grep -q '"supported":false' && echo "ok   refused: $2" || { echo "FAIL not refused: $2"; bad=1; }; }
cp "$W/i/rock.iso" "$W/h.iso"; head -c 8000000 /dev/urandom >> "$W/h.iso"; refuse "$W/h.iso" "hidden data"
cp "$W/i/rock.iso" "$W/z.iso"; head -c 8000000 /dev/zero >> "$W/z.iso"
"$B" plan "$W/z.iso" --dest "$W/no" --keep-free 0 | grep -q '"supported":true' && echo "ok   zero padding" || { echo "FAIL zero padding"; bad=1; }
head -c 5000000 "$W/i/rock.iso" > "$W/c.iso"; refuse "$W/c.iso" "cut-off download"
exit $bad
