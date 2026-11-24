# Lunpid LongWave (USB MM8108) — board profile

What is known about the dongle, where it comes from, and how to load a calibration file made for it. Written 2026-11-24.

## Identity (read from the dongle itself)

| | |
| --- | --- |
| USB | `325b:8100`, manufacturer "Morse Micro", product "MM81xx Wi-Fi HaLow 802.11ah Transceiver", USB 2.0 high speed, declares 500 mA (`bMaxPower`) |
| Chip | MM8108 B2 (chip ID `0x00000809`, family 9 revision 8) |
| Firmware | `mm8108b2-rl.bin` (softMAC), `rel_mm8108_2_2_3_2026_Oct_13`, command ABI 57.20.0 |
| MAC | `0c:bf:74:…` (Morse Micro's range) |
| OTP board type | `0x0807`, so the app loads `bcf_boardtype_0807.bin` |
| Calibration file | `bcf_boardtype_0807.bin` is **byte for byte `bcf_mf15457.bin`**, Morse's MM8108-MF15457 module file (same SHA-256 start `500f0c02be66`, 4131 bytes) |

## What the Lunpid page says

`https://lunpid.com/products/usb-mm8108-halow` ("LongWave HaLow USB DevKit"). The page itself rate-limited my reads (HTTP 429), so this is
from a search engine's extract of it, not from the page: Morse Micro MM8108, IEEE 802.11ah, under 50 x 40 mm, **USB 2.0, 5 V 500 mA**, USB-C
female, SMA female antenna connector, designed for 50 ohm antennas, 902-928 MHz (North America) and 863-870 MHz (Europe). The extract lists **no
transmit power**. If the page has a table of its own with a power figure, that is not in what I could read.

## Transmit power: what limits it

* The chip is rated 26 dBm (MM8108 product brief). The module data sheet shows 25.0 dBm at 2 MHz and 25.5 dBm at 1 MHz at the lowest data
  rate, at the antenna port, before regional backoff.
* The board's calibration file is what fixes the ceiling. Decoded from `bcf_boardtype_0807.bin`: board config tag `0x01` = 99 quarter-dBm =
  **24.75 dBm**. Its US rules back 4 and 8 MHz off further (21.5, 21.25, 20.0 and 19.25 dBm by sub-band). The firmware reports **24.0 dBm** for
  US channel 46 at 2 MHz and takes a request for 25 down to it (the request is encoded correctly, 100 quarter-dBm).
* Morse's staff, on their forum: "24 dBm is the maximum the module can transmit", backed off for EVM and the spectral mask by rate and width.
* So 25-26 dBm needs a calibration file made for this board that allows it. A file for a different board (the high-power M20's reads 29.75 dBm)
  carries that board's gain calibration: the output would be wrong and distorted, not stronger.

Decoded ceilings of every file bundled with the app (board config tag `0x01`):

| file | ceiling | US caps for 4/8 MHz rules |
| --- | --- | --- |
| `bcf_boardtype_0807.bin`, `bcf_mf15457.bin`, `bcf_boardtype_0804.bin`, `bcf_mm_hl2_ext.bin` | 24.75 dBm | 21.5, 21.25, 20.0, 19.25 |
| `bcf_boardtype_0808.bin`, `bcf_mm8108_m20_us.bin` | 29.75 dBm | 27.0 (20.5 and 20.0 in two sub-bands) |
| `bcf_mf08651_4v3_us.bin` | 23.50 dBm | 22.5 |
| `bcf_mm_hl1_4v3.bin` | 23.00 dBm | 21.5 |
| `bcf_boardtype_0801.bin`, `bcf_mf08651_us.bin`, `bcf_mm_hl1.bin` | 20.75 / 21.25 dBm | 19.0, 17.0 |
| `bcf_mf28551.bin` | 16.50 dBm | - |
| `bcf_boardtype_0802.bin`, `bcf_mf08651_jp.bin` | 11.00 dBm | - |

(The format was read off these files, not from a Morse document: see `BcfInfo` in `BcfImage.kt`.)

## Power supply

The dongle declares 500 mA and Lunpid specifies 5 V 500 mA. The module's transmit current is large next to a bus-powered hub's share
(data sheet, 3.3 V, lowest rate, continuous: 243-279 mA at 1-2 MHz, 160 mA at 4 MHz, 132 mA at 8 MHz, plus about 50 mA). On the S21 the dongle
sits behind two chained bus-powered hubs and drops off the bus about a second after its first transmit; the S22, same tree, does not. A lower
power level, or a direct or self-powered connection, is the cure; see the radio power list in the profile editor.

## What to ask Lunpid

1. A calibration file (BCF) for this board (OTP board type `0x0807`, USB `325b:8100`) that allows the power they specify, and the conducted
   output power the product is certified at (the FCC ID, if it has one).
2. Whether the board has an external amplifier, and what supply it needs at full power (the page says 5 V 500 mA).
3. Whether the file they ship with is `bcf_mf15457.bin` or a variant (the one in the dongle's firmware path today is identical to the module's).

## Loading a file made for this board

Radio settings, "Radio calibration" at the bottom: it shows the file in use and the ceiling it carries.
"Use another file..." opens the file picker; the app checks the file before using it and shows the result:

* it must be a calibration file: an ELF with a `.board_config` section that starts with the expected magic and states a ceiling;
* the ceiling must be plausible (between 5 and 30 dBm);
* the radio must be able to take it for the current country (the same selection the firmware boot does);
* the dialog states what it allows (and at 4 MHz) next to what the file in use allows, and warns to use only a file made for this board.

It is saved under the name the OTP board type asks for (`bcf_boardtype_0807.bin`), so it is the file the boot picks, and it takes effect when
the radio restarts ("Restart radio now" is offered). "Restore the bundled file" puts the file from the app back. The radio power list then
follows what the firmware reports for the channel, up to the chip's 26 dBm (`TxPower`), so 25 and 26 appear by themselves if the file allows them.

Nothing here makes the radio transmit more than a file allows, and the app never edits a file's contents.
