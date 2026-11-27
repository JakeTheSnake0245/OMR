<p align="center"><img src="docs/img/banner.svg" alt="OpenRoute: Android phones as OpenMANET mesh nodes" width="100%"></p>

<p align="center">
<a href="../../releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/JakeTheSnake0245/OMR?color=3b7d53&label=release"></a>
<img alt="Android 9 and newer" src="https://img.shields.io/badge/Android-9%2B-3fb950">
<img alt="Works with no internet" src="https://img.shields.io/badge/internet-not%20needed-3b7d53">
</p>

**OpenRoute puts an Android phone on an OpenMANET HaLow mesh and keeps it there.** Plug in a LongWave USB dongle and the phone *is* a mesh node. Or join a Heltec HT-HD01 or a Raspberry Pi node over Wi-Fi or Ethernet and the phone reaches the whole mesh through it. Either way you get the same four screens: who is on the mesh, how good each link is, and what to do when it isn't. The mesh works with no internet, no sign-in and no server; ATAK, a browser or any other app reaches the other nodes as if they were on the same network.

<table>
<tr>
<td align="center" width="25%"><img src="docs/screenshots/status.png" alt="Status tab: local mesh working"><br><sub><b>Status</b><br>one glance, plain words</sub></td>
<td align="center" width="25%"><img src="docs/screenshots/network-graph.png" alt="Network tab as a graph"><br><sub><b>Network</b><br>who is on the mesh</sub></td>
<td align="center" width="25%"><img src="docs/screenshots/radio.png" alt="Radio tab: this node and the saved networks"><br><sub><b>Radio</b><br>networks, power, sharing</sub></td>
<td align="center" width="25%"><img src="docs/screenshots/link.png" alt="Link tab: choose how the phone reaches the mesh"><br><sub><b>Link</b><br>Wi-Fi or Ethernet to a node</sub></td>
</tr>
</table>

## Pick your radio

<p align="center"><img src="docs/img/three-ways.svg" alt="Three ways onto the mesh: a LongWave USB dongle, a Heltec HD01, a Raspberry Pi" width="100%"></p>

| | LongWave USB dongle | Heltec HT-HD01 | Raspberry Pi node |
|---|---|---|---|
| **How the phone connects** | USB (OTG), straight into the phone | Wi-Fi to the HD01, or USB-C Ethernet | Wi-Fi to the Pi, or USB-C Ethernet |
| **What the phone is** | A full mesh node: it runs 802.11s, SAE and batman-adv itself and shows up in the other nodes' lists | A client of the node, on the mesh through it | A client of the node, on the mesh through it |
| **Link mode in the app** | LongWave (chosen by itself when the dongle is plugged in) | Wi-Fi network, Ethernet or Radio hotspot | Wi-Fi network, Ethernet or Radio hotspot |
| **Network tab shows** | Every node, the measured rate and delivery of this phone's own links, who hears whom | Every node that publishes a record, whether it answers, and the node you are attached to | The same |
| **Setup** | Guided setup: network name, password, channel | Join the node's Wi-Fi in Android, tap **Use current Wi-Fi**, **Save** | The same |
| **Good for** | Phones that must be nodes themselves, no other hardware | Base stations, vehicles, a pack with a router in it | Fixed sites and gateways |

The app picks the right set of screens for the link you use. The tabs, the status strip and the Network view are the same for all three; the LongWave-only pages (survey, dongle page, radio power) appear only when a dongle is the link.

## What you get

### Status in plain words

A strip on every screen says whether the mesh is starting, looking for other nodes, can't find any, or connected to N nodes, with the phone's battery (and the transmit power with the dongle). The Status tab adds one tile per link: the radio, the mesh, the tailnet if you use one, and the internet.

### The Network tab: see the mesh, not a list

