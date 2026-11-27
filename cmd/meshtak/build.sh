#!/bin/bash
# Builds meshtak for the machines it runs on, into cmd/meshtak/dist, with a checksum file. Needs nothing but this
# repository (it uses the repository's own Go toolchain).
#
#   cmd/meshtak/build.sh            all of them
#   cmd/meshtak/build.sh arm64      just one: mipsle mips arm64 arm amd64 darwin-arm64 darwin-amd64
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
out="$root/cmd/meshtak/dist"
mkdir -p "$out"
cd "$root"

build() { # <name> <GOOS> <GOARCH> [extra env...]
  local name=$1 os=$2 arch=$3
  shift 3
  env GOOS="$os" GOARCH="$arch" CGO_ENABLED=0 "$@" ./tool/go build -trimpath -ldflags "-s -w" -o "$out/meshtak-$os-$name" ./cmd/meshtak
  echo "built meshtak-$os-$name ($(( $(wc -c < "$out/meshtak-$os-$name") / 1024 )) kB)"
}

want=${1:-all}
run() { [[ $want == all || $want == "$1" ]]; }

run mipsle && build mipsle linux mipsle GOMIPS=softfloat   # Heltec HT-HD01 (MT7628) and other little-endian MIPS routers
run mips && build mips linux mips GOMIPS=softfloat         # big-endian MIPS routers
run arm64 && build arm64 linux arm64                       # Raspberry Pi 3/4/5 on a 64-bit OS
run arm && build arm linux arm GOARM=7                     # 32-bit ARM boards
run amd64 && build amd64 linux amd64                       # a PC or x86 router
run darwin-arm64 && build arm64 darwin arm64               # a Mac with Apple silicon
run darwin-amd64 && build amd64 darwin amd64               # an Intel Mac

(cd "$out" && shasum -a 256 meshtak-* > SHA256SUMS)
echo "checksums in $out/SHA256SUMS"
