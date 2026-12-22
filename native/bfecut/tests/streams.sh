#!/usr/bin/env bash
# Round trips for the front-to-back formats: every variant is unpacked straight through, then with
# the process stopped at restart points and at random moments and continued, then damaged (which must delete nothing).
#   tests/streams.sh <bfecut binary> [jobs] [shard/shards]
# Shards don't depend on each other and can run side by side.
set -euo pipefail
B=$(realpath "$1"); JOBS=${2:-4}; SHARD=${3:-1/1}
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
export B W

one() {
  local a=$1 d r=0 n=0 got
  local kind=tar; [[ $a == plain.* ]] && kind=plain
  sums() {
    if [ $kind = tar ]; then (cd "$1" && find . -type f ! -path './.bfe-inplace/*' -print0 | sort -z | xargs -0 sha256sum; find . -type l -printf '%p %l\n' | sort) | sha256sum
    else sha256sum < "$1/$(ls "$1" | head -1)"; fi
  }
  local want; want=$(cat "$W/want.$kind")
  # 1. straight
  d="$W/s-$a"; mkdir "$d"; cp "$W/a/$a" "$d/"
  if ! "$B" run "$d/$a" --dest "$d/out" --keep-free 0 > "$d/log" 2>&1; then echo "FAIL $a straight: $(tail -1 "$d/log")"; return 1; fi
  [ "$(sums "$d/out")" = "$want" ] && [ ! -e "$d/$a" ] && [ ! -e "$d/out/.bfe-inplace" ] || { echo "FAIL $a straight: differs"; return 1; }
  rm -rf "$d"
  # 2. killed and continued
  d="$W/k-$a"; mkdir "$d"; cp "$W/a/$a" "$d/"
  local size0 min; size0=$(du -k "$d/$a" | cut -f1); min=$size0
  export BFECUT_CP_EVERY=60000
  while [ -e "$d/$a" ]; do
    n=$((n + 1)); [ $n -le 400 ] || { echo "FAIL $a killed: no end"; return 1; }
    r=0
    if [ $((n % 4)) = 3 ]; then # anywhere, by the clock
      timeout -s KILL "$(printf '0.%03d' $((RANDOM % 400 + 100)))" "$B" run "$d/$a" --dest "$d/out" --keep-free 0 > "$d/log" 2>&1 || r=$?
    else # exactly before or after one of the steps of a restart point
      BFECUT_DIE_AT=$((n == 1 ? RANDOM % 3 + 1 : RANDOM % 14 + 1)) "$B" run "$d/$a" --dest "$d/out" --keep-free 0 > "$d/log" 2>&1 || r=$?
    fi
    # 99: BFECUT_DIE_AT. 137, or 124 from timeouts that report every stop that way.
    case $r in 0 | 99 | 124 | 137) ;; *) echo "FAIL $a killed (run $n, exit $r): $(tail -1 "$d/log")"; return 1 ;; esac
    [ ! -e "$d/$a" ] || { local k; k=$(du -k "$d/$a" 2>/dev/null | cut -f1 || echo "$min"); [ "${k:-$min}" -ge "$min" ] || min=$k; }
  done
  unset BFECUT_CP_EVERY
  # Every variant passes at least three crash points, so the first run can't finish.
  [ $n -ge 2 ] || { echo "FAIL $a killed: it was never stopped"; return 1; }
  # A kill between deleting the archive and the journal leaves the journal; the next run clears it.
  [ ! -e "$d/out/.bfe-inplace" ] || "$B" run "$d/$a" --dest "$d/out" --keep-free 0 > /dev/null
  [ "$(sums "$d/out")" = "$want" ] || { echo "FAIL $a killed: differs after $n runs"; return 1; }
  rm -rf "$d"
  # 3. damaged in the middle
  case $a in *nocheck*) ;; *)
    d="$W/d-$a"; mkdir "$d"; cp "$W/a/$a" "$d/"
    local len; len=$(stat -c %s "$d/$a")
    printf '\x5a\xa5\x5a\xa5\x00\xff' | dd of="$d/$a" bs=1 seek=$((len * 3 / 5)) conv=notrunc 2> /dev/null
    local before; before=$(sha256sum < "$d/$a")
    r=0; "$B" run "$d/$a" --dest "$d/out" --keep-free 0 > "$d/log" 2>&1 || r=$?
    [ $r = 4 ] || { echo "FAIL $a damaged: exit $r $(tail -1 "$d/log")"; return 1; }
    [ "$(sha256sum < "$d/$a")" = "$before" ] && [ "$(du -k "$d/$a" | cut -f1)" -ge $((size0 - 8)) ] || { echo "FAIL $a damaged: the archive was touched"; return 1; }
    rm -rf "$d";;
  esac
  echo "ok   $a ($n runs, archive shrank to $((min * 100 / size0)) % between them)"
}
export -f one

