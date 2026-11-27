# OpenRoute

OpenRoute turns an Android phone into a node of an OpenMANET mesh radio network. With a LongWave USB HaLow dongle the phone runs the whole mesh stack itself; with a Heltec HT-HD01 or a Raspberry Pi node it joins that node's mesh over Ethernet or Wi-Fi. In both cases one VPN carries the mesh traffic and the phone's private-network (tailnet) traffic, and everything else stays on cellular or Wi-Fi.

<p>
<img src="docs/screenshots/status.png" width="16%" alt="Status tab: local mesh working, radio ready, mesh connected to 2 nodes">
<img src="docs/screenshots/network-graph.png" width="16%" alt="Network tab, graph: this node, the gateway and another node, with link rates">
<img src="docs/screenshots/network-table.png" width="16%" alt="Network tab, table: node, hops, link and last heard">
<img src="docs/screenshots/radio.png" width="16%" alt="Radio tab: this node, saved networks and the active network's settings">
<img src="docs/screenshots/survey.png" width="16%" alt="Survey: the radio found the network on channel 46">
<img src="docs/screenshots/setup.png" width="16%" alt="Guided setup, step 2: pick your network">
</p>

## What it does

- **The phone as a mesh node (LongWave dongle).** The USB driver, 802.11s mesh with SAE, batman-adv and the OpenMANET data sharing all run in the app; the dongle is only the radio. The phone appears in the other nodes' lists, takes an address the way a node does, and keeps working with no internet and no sign-in.
- **Joining a radio node (HD01, Raspberry Pi).** Over USB-C Ethernet, a Wi-Fi network, or the node's own hotspot, the phone reaches the mesh through that node.
- **One VPN for mesh and tailnet.** Mesh subnets go out the radio link, tailnet addresses go through the encrypted tunnel, and everything else is untouched.
- **Plain-words status.** A strip on every screen says whether the mesh is starting up, looking for other nodes, can't find any peers, or connected to N nodes, with the transmit power and the phone's battery.
- **Four tabs.** Status, Network (who is on the mesh and how good each link is), Radio (this node and the saved networks) and Tools.
- **Guided setup, QR sharing and a survey.** Join a network in four steps, hand it to another phone with a QR code, and when no peers are found, listen on every channel to see why.
- **Hands-off.** The radio starts the mesh by itself, restarts itself if it stops answering, and rejoins after the dongle is unplugged and replugged.

## Requirements

- Android 9 or newer (checked on an Android 9 emulator; 64-bit and 32-bit phones).
- For the dongle: a phone with USB host (OTG) support and a Morse Micro MM8108 USB dongle (LongWave, USB ID `325b:8100`).
- A mesh to join: an OpenMANET network, with its name, password, country and channel.

## Install

Get the signed APK and the how-to guide (PDF, with screenshots of every screen) from [Releases](../../releases/latest) (the guide is also in this repo: [docs/OpenRoute-how-to-guide.pdf](docs/OpenRoute-how-to-guide.pdf)) and sideload the APK. Updates install over the top as long as they come from this repo's releases (same signing key).

Before installing on a new phone, check the download against the SHA-256 in the release notes, and the signing certificate against this fingerprint (`apksigner verify --print-certs OpenRoute-<version>.apk`):

```
a6b6ef03e61ff7d06a11386dc685e793a1c5aba6a2f9f926dd5bfe63441c990a
```

**Radio firmware.** The release APK includes Morse Micro's firmware and board (calibration) files for the MM8108, exactly as they publish them in [MorseMicro/morse-firmware](https://github.com/MorseMicro/morse-firmware), so there is nothing to import. They are Morse Micro's, under their [Binary Distribution License Agreement](android/radio-assets/legal/MORSE-MICRO-LICENSE.txt), which allows redistributing them complete and unmodified, with that licence, for use with hardware that has a Morse Micro HaLow chip. The licence text is in the app too (**Tools** → **HaLow radio** → **Radio firmware licence**). A build made without the files (see *Build* below) asks you to import them from the Morse Micro repository under the same menu.

## Set up the dongle

The first time, the Status tab offers **Set up your radio network**, which opens the guided setup. It has four steps:

1. **Plug in the dongle.** Connect the phone to its power or dock first, then the dongle. Plugging a charger in after the dongle is already running can make the dongle drop off the USB bus. When Android asks, allow USB access and tick "use by default".
2. **Pick your network.** The *OpenMANET (US)* preset fills in country US, channel 46 (925 MHz) and 2 MHz; enter the network name and password (8 to 63 characters) the other nodes use. *Custom* opens the full editor for any other country, channel or bandwidth.
3. **Checking.** The live status shows the mesh coming up. If it says it can't find peers, see *Survey* below.
4. **Share and finish.** Show a QR code for another phone, or finish.

