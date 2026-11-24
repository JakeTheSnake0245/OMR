# From the mesh to the phone's apps

The dongle has no Android network, so nothing in Android's networking can see the mesh. The app's own stack
(802.11s peer, batman-adv leaf node, IPv4 host) is the only thing on it. This note records how that is joined to
the apps, and what was learned on the way. Verified on hardware 2026-11-23 against two HD01s, with ATAK-CIV on the
phone.

## Unicast: the packet pipe

```
app ─▶ VPN TUN ─▶ meshroute.TUN (diverts 10.41.0.0/16) ─▶ gVisor "mesh stack" (terminates the flow)
                                                          │ dial
                                                          ▼
                                  gVisor "pipe stack" (owns the DHCP address)  ◀── PipeInput(pkt)
                                                          │ WriteMeshPacket(pkt)
                                                          ▼
              MeshController.egress ─▶ HostStack.sendPacket (ARP, next hop, Ethernet) ─▶ batman node ─▶ radio
```

* `libtailscale/meshroute/pipe.go`: while a `Pipe` is attached, `dialBound` for the mesh network opens connections on
  a second gVisor stack instead of a socket bound to an Android `Network`. The stack's one address is the DHCP
  address the app's `HostStack` obtained (`SetMeshState(…, localAddr, …)`), so peers see the phone, not the VPN
  address. ICMP echo is sent as raw packets with the identifier replaced (concurrent pings cannot be confused).
  Pipe MTU 1400 (leaves room for the mesh and batman headers inside a 1500 byte client frame).
* `HostStack.ipSink` receives every IPv4 packet for the phone that the host stack does not answer itself (TCP, UDP
  with no `listen`er, ICMP replies it did not ask for). `HostStack.sendPacket` takes packets from the pipe: it checks
  the source is the host's own address, picks the next hop (on-link, else the DHCP gateway), ARPs and transmits.
* `MeshRouter` (LONGWAVE mode) reports the leased subnet (intersected with the configured mesh ranges, like any link)
  to the Go side and attaches/detaches the pipe; `MeshController`'s batman coroutine wakes on outbound packets
  (`egress`, 512 deep, drop oldest) as well as on radio frames, so a packet is not held up by the 50 ms tick.
* Not carried: inbound connections to the phone's mesh address, the web-GUI reverse proxy (uses the Android
  `Network`), magicsock peers over the mesh.

Measured: `ping` 34–57 ms and an HTTP GET (TCP) to the HD01's web server from a process on the phone; UDP to the
laptop behind the second HD01; a 1200 byte ping across the mesh.

## Multicast: TAK's groups ride the VPN interface

TAK situational awareness is UDP multicast (239.2.3.1:6969, chat 224.10.10.1:17012). Over Ethernet or Wi-Fi the phone
is a real LAN client and ATAK uses that interface, so the VPN is not involved. With the dongle there is no such
interface, but ATAK joins its groups on **every** interface, the VPN's included (`/proc/net/igmp` shows 239.2.3.1 and
224.10.10.1 on both `wlan0` and the TUN), and sends on it too. So the VPN carries them, with no setting in ATAK:

* `MeshRouter` adds the groups to the mesh routes as /32 host routes (only for the LongWave link: over Ethernet or
  Wi-Fi the kernel does it natively and a route would pull the groups away from the real interface).
* **To the mesh:** gVisor's UDP forwarder is never offered multicast, so `meshStack.inject` hands group UDP to
  `pipeStack.sendMulticast`: the packet as the app sent it, source rewritten to the phone's mesh address, checksums
  redone, out the pipe. `HostStack.sendPacket` frames it to the group's Ethernet address.
* **From the mesh:** `HostStack` joins the groups on the mesh (IGMP reports, so the HD01s forward them) and gives every
  datagram for a joined group to `ipSink`. `pipeStack.deliver` writes it into the TUN (`deviceWriter`); apps joined on
  the VPN interface receive it. Only groups in the mesh routes are delivered.

Verified on 2026-11-23: ATAK's own SA (a 287 byte datagram, no ATAK configuration) crossed to the laptop behind the
second HD01 from the phone's mesh address; a probe from the laptop was heard by a plain app socket joined on the VPN
interface (the position ATAK is in). The VPN interface name changes between runs (`tun0`, `tun1`).