Every node the mesh knows, as a **graph**, a **table** or a **map**. The graph puts this phone in the middle, the nodes it hears around it, and nodes reached through another further out on that node's side, with the links between them. Tap a node for its address, how it is reached, what it hears, and for a dongle, the air rate and how often frames get through.

<table>
<tr>
<td align="center" width="25%"><img src="docs/screenshots/network-graph.png" alt="Graph"><br><sub>Graph</sub></td>
<td align="center" width="25%"><img src="docs/screenshots/network-table.png" alt="Table"><br><sub>Table</sub></td>
<td align="center" width="25%"><img src="docs/screenshots/network-node.png" alt="Node details"><br><sub>Tap a node for details</sub></td>
<td align="center" width="25%"><img src="docs/screenshots/radio.png" alt="Radio tab"><br><sub>Radio tab with a dongle</sub></td>
</tr>
</table>

The links between the *other* nodes come from what each node already says it hears (every OpenMANET node publishes this, and the dongle phone adds its own to a packet it already sends), so drawing them costs no extra radio traffic. Over Wi-Fi or Ethernet the phone only listens and sends one small ping per node every 15 seconds.

### Join a network in four steps (LongWave)

Plug in the dongle, pick the network (the *OpenMANET (US)* preset fills in country US, channel 46, 2 MHz), watch it come up, and hand it to the next phone with a QR code. When no peers are found, the **Survey** listens on every channel and says why: wrong channel, wrong password, or nobody there.

<table>
<tr>
<td align="center" width="25%"><img src="docs/screenshots/setup-1.png" alt="Setup step 1"><br><sub>Plug in the dongle</sub></td>
<td align="center" width="25%"><img src="docs/screenshots/setup-2.png" alt="Setup step 2"><br><sub>Pick your network</sub></td>
<td align="center" width="25%"><img src="docs/screenshots/radio-editor.png" alt="Network editor"><br><sub>Edit a network, set the power</sub></td>
<td align="center" width="25%"><img src="docs/screenshots/survey.png" alt="Survey"><br><sub>Survey: why no peers?</sub></td>
</tr>
</table>

### Join through an HD01 or a Pi

Open **Link**, choose **Wi-Fi network**, **Ethernet** or **Radio hotspot**. For Wi-Fi, join the node's network in Android settings, then tap **Use current Wi-Fi** and **Save**. The app finds the node, routes the mesh subnet through its VPN, and fills in the Network tab. The node's own web page is one tap away under **Tools → Node web GUI**.

<table>
<tr>
<td align="center" width="25%"><img src="docs/screenshots/link-wifi.png" alt="Link settings"><br><sub>Link: use the node's Wi-Fi</sub></td>
<td align="center" width="25%"><img src="docs/screenshots/network-graph.png" alt="Network over Wi-Fi"><br><sub>The node you are attached to is at the centre</sub></td>
<td align="center" width="25%"><img src="docs/screenshots/network-table.png" alt="Table over Wi-Fi"><br><sub>Every node, and whether it answers</sub></td>
<td align="center" width="25%"><img src="docs/screenshots/tools.png" alt="Tools"><br><sub>Tools</sub></td>
</tr>
</table>

### Stays up when the screen is off

A phone left alone with its screen off can fall asleep and drop the mesh. **Tools → Staying connected** holds the phone awake only while the mesh link is up (on by default; turn it off to save battery), asks Android not to put OpenRoute to sleep, and opens the app's battery page for the extra limit Samsung and others add. A node that has to stay up for days wants all three.

<p align="center"><img src="docs/screenshots/tools-keep.png" alt="Staying connected" width="25%"></p>

### Everything on one VPN

Mesh subnets go out the radio link, tailnet addresses go through the encrypted tunnel, and everything else stays on cellular or Wi-Fi. ATAK's multicast awareness and chat are carried across, so nothing needs setting in ATAK. A tailnet is optional and only adds reach.

### A TAK relay for the node (optional)