To do it by hand instead: **Radio** tab → **Add a network**, or **Edit network** for the full editor.

**Joining from a QR code.** On the phone that is already on the network, open **Radio** → **Share this network**. On the other phone, point the camera app at the code: it opens OpenRoute, which shows the network name, country and channel and asks before saving anything. The code contains the password, so it is shown only when you ask, and anyone who scans it can join.

**Switching networks.** On the Radio tab, tap another saved network; the mesh restarts on it.

**Survey.** **Tools** → **Survey**: the radio listens on every channel for the country and bandwidth in turn (about 40 seconds; the mesh pauses and starts again by itself; nothing is transmitted) and says what it found: your network is here (if the mesh still doesn't connect, the password or security setting doesn't match), it is on another channel (one tap switches the network to it), only other networks are heard, or nothing is heard.

**Radio power.** The *Radio power* drop-down in the profile editor is the only thing that sets the transmit power. *Maximum* is the radio's own limit for the country and channel. If the dongle keeps dropping off USB, choose a lower level: a phone behind bus-powered hubs may not be able to supply the dongle's transmit current.

**Share position (optional).** Mesh → *Share my position with the mesh* publishes the phone's last known position in its node record. It is off until you turn it on, and Android asks for location access at that point.

More about the dongle, its calibration file and its power limits: [docs/dongle.md](docs/dongle.md).

## Reading the status

| It says | It means |
|---|---|
| Not connected | The mesh is switched off. Tap **Join mesh**. |
| Starting up… | The radio is starting and joining the network. |
| Looking for other nodes… | On the air; nothing heard yet (first 20 seconds). |
| Can't find any mesh peers | Nobody has answered for 20 seconds. Check another node is on and in range, and that it uses the same name, password, country and channel. |
| Found a node nearby, connecting… | A node is in radio range; the mesh is coming up. |
| Connected to N nodes, getting an address… | On the mesh, asking for an address. |
| Connected to N nodes | On the mesh with an address. |
| Connected to N nodes (own address) | No DHCP server answered, so the phone chose an address; it keeps asking. |

## Join through a radio node instead

Mesh → **Mesh link** → choose one:

- **Ethernet**: a USB-C Ethernet adapter to the node. Routing starts when the cable is connected.
- **Wi-Fi network**: a Wi-Fi network you joined in Android settings (for static-IP radios). In **Link** (or Mesh settings) tap **Use current Wi-Fi** to fill in its name (Android asks for location permission once, because that is how it hides Wi-Fi names), then **Save**. If Android still hides the name, the button lists the networks in range to pick from.
- **Radio hotspot**: the app joins the node's DHCP hotspot itself as a local-only network (Android 10 or newer).

In these modes the subnet of the link (for example `10.41.0.0/16`) is routed to the radio, and the node's own web interface is reachable from **Node web GUI**.

## Base-station relay (optional)

`cmd/meshtak` is a small relay for the base station (or a Raspberry Pi or laptop on the mesh). Devices connect to one mesh address over plain TCP and share positions, markers and chat through it, so a phone that joins later sees what is already on the map and messages reach people who have no direct radio path to each other. It is one static binary of about 3 MB with no dependencies, and it needs no internet. How to build it, install it on the base station (`cmd/meshtak/openwrt/install-on-base.sh`) and point devices at it is in [cmd/meshtak/README.md](cmd/meshtak/README.md).

## Sign in to a tailnet (optional)

On the dashboard tap **Use your own server**, enter the control server's URL once, and sign in in the browser. The mesh works without this; the tailnet only adds reach. **Mesh** → *Work without the tailnet* keeps the mesh VPN up when the tailnet is offline or signed out.

Recommended: Android Settings → VPN → OpenRoute → **Always-on VPN**, and battery usage **Unrestricted**, so everything comes back after a phone restart.

**Staying connected with the screen off.** A phone left alone with its screen off for a long time falls asleep, and the mesh can be gone when it wakes. **Tools** → **Staying connected** has the settings for that: **Keep running with the screen off** (on by default) holds the phone's processor awake only while the radio is up, at some cost in battery; **Battery optimisation** asks Android to exempt OpenRoute from sleeping apps; and **App battery settings** opens the app's own page, where Samsung and some other phones have a separate limit (choose *Unrestricted*). For a node that has to stay up for days, turn the first on, allow the second and set the third to Unrestricted.

## The tabs

