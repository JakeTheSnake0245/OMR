# The LongWave dongle

Reference for the USB radio the app drives: what it is, what limits its transmit power, how to feed it, and how to load a different calibration file.

## Identity

| | |
| --- | --- |
| USB | `325b:8100`, manufacturer "Morse Micro", product "MM81xx Wi-Fi HaLow 802.11ah Transceiver", USB 2.0 high speed, declares 500 mA |
| Chip | MM8108 B2 (chip ID `0x00000809`) |
| Firmware | softMAC image (`mm8108b2-rl.bin`), command ABI 57.20.0 |
| MAC | `0c:bf:74:…` |
| Board type | OTP board type `0x0807`, so the app loads the calibration file `bcf_boardtype_0807.bin` |

The firmware and calibration files come from the chip vendor and are not in this repository (see *Build* in the README).

## Transmit power

The power the radio can use is set by its **calibration file**, which carries the board's ceiling and its regional limits. With the file the dongle ships with, the ceiling is 24.75 dBm and the firmware applies 24.0 dBm on US channel 46 at 2 MHz; wider channels are backed off further.

The **Radio power** drop-down in the profile editor is the only thing that sets the power:

- *Maximum* leaves the radio at its own limit for the country and channel.
- Any other level is applied exactly as chosen.
- The list stops at what the firmware reports for the channel, so it follows the real radio and its regulatory limit.

More than the file allows needs a calibration file made for this exact board. A file made for another board carries that board's gain calibration: the output would be wrong and distorted, not stronger. The app never edits a file's contents.

## Power supply

The dongle declares 500 mA, and its transmit current is large next to what a phone's USB port, and any bus-powered hubs between the two, can give. A dongle that cannot get that current can drop off the USB bus (the app restarts the radio and rejoins by itself). What helps:

- Connect the dongle directly, or through a self-powered hub.
- Take other devices off the hub.
- Connect the phone to its power or dock first, then the dongle; do not plug a charger in after the dongle is running.
- Choose a lower level in the *Radio power* drop-down.

## Loading a calibration file made for this board

Radio settings → **Radio calibration** (at the bottom) shows the file in use and the ceiling it carries. **Use another file…** opens the file picker; the app checks the file before using it and shows the result:

- it must be a calibration file: an ELF with a `.board_config` section that starts with the expected magic and states a ceiling;
- the ceiling must be plausible (between 5 and 30 dBm);
- the radio must be able to take it for the current country;
- the dialog states what the new file allows next to what the file in use allows.

It is saved under the name the board type asks for (`bcf_boardtype_0807.bin`), so it is the file the next boot picks; the radio restarts when you accept. **Restore the bundled file** puts the original back. The *Radio power* list then follows what the firmware reports for the channel, so higher levels appear by themselves if the file allows them.