[`cmd/meshtak`](cmd/meshtak/README.md) is a 2.5 MB relay for the base station or a Pi that gives everyone one address to connect ATAK to: a phone that joins later sees the map at once, and chat reaches people two hops away. It finds the mesh address by itself, so the same install works on any OpenMANET network, not only one subnet.

## Install

Get the signed APK and the how-to guide (PDF) from [Releases](../../releases/latest) and sideload the APK (Android 9 or newer, 64-bit or 32-bit). Updates install over the top as long as they come from this repo's releases.

Before installing on a new phone, check the download against the SHA-256 in the release notes, and the signing certificate against this fingerprint (`apksigner verify --print-certs OpenRoute-<version>.apk`):

```
a6b6ef03e61ff7d06a11386dc685e793a1c5aba6a2f9f926dd5bfe63441c990a
```

**Radio firmware.** The release APK includes Morse Micro's firmware and board (calibration) files for the MM8108, exactly as they publish them in [MorseMicro/morse-firmware](https://github.com/MorseMicro/morse-firmware), so there is nothing to import. They are Morse Micro's, under their [Binary Distribution License Agreement](android/radio-assets/legal/MORSE-MICRO-LICENSE.txt), which allows redistributing them complete and unmodified, with that licence, for use with hardware that has a Morse Micro HaLow chip. The licence text is in the app too (**Tools → HaLow radio → Radio firmware licence**). A build made without the files (see [Build](#build)) asks you to import them from the Morse Micro repository under the same menu.

## Quick start

**LongWave dongle.** Connect the phone to power or its dock first, then the dongle (a charger plugged in after the dongle is running can make it drop off USB). Allow USB access and tick *use by default*. Open the app: **Set up your radio network** → pick *OpenMANET (US)*, enter the network name and password the other nodes use → it connects by itself. **Radio → Share this network** shows a QR code for the next phone.

**HD01 or Pi over Wi-Fi.** Join the node's Wi-Fi in Android settings. In OpenRoute: **Link → Wi-Fi network → Use current Wi-Fi → Save**. (Android asks for location permission once, because that is how it reveals Wi-Fi names.)

**HD01 or Pi over Ethernet.** USB-C Ethernet adapter from the phone to the node. **Link → Ethernet**. Routing starts when the cable is connected.

**Radio hotspot.** **Link → Radio hotspot**: the app joins the node's own hotspot by name and password, as a local-only network (Android 10 or newer).

Recommended on every phone: Android Settings → VPN → OpenRoute → **Always-on VPN**, and **Tools → Staying connected**, so everything comes back after a restart and a long sleep.

## Reading the status

| It says | It means |
|---|---|
| Not connected | The mesh is switched off. Tap **Join mesh**. |
| Starting up… | The radio is starting and joining the network. |
| Looking for other nodes… | On the air; nothing heard yet (first 20 seconds). |
| Can't find any mesh peers | Nobody has answered for 20 seconds. Check another node is on and in range and uses the same name, password, country and channel. Run the Survey. |
| Found a node nearby, connecting… | A node is in radio range; the mesh is coming up. |
| Connected to N nodes, getting an address… | On the mesh, asking for an address. |
| Connected to N nodes | On the mesh with an address. |
| Connected to N nodes (own address) | No DHCP server answered, so the phone chose an address; it keeps asking. Two phones with no base still reach each other. |

**Radio power.** The *Radio power* drop-down in the profile editor is the only thing that sets the transmit power. *Maximum* is the radio's own limit for the country and channel. If the dongle keeps dropping off USB, choose a lower level: a phone behind bus-powered hubs may not supply the dongle's transmit current. More on the dongle, its calibration file and power limits: [docs/dongle.md](docs/dongle.md).

**Share position (optional).** Link or Mesh settings → *Share my position with the mesh* publishes the phone's last known position in its node record. Off until you turn it on.

## Tailnet (optional)

On the Status tab tap **Use your own server**, enter the control server's URL once, and sign in in the browser. The mesh works without this; the tailnet only adds reach. *Work without the tailnet* keeps the mesh VPN up when the tailnet is offline or signed out.

## Documents

- **[How-to guide (PDF)](docs/OpenRoute-how-to-guide.pdf)**: setup for each radio, every screen, field procedures, troubleshooting. Also on each release.
- **[meshtak](cmd/meshtak/README.md)**: the TAK relay for your own network.
- **[Dongle notes](docs/dongle.md)**: calibration file and power limits.

## How it works

- **Radio driver** (`android/halow-core`). A userspace driver for the MM8108 over USB: firmware boot, the command channel, the transmit/receive queues, rate control from the firmware's transmit status, and recovery (a USB reset and reboot when the radio stops answering).
- **Mesh.** `wpa_supplicant` (built from the chip vendor's fork, `android/native/wpas`) runs as a child process and does SAE and the 802.11s peer links; the driver is its backend. A batman-adv node (BATMAN_V) in Kotlin carries the traffic, and a small host stack (ARP, DHCP, ICMP, UDP, plus IPv6 link-local for the node data sharing) gives the phone its address.
- **Addresses.** The phone asks the mesh's gateway for an address. With no DHCP server it chooses one from its MAC, clear of every address and DHCP pool the other nodes announce, and replaces it as soon as a server answers.
- **Node data sharing.** The dongle phone publishes a node record (name, address, optional position) and a neighbour record (the nodes it hears and the speed to each), and reads the other nodes' records, in the format the OpenMANET nodes use. Over Wi-Fi or Ethernet the phone is only a reader of those records.
- **Mesh routing** (`libtailscale/meshroute`). While a mesh link is up, its subnets are added to the VPN routes. Packets for them are pulled out of the VPN device and handed to a userspace network stack that terminates each TCP/UDP flow and relays it over the mesh. Pings use an unprivileged ICMP socket bound to the mesh.
- **Tailnet over the mesh** (`meshroute/conn.go`). While the mesh is up, the tunnel's UDP socket is paired with a second one bound to the mesh, and the phone's mesh address is advertised as a local endpoint, so peers on the radio find each other directly.
- **Internet rescue** (*Keep internet on cellular*, on by default). The app's own tunnel traffic always uses the best working internet network. When the mesh link holds Android's default network without working internet, the app routes IPv4 internet through the VPN and relays it over cellular. It steps aside when a tailnet route covers the destination.
- **Offline start.** The last tailnet map is kept on disk, encrypted (AES-256-GCM, key in the app's Keystore-backed preferences), and used for up to 72 hours. Starting with no internet, the VPN still comes up from it and mesh routing works.

## Security

- **Tailnet traffic never goes to the mesh unencrypted.** The tailnet range (`100.64.0.0/10`, including the name service at `100.100.100.100`) is never diverted to the radio, and mesh subnets that overlap it or are wider than /8 are refused.
- **The radio can't choose what gets routed to it.** In auto mode the link's subnet is routed only where it falls inside the configured **mesh ranges** (default `10.41.0.0/16`); anything else is shown as an error and not routed.
- **Wi-Fi network mode adopts a network only by name** (or, while Android hides the name in the background, by matching the subnet it had last time, inside the mesh ranges). Radio hotspot mode (name and password) and USB Ethernet are stronger.
- **Remote diagnostic logging is off by default.** The radio hotspot password and the mesh password are stored encrypted.
- **Other apps can't control the VPN.** The connect/disconnect/exit-node intents need a signature permission, so only apps signed with the OpenRoute key can use them.

## Build

Requirements: JDK 17 (`brew install openjdk@17`), Android SDK platform 36, build-tools 36.0.0, NDK 23.1.7779620. The Go toolchain is fetched by `tool/go`.

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
android/radio-assets/fetch-firmware.sh      # optional: bundle Morse Micro's firmware (checked against SHA-256)
make openroute-apk                          # signed release APK → OpenRoute-<version>.apk
make apk                                    # debug APK
./tool/go test ./libtailscale/meshroute     # mesh routing tests (run on any OS)
./tool/go test ./cmd/meshtak                # TAK relay tests
cd android && ./gradlew :halow-core:test    # radio driver and mesh tests
```

`make openroute-apk` needs `android/keystore.properties` (not in git):

```
storeFile=/path/to/openroute-release.jks
storePassword=...
keyAlias=openroute
keyPassword=...
```

**Keep the keystore safe.** Phones only accept updates signed with the same key; if it is lost, every device has to uninstall and reinstall. Bump `openRouteVersion` in `android/build.gradle.kts` for each release.

The radio's firmware and calibration files are Morse Micro's and are not kept in this repository: `fetch-firmware.sh` downloads them unmodified from Morse Micro's repository. A build without them works too (import the files in the app, from the same repository). The mesh program for each phone CPU is built with `android/native/wpas/build.sh` (`ABI=arm64-v8a`, the default, or `ABI=armeabi-v7a`). The TAK relay for the nodes is built with `cmd/meshtak/build.sh`.

## Field test checklist

- [ ] Dongle plugged in: the Status tab goes from *Looking for other nodes* to *Connected to N nodes* within about 30 seconds, with no taps.
- [ ] Network tab: every node you know of is in the graph and the table, with the right name and a green link to the nearest.
- [ ] Radio → Share this network on one phone, camera on another: the join dialog names the right network; Cancel changes nothing, Join switches the mesh to it.
- [ ] Tools → Survey: it finds your network on its channel and the mesh comes back by itself afterwards.
- [ ] Unplug and replug the dongle: the mesh returns by itself.
- [ ] Switch off the only other node: after 20 seconds the status says *Can't find any mesh peers*; switch it on and it connects again.
- [ ] Two phones with no gateway in reach: both take their own addresses and ping each other.
- [ ] HD01 or Pi over Wi-Fi: Link → Use current Wi-Fi → Save; the strip says *Connected to N nodes* and the Network tab lists them; ping a node by IP.
- [ ] USB-C Ethernet to a node: the same, and open the node's web page from Tools → Node web GUI.
- [ ] Screen off for ten minutes with Tools → Staying connected on: the mesh is still up when the screen comes back.
- [ ] Two phones (or a phone and a tailnet laptop) on the same mesh: the peer details show a direct `10.41.x.x` path.
- [ ] Airplane mode with the radio only, then reboot: mesh routing still comes up; the Tailnet tile shows *Server offline*; turning internet back on returns it to *Secure*.
- [ ] A network whose subnet is outside the mesh ranges (for example a phone hotspot in Wi-Fi network mode) is shown as *outside the mesh ranges* and nothing is routed to it.

## Known limits

- Speed is that of the radio channel: about 1–2 Mbit/s of TCP on a 2 MHz channel, with a ceiling of about 4–5 Mbit/s there.
- Transmit power is capped by the dongle's calibration file (24 dBm on US channels with the vendor's file).
- Over Wi-Fi or Ethernet to an HD01 or Pi the Network tab cannot show which radios hear which, so the links between the other nodes are drawn dashed.
- IPv4 only for apps on the mesh. On the dongle link, the multicast groups listed in Mesh settings are carried through the VPN; on Ethernet and Wi-Fi links multicast stays native on the radio interface. UDP broadcast to the mesh isn't relayed.
- Mesh routing applies while the VPN is on.
- Mesh nodes' own DNS names aren't resolved; use their IP addresses.
- The radio hotspot link needs Android 10 or newer.

## License

See [LICENSE](LICENSE) and [PATENTS](PATENTS). Source files carry their own license headers. Morse Micro's firmware is under [its own licence](android/radio-assets/legal/MORSE-MICRO-LICENSE.txt).