**A wrong turn, recorded so it is not repeated.** This was built, then removed on the evidence that the VPN interface
has no `MULTICAST` flag (`<POINTOPOINT,UP,LOWER_UP>`) and that a test listener, which only joined interfaces Java
reports as multicast capable, heard nothing. The flag does not stop a join or a send; the test was filtered too
narrowly. Check `/proc/net/igmp` (who has joined what) before concluding what an app can or cannot do.

### Fallback: loopback gateway

`TakGateway` relays between the groups and a TAK client over loopback unicast: mesh CoT to `127.0.0.1:4242` (ATAK's stock
`0.0.0.0:4242 udp` input), and CoT the client sends to `127.0.0.1:4243` onto the mesh groups (chat to the chat group,
the rest to SA). For a client that does not join groups on the VPN interface. Off by default (it would deliver
everything twice); turn on with the `tak_gateway` preference (MeshRouter's preference file) before the mesh starts.
Only well-formed CoT up to 1400 bytes is relayed.

## Tailnet peers over the mesh (what ATAK's chats and server session need)

ATAK advertises its **tailnet address** (`100.64.0.x:4242:tcp`, seen in its SA on the mesh) as its contact endpoint, so a
direct chat is a TCP connection to the peer's tailnet address. On an Ethernet or Wi-Fi mesh link Tailscale reaches such
a peer directly over the mesh (magicsock's second socket, bound to the mesh network, plus the mesh address advertised as
a local endpoint). The pipe has to provide the same two things:

* `meshroute.ListenPacket`: with a pipe attached, magicsock's UDP socket is paired with a socket on the pipe stack
  bound to the **same port** (`pipeUDP`, any address, so it can exist before a lease). Peers on the mesh see traffic
  from the advertised port and what they send to it is read by magicsock.
* `meshroute.PipeInterface` / `App.getInterfaces`: Android has no interface for the dongle, so the mesh address is
  listed as a pseudo interface `longwave0` in the list given to netmon; that is what makes magicsock advertise it.
  The backend injects a netmon event and rebinds when the address, or the pipe itself (`PipeGeneration`), changes.

Peers learn each other's mesh endpoint from the control server like any other endpoint, so the **first time** both
devices need to be online together; after that the cached netmap carries it and the mesh alone is enough.

### Why the TAK server session could drop when the mesh stopped

`updateTUN` always builds a new VPN interface, and every mesh state change ran it, even a new DHCP address alone. A
rebuild resets the connections of every app using the VPN. Now it runs only when the routes change
(`State.RouteKey`: prefixes and rescue), and while LongWave is the selected link its configured ranges stay routed
whether or not the mesh is joined (a flow to the mesh with no lease is refused at once). This is inferred from the
code, not reproduced from logs.

## The stale VPN interface, and what actually caused it

Symptom: a second `tunN` with the live VPN's address, DOWN, left on the phone; ATAK's multicast joins then failed
(it joins by interface *address*: error 98) and the tailnet went dead. Wrong first explanations: "the app was killed
with the VPN up" (a SIGKILL, with or without the mesh and its supplicant child, leaves nothing behind). Reproduced by
forcing a burst of VPN rebuilds (mesh route changes arrive in bursts).

Cause: `multiTUN`, the device that swaps Android VPN interfaces, kept a queue. A new device asked only the newest to
stop, and when the running device finished it started *the last one in the queue*, so a device in the middle was never
closed (its descriptor kept the kernel interface alive) and its reader, blocked on a dead descriptor, stalled the pump
behind it. Shutdown also waited forever on a device that never ran. Fixed by rewriting it as `libtailscale/multitun`:
the newest device serves all traffic, a replaced one is stopped and closed at once, every device is closed exactly once
(also on Shutdown/Close), and a read error from a device Android revoked just before its replacement is held back
briefly. Tests run against a fake device with the race detector, and fail on the old code. On a phone, 24 forced
rebuilds leave one interface and a working tailnet. `MeshRouter` also warns on the Mesh page if a stale `tun` with the
live address ever shows up again.

## Mesh uplink: reaching the tailnet with nothing but the dongle

Setting (Mesh page, LongWave only): off / only when there's no other network (default) / always. While active, traffic
for the rest of the IPv4 world leaves through the pipe to the mesh gateway: the VPN carries `0.0.0.0/1` and
`128.0.0.0/1`, Tailscale's own sockets are left unprotected so they enter the VPN (control, relay, WireGuard),
magicsock's WireGuard/disco packets go through the pipe socket from the advertised port, and DNS uses the base config.
The tailnet range always stays with WireGuard. `meshroute.SetUplink`, net kind `netUplink`.

Verified on a phone: with it on, the status shows "Mesh gateway" and Tailscale's connections to its relay servers go
out through the dongle. The gateway node (10.41.254.113, the router DHCP hands out) answered each with *connection
refused*, and pings to the internet from the mesh host time out, while pings to the HD01s answer. So the node's firewall
rejects mesh→WAN forwarding: it needs a forwarding rule from the mesh zone to the uplink, with NAT. That is node
configuration, not something the phone can change.

Open design question: how the mesh reaches the services when it is away from home (a base station with a backhaul that
NATs, a base station that is itself a tailnet node, or the services on the mesh). The uplink covers the first.

## The mesh starts by itself

The radio boots on its own when the dongle is plugged in (`autoBoot`, default on), but the mesh used to start only from a
button in the radio settings: a plugged-in dongle with a running radio and no mesh, and nothing on the main screens
saying how to get one. Now, while LongWave is the chosen link, `MeshRouter.startAutoMesh` polls every 2 s and starts the
mesh whenever the radio is running and the mesh is stopped or failed (`core/mesh/AutoStart.kt`, 11 unit tests):

- a failed or refused start backs off 5 s, 10 s, 20 s … up to 60 s, and a mesh that comes up resets it;
- Stop (the button, or the debug command) is respected until the dongle is unplugged or the radio reboots, or Start is
  pressed again;
- Mesh page → "Start the mesh automatically" (`mesh_autostart`, default on) turns it off.

Verified on both phones: after an app reinstall and relaunch, with no command sent, the log shows
`mesh: starting automatically (the radio is running)` about 4 s later and the link comes up (10.41.0.162, 29 ms to the
base); a Stop stayed stopped for 15 s and Start brought it back.

## The mesh without the tailnet (no internet, no login)

The dongle has no Android network: the mesh reaches the phone's apps (ATAK) only through the VPN interface, and that
interface used to exist only while the tailnet was connected. That needs a login and a path to the control server, so with
no internet, a base station that is offline, an expired key, or a phone that never logged in, the dongle was useless
even between two phones side by side. The tailnet adds reach (the base's uplink, the TAK server at home); it must not be
what makes the local mesh work.

What changed (all additive: with the tailnet connected nothing is different):

- `libtailscale/meshroute/tunaddr.go` `TunAddrs`: with no tailnet address the interface carries the **phone's own mesh
  address** (10.41.x.x/32). ATAK advertises its interface address in its SA and the other phones answer it, so the old
  dummy address (192.0.0.8) would have left every contact unreachable; it is kept only until the mesh has given an address.
- `backend.go` `tunStale`: the interface is built when the VPN service connects whenever the mesh needs one, not only
  once the tailnet reaches `Starting`, and rebuilt when the mesh address it carries changes. The "already built" markers
  are cleared when the service goes away.
- `IPNService.ACTION_START_MESH_VPN` / `App.startMeshVPN()`: starts the service without `setWantRunning(true)`, so the
  tailnet is not asked to log in or reach its control server.
- `core/mesh/LocalVpn.kt` (7 unit tests) + `MeshRouter.startLocalVpnWatch`: while LongWave is the link and the mesh is up,
  if no VPN interface exists and the app holds the VPN permission, start it (retry no more than every 15 s). Mesh page →
  "Keep the mesh working without the tailnet" (`mesh_local_vpn`, default on). A tailnet "Disconnect" therefore leaves the
  mesh VPN up; to have no VPN at all, turn this off or turn mesh routing off.
- Debug builds: `vpn_stop` / `vpn_start` broadcasts switch the tailnet off and on (the app's CONNECT/DISCONNECT receiver
  needs a permission adb does not hold).

Verified on a Galaxy S22 and S21: tailnet off → 2 s later `tun0=10.41.0.151/32`; SSH to the base through the phone's
normal stack; ATAK joined 239.2.3.1 and 224.10.10.1 on the new interface by itself; cold start with the tailnet stopped
→ mesh at +2 s, VPN at +12 s (once DHCP gave an address); with the tailnet off on **both** phones, ping through the VPN
6/6 in both directions; tailnet back on → one interface (`tun0=100.64.0.23/32`), no stale duplicate, TAK sessions back.
Needs the VPN permission granted once (any earlier Connect did it); a never-run phone still has to show that dialog.

## Radio firmware is built in; the radio is set from one screen

**Firmware.** Nothing is committed to git: Morse's licence only allows redistributing the firmware "complete, unmodified"
with the SLA. A build made on a machine that has the files in `android/radio-assets/radio/` (git-ignored, `*.bin` too)
carries them inside the APK (`sourceSets["main"].assets.srcDir("radio-assets")`), and `FirmwareStore.seedBundled()` copies
them into the app's own storage on first run. The BCF is chosen from the dongle's OTP board type, and the default firmware
is the softMAC `mm8108*-rl.bin` the mesh needs (a `-flm-` image is refused for the mesh). Verified on a Galaxy S22: fresh
install of the production build, no import → `chip MM8108B2; OTP board=0x0807; firmware 14 segments / 412372 bytes; boot code
255 = Boot completed successfully`. A build without the folder still works; the import rows only show in debug builds or
when no firmware is present at all. **Handing the APK to anyone else is a licensing step for you**, not something the
repository does.

**Radio settings** (Mesh → Radio settings, or the "Set up" prompt on the main screen the first time): network name (mesh
ID), password (SAE, kept in encrypted storage), country, bandwidth, channel with its frequency in MHz, and TX power, all on
one screen like the OpenMANET web GUI; the rest (beacon, RSSI, max links, forwarding, MBCA, batman algorithm, static IP) is
under Advanced. The first network saved becomes the active one, and **saving the active network applies it**:
`MeshController.applyProfileChange()` restarts a running mesh with the new settings (rebooting the radio first when the
country changed, since regulatory data is set at boot) without counting as a user Stop.

**Node web GUI** (Mesh → Node web GUI): opens an OpenMANET node's own portal inside the app through a loopback proxy
(`NodeProxyHost`). Upstream connections go through the mesh link's Android network when there is one (Ethernet, Wi-Fi,
hotspot), else the default network (the phone on the node's own Wi-Fi), and with the dongle they go through the mesh VPN.
Verified on the S22 over the dongle: the base's portal answers HTTP 200 on port 80 and a TLS server answers on 443.

## First run, and what must never crash the app

**First install.** The main screen is the dashboard whenever the tailnet is signed out or off (`MainView`, states NeedsLogin
and Stopped), not only once the mesh is up: the radio setup, the mesh and its status are there at once, and the tailnet is
a card ("Sign in" / "Connect", plus "Use your own server" for Headscale). Nothing there starts the tailnet by itself, and
the VPN permission the mesh needs is requested on its own (`MainViewModel.requestVpnPermissionOnly`); the older helper
`showVPNPermissionLauncherIfUnauthorized` starts the tailnet whenever the permission is already granted.

**Two crashes seen on a phone, both fixed.** (1) `lateinit property usb has not been initialized`: `MainActivity.onCreate`
handled the dongle's USB-attach intent before `App.get()`, which is what initialises HaLow, so launching the app by plugging
the dongle in on a cold start crashed; the call now comes after `App.get()` and `HaLow.handleIntent` ignores intents before
init. (2) `device detached (MORSE_USB_FLAG_ATTACHED clear)`: pulling the dongle under a running mesh threw out of a background
coroutine with no handler and killed the app; the HaLow, mesh and router scopes now have a `CoroutineExceptionHandler`, and the
detach receiver calls `MeshController.onRadioLost()`, which stops the mesh cleanly (not as a user Stop) so `AutoStart`
brings it back when the radio is running again. Changing bandwidth or country in the profile editor now keeps the same
frequency (`nearestChannel`) instead of jumping to the first channel of the list, which had moved a 925 MHz network to 903 MHz.

**Matching the HD01.** The HD01's own radio tool (`morse_cli -i wlh0 channel`) and `uci show wireless.radio1` give what a
phone profile must equal: 925.000 MHz (US channel 46), operating bandwidth 2 MHz, primary 1 MHz at index 0, mesh id
`openmanet`, SAE, 27 dBm. Both phones' profiles were checked against it and match (TX power is per phone: 25 and 26 dBm).

## Not verified

Unplugging and replugging a dongle on a phone after the crash fixes (the code paths were fixed from the stack traces).

ATAK's *display* of mesh SA (a contact appearing from the mesh) was not watched: nothing on the mesh was sending SA
with a position, and an app socket joined the same way stands in for it. The laptop's TAK client (TAKAware) joins only
its Wi-Fi interface, so it cannot see the mesh from that laptop.