With any mesh link (the LongWave dongle, or Wi-Fi, Ethernet or a radio hotspot to a Heltec HD01 or Raspberry Pi node), every main screen has a strip on top (mesh status, battery, and the transmit power with the dongle) and four tabs below. With a Wi-Fi or Ethernet link the third tab is **Link** (the link settings) instead of **Radio**, and the survey and dongle page are left out of Tools, because they belong to the dongle.

**Over Wi-Fi or Ethernet to an HD01 or Pi.** The phone is a client of that node, so it has no radio of its own to measure. It reads the same node records the LongWave phone reads (listen and ask only, nothing is published, no extra traffic on the mesh), checks once every 15 seconds with one small ping per node that each node answers, and shows the Network tab from that: every node's name, address and position, whether it answers, and the node the phone is attached to (the link's gateway) at the centre of the graph. The links between the other nodes are drawn dashed, because from a client the phone cannot see which radios hear which. The status strip counts the nodes that answer. The wake lock below applies to these links too.

The tabs:

- **Status.** A status board with one tile per link: **Halow radio**, **Mesh** (the status above), **Tailnet** (secure / devices online) and **Internet** (which network apps are using, and whether rescue is carrying them). Tap a tile for details. Other devices on the tailnet are listed by name and online state only, and a device's addresses are masked until you tap **Show**.
- **Network.** Every node the mesh knows, as a **graph**, a **table** (node, hops, link, last heard) or a **map** (nodes that publish their position, north up, with a scale bar). The graph shows where this node sits and who can reach whom: this node is in the middle, the nodes it hears directly are on the inner ring, and a node reached through another sits further out on that node's side, with a line between them. The links between the *other* nodes come from what each node says it hears (every OpenMANET node publishes this already, and the phone adds its own to the packet it already sends), so finding them costs no extra radio traffic. A solid line is a link that was measured or reported; a dashed one is only known to go that way. Link colour is green, amber or red: for this phone's own links from what the radio measures (the rate in use and how often frames get through), for the others from the speed the other node reports. Tap a node to see its address, how it is reached, which nodes it hears, air rate, delivery and last-heard time, and its links are highlighted. The air rate is the radio's speed, not file-transfer speed.
- **Radio.** This node (name, address, channel, how long the radio has been up), the saved networks as chips, the active network's settings at a glance, and the buttons to edit, add, share, join or leave.
- **Tools.** The survey, mesh settings, the dongle page, the node web GUI, the stay-connected (battery) settings and app settings.

## How it works