S="$W/src"; mkdir -p "$S/sub/$(printf 'long%.0s' {1..40})" "$W/a"
head -c 2500000 /dev/urandom > "$S/random.bin"
seq 1 900000 > "$S/plain.txt"
head -c 3000000 /dev/zero > "$S/sub/zeros.bin"
cat "$B" > "$S/sub/program.bin"
: > "$S/empty.dat"
for i in $(seq 1 300); do echo "file $i $RANDOM" > "$S/sub/small$i"; done
echo deep > "$S/sub/$(printf 'long%.0s' {1..40})/name.txt"
ln -s plain.txt "$S/link"
tar -C "$S" -cf "$W/x.tar" .
(cd "$S" && find . -type f -print0 | sort -z | xargs -0 sha256sum; find . -type l -printf '%p %l\n' | sort) | sha256sum > "$W/want.tar"
cat "$S/plain.txt" "$S/random.bin" "$B" > "$W/one"; sha256sum < "$W/one" > "$W/want.plain"

cd "$W/a"
T="$W/x.tar"; half=$(($(stat -c %s "$T") / 2))
head -c $half "$T" > "$W/h1"; tail -c +$((half + 1)) "$T" > "$W/h2"
{
  echo "gzip -c '$T' > t.tar.gz"
  echo "bzip2 -9c '$T' > t9.tar.bz2"
  echo "bzip2 -1c '$T' > t1.tbz2"
  echo "(bzip2 -c '$W/h1'; bzip2 -c '$W/h2') > two.tar.bz2"
  echo "bzip2 -c '$W/one' > plain.bin.bz2"
  echo "zstd -q -3 -c '$T' > t3.tar.zst"
  echo "zstd -q --fast=5 -c '$T' > fast.tar.zst"
  echo "zstd -q -19 --check -c '$T' > t19.tar.zst"
  echo "zstd -q --ultra -22 --long=27 -c '$T' > long.tar.zst"
  echo "zstd -q -c < '$T' > piped.tzst"
  echo "zstd -q --no-check -c '$T' > nocheck.tar.zst"
  echo "(zstd -qc '$W/h1'; zstd -q -9 -c '$W/h2') > two.tar.zst"
  echo "zstd -q -c '$W/one' > plain.bin.zst"
  echo "zstd -q -c '$T' > winlator.wcp"
  echo "lz4 -qc '$T' > t.tar.lz4"
  echo "lz4 -q -9 -BD --content-size -c '$T' > linked.tar.lz4"
  echo "lz4 -q -B4 -BX -c '$T' > small.tar.lz4"
  echo "lz4 -q -l -c '$T' > legacy-nocheck.tar.lz4"
  echo "(lz4 -qc '$W/h1'; lz4 -qc '$W/h2') > two.tar.lz4"
  echo "lz4 -qc '$W/one' > plain.bin.lz4"
  echo "xz -T1 -c '$T' > one.tar.xz"
  echo "xz -T1 -0 --check=crc32 -c '$T' > one0.txz"
  echo "xz -T1 -9e --check=sha256 -c '$T' > sha.tar.xz"
  echo "xz -T1 --check=none -c '$T' > one-nocheck.tar.xz"
  echo "xz -T1 --lzma2=preset=6,lc=1,lp=3,pb=4,dict=256KiB -c '$T' > odd.tar.xz"
  echo "xz -T1 --block-size=1MiB -c '$T' > blocks.tar.xz"
  echo "(xz -T1 -c '$W/h1'; head -c 8 /dev/zero; xz -T1 -c '$W/h2') > two.tar.xz"
  echo "xz -T1 -c '$W/one' > plain.bin.xz"
} | awk -v k="${SHARD%/*}" -v n="${SHARD#*/}" 'NR % n == k % n' | xargs -P "$JOBS" -d '\n' -n 1 bash -c
ls | xargs -P "$JOBS" -n 1 bash -c 'one "$1"' _ | tee "$W/result"
[ "$(grep -c '^ok' "$W/result")" = "$(ls | wc -l)" ] || { echo "some variants failed"; exit 1; }
echo "all $(ls | wc -l) variants passed"
