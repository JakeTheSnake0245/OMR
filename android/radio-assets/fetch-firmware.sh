#!/bin/bash
# Downloads Morse Micro's MM8108 firmware and board (BCF) files from their own repository into radio/, unmodified, and
# checks each one against the SHA-256 it had when this script was written. Build the app afterwards and it carries them.
#
# The files are Morse Micro's, under their Binary Distribution License Agreement (legal/MORSE-MICRO-LICENSE.txt, also
# shown in the app): they may be redistributed complete and unmodified, with that licence, for use with hardware that
# has a Morse Micro HaLow chip. Source: https://github.com/MorseMicro/morse-firmware
set -eu
cd "$(dirname "$0")"
BASE=https://raw.githubusercontent.com/MorseMicro/morse-firmware/main
mkdir -p radio

get() { # <path in their repo> <sha256>
  local name; name=$(basename "$1")
  curl -sfL "$BASE/$1" -o "radio/$name"
  local got; got=$(shasum -a 256 "radio/$name" | cut -d' ' -f1)
  [ "$got" = "$2" ] || { echo "CHECKSUM MISMATCH $name (got $got)"; rm -f "radio/$name"; exit 1; }
  echo "ok $name"
}

get firmware/mm8108b2-flm-rl.bin db094164b38b0604c5c25d81b04be72b4c397f3b09cfba7a7c6db766b46bfaa2
get firmware/mm8108b2-rl.bin 44ebafb072c480f5df1cdd72549893265f23812567ea3777340cdf3217acb72e
get bcf/morsemicro/bcf_mf08651_4v3_us.bin 687c6e9d1a937ab27864d39f0081c40bb7d61f03a901b96b9bcc43dcb5a4c3a0
get bcf/morsemicro/bcf_mf08651_jp.bin 8cc48ea3f0337d35cef1b5f94dcde9f9610f2b161a6e9c05cff4e54f292e85d0
get bcf/morsemicro/bcf_mf08651_us.bin b0352e6b3997a53c99770587551fd114f4262bc04e7df9f134060f03d69de77b
get bcf/morsemicro/bcf_mf15457.bin 500f0c02be66d6601d3a7da58022472d7ca62241950c8dcde95e27a9f7ae761d
get bcf/morsemicro/bcf_mf28551.bin 208734966aea9954a3334adaee31929581772e4c65ca1168db33da66a87f826f
get bcf/morsemicro/bcf_mm_hl1_4v3.bin 158fe084393db208e44574560e2d4815d799fc09dd0e8445c78d2007bc314029
get bcf/morsemicro/bcf_mm_hl1.bin a4a9f43ea953ab5725529da0fdb89de85fdd436f28974d05b745571ac39aab6f
get bcf/morsemicro/bcf_mm_hl2_ext.bin 3ed3beecc3b5ae79f89f42a126be25ac78533eca5a460a6696bb76d6e5680447
get bcf/morsemicro/bcf_mm8108_m20_us.bin 84834f8862991cfe40d33c185b54efbcff6467a938b3b48c2fb8d4c08a15a0b3

# In their repository the board-type files are links to the files above; the app looks a board up by that name, so
# each one is a plain copy of its target.
cp radio/bcf_mf08651_us.bin radio/bcf_boardtype_0801.bin
cp radio/bcf_mf08651_jp.bin radio/bcf_boardtype_0802.bin
cp radio/bcf_mf15457.bin radio/bcf_boardtype_0804.bin
cp radio/bcf_mf15457.bin radio/bcf_boardtype_0807.bin
cp radio/bcf_mm8108_m20_us.bin radio/bcf_boardtype_0808.bin
echo "done: $(ls radio | wc -l | tr -d ' ') files in radio/"