- **Radio driver** (`android/halow-core`). A userspace driver for the MM8108 over USB: firmware boot, the command channel, the transmit/receive queues, rate control from the firmware's transmit status, and recovery (a USB reset and reboot when the radio stops answering).
- **Mesh.** `wpa_supplicant` (built from the chip vendor's fork, `android/native/wpas`) runs as a child process and does SAE and the 802.11s peer links; the driver is its backend. A batman-adv node (BATMAN_V) in Kotlin carries the traffic, and a small host stack (ARP, DHCP, ICMP, UDP, plus IPv6 link-local for the node data sharing) gives the phone its address.
- **Addresses.** The phone asks the mesh's gateway for an address. With no DHCP server it chooses one from its MAC, clear of every address and DHCP pool the other nodes announce, and replaces it as soon as a server answers.
- **Node data sharing.** The phone publishes a node record (name, address, optional position) and a neighbour record (the nodes it hears and the speed to each), and reads the other nodes' records, in the format the OpenMANET nodes use. The neighbour record goes in the same packet as the node record.
- **Mesh routing** (`libtailscale/meshroute`). While a mesh link is up, its subnets are added to the VPN routes. Packets for them are pulled out of the VPN device and handed to a userspace network stack that terminates each TCP/UDP flow and relays it over the mesh. Pings use an unprivileged ICMP socket bound to the mesh.
- **Tailnet over the mesh** (`meshroute/conn.go`). While the mesh is up, the tunnel's UDP socket is paired with a second one bound to the mesh, and the phone's mesh address is advertised as a local endpoint, so peers on the radio find each other directly.
- **Internet rescue** (*Keep internet on cellular*, on by default). The app's own tunnel traffic always uses the best working internet network. When the mesh link holds Android's default network without working internet, the app routes IPv4 internet through the VPN and relays it over cellular. It steps aside when a tailnet route covers the destination.
- **Offline start.** The last tailnet map is kept on disk, encrypted (AES-256-GCM, key in the app's Keystore-backed preferences), and used for up to 72 hours. Starting with no internet, the VPN still comes up from it and mesh routing works. Mesh → **Offline tailnet map** turns it off and deletes it; **Wipe saved map** deletes it now.

## Security

- **Tailnet traffic never goes to the mesh unencrypted.** The tailnet range (`100.64.0.0/10`, including the name service at `100.100.100.100`) is never diverted to the radio, and mesh subnets that overlap it or are wider than /8 are refused.
- **The radio can't choose what gets routed to it.** In auto mode the link's subnet is routed only where it falls inside the configured **mesh ranges** (default `10.41.0.0/16`); anything else is shown as an error and not routed.
- **Wi-Fi network mode adopts a network only by name** (or, while Android hides the name in the background, by matching the subnet it had last time, inside the mesh ranges). Android reveals Wi-Fi names only with location permission and location turned on. Radio hotspot mode (name and password) and USB Ethernet are stronger.
- **Remote diagnostic logging is off by default.** The radio hotspot password and the mesh password are stored encrypted.
- **Other apps can't control the VPN.** The connect/disconnect/exit-node intents need a signature permission, so only apps signed with the OpenRoute key can use them. Exit-node controls are hidden unless a managed-device policy shows them.

## Build

Requirements: JDK 17 (`brew install openjdk@17`), Android SDK platform 36, build-tools 36.0.0, NDK 23.1.7779620. The Go toolchain is fetched by `tool/go`.

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
make openroute-apk          # signed release APK → OpenRoute-<version>.apk
make apk                    # debug APK
./tool/go test ./libtailscale/meshroute   # mesh routing tests (run on any OS)
./tool/go test ./cmd/meshtak              # base-station relay tests
cd android && ./gradlew :halow-core:test  # radio driver and mesh tests
```

`make openroute-apk` needs `android/keystore.properties` (not in git):

```
storeFile=/path/to/openroute-release.jks
storePassword=...
keyAlias=openroute
keyPassword=...
```

**Keep the keystore safe.** Phones only accept updates signed with the same key; if it is lost, every device has to uninstall and reinstall. Bump `openRouteVersion` in `android/build.gradle.kts` for each release.

The radio's firmware and calibration files are Morse Micro's and are not kept in this repository. To bundle them into your build, run `android/radio-assets/fetch-firmware.sh` before building: it downloads them unmodified from Morse Micro's repository and checks each against a SHA-256. A build without them works too (import the files in the app, from the same repository). The mesh program for each phone CPU is built with `android/native/wpas/build.sh` (`ABI=arm64-v8a`, the default, or `ABI=armeabi-v7a`).

## Field test checklist

- [ ] Dongle plugged in: the dashboard goes from *Looking for other nodes* to *Connected to N nodes* within about 30 seconds, with no taps.
- [ ] Network tab: every node you know of is in the graph and the table, with the right name and a green link to the nearest.
- [ ] Radio → Share this network on one phone, camera on another: the join dialog names the right network; Cancel changes nothing, Join switches the mesh to it.
- [ ] Tools → Survey: it finds your network on its channel and the mesh comes back by itself afterwards.
- [ ] Unplug and replug the dongle: the mesh returns by itself.
- [ ] Switch off the only other node: after 20 seconds the status says *Can't find any mesh peers*; switch it on and it connects again.
- [ ] Two phones with no gateway in reach: both take their own addresses and ping each other.
- [ ] USB-C Ethernet to a node: Mesh tile shows *Connected* and the node's subnet; ping a node and open its web interface by IP while cellular browsing still works.
- [ ] Two phones (or a phone and a tailnet laptop) on the same mesh: the peer details show a direct `10.41.x.x` path.
- [ ] Airplane mode with the radio only, then reboot: mesh routing still comes up; the Tailnet tile shows *Server offline*; turning internet back on returns it to *Secure*.
- [ ] A network whose subnet is outside the mesh ranges (for example a phone hotspot in Wi-Fi network mode) is shown as *outside the mesh ranges* and nothing is routed to it.

## Known limits

- Speed is that of the radio channel: about 1–2 Mbit/s of TCP on a 2 MHz channel, with a ceiling of about 4–5 Mbit/s there.
- Transmit power is capped by the dongle's calibration file (24 dBm on US channels with the vendor's file).
- IPv4 only for apps on the mesh. On the dongle link, the multicast groups listed in Mesh settings are carried through the VPN; on Ethernet and Wi-Fi links multicast stays native on the radio interface. UDP broadcast to the mesh isn't relayed.
- Mesh routing applies while the VPN is on.
- Mesh nodes' own DNS names aren't resolved; use their IP addresses.
- The radio hotspot link needs Android 10 or newer.

## License

See [LICENSE](LICENSE) and [PATENTS](PATENTS). Source files carry their own license headers.
