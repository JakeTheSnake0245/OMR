# meshtak: a TAK server for a mesh with nothing else

`meshtak` is a small relay that makes ATAK work as a group on a mesh that has no internet, no tailnet and no real TAK
server. ATAK connects to it with an ordinary **plain `tcp` server connection**. What one device sends (positions,
markers, drawings, chat) reaches the others, a direct chat goes only to the person it is for, anyone who connects
later is shown what is on the map right now, and ATAK's keep-alive ping is answered so the connection doesn't flap.

It is one static binary of 2.5–2.9 MB with no dependencies and nothing on disk. It runs on a mesh node (a Heltec
HT-HD01, an OpenMANET Raspberry Pi image, any OpenWrt box on the mesh), or on a laptop plugged into the mesh. It runs
beside `openmanetd`, on a port of its own, and does not replace it: the nodes keep appearing in ATAK through the
multicast situational awareness `openmanetd` already publishes.

It is **not** a full TAK Server: no TLS, no accounts or certificates, no data packages, missions or file storage. Use
the real server when you have the internet; use this when you don't.

```
   phone (ATAK)              phone (ATAK)              laptop (WinTAK / ATAK)
        \                         |                         /
         \__________  mesh (HaLow radio, Wi-Fi, Ethernet)  _/
                                  |
                       node running meshtak  ──►  10.41.0.1:8088   (your address and port)
```

## Do you need it?

Not for chat between phones on the mesh: that works peer to peer, because OpenRoute publishes ATAK's ports on the phone's
mesh address. `meshtak` adds what peer to peer cannot:

| Without it | With it |
|---|---|
| A phone that joins later sees nobody on the map until each person sends a new position | It is shown everyone's current position at once |
| Chat reaches a person only if your phone has a working path to theirs | Chat is relayed, so it reaches people two hops away or on a busy mesh |
| Each device needs the others' addresses | One address goes into ATAK on every device |

## Quick start (any OpenMANET node, five minutes)

You need the node's address and `ssh root@<node>` working, and this repository on your computer.

```sh
# 1. build it for the machines you have (all of them, about a minute; or name one: arm64, mipsle, ...)
cmd/meshtak/build.sh

# 2. put it on the node: finds the node's CPU type, copies the right binary, starts it, checks it is listening
cmd/meshtak/openwrt/install.sh install 10.41.0.1

# 3. in ATAK on every device, add the server (below)
```

That is all. With no options the service finds the mesh address by itself from the mesh bridge (`br-ahwlan` on an
OpenMANET node), listens on port 8088 and lets only that subnet connect, so the same command works on any OpenMANET
network, whatever addresses it uses. `cmd/meshtak/openwrt/install.sh status <node>` shows what is running and the last
log lines; `uninstall <node>` removes it completely.

Which binary goes where (`build.sh` makes them all; `install.sh` picks the right one from the node's OpenWrt
architecture):

| Machine | Binary |
|---|---|
| Heltec HT-HD01 and other little-endian MIPS routers | `meshtak-linux-mipsle` |
| Raspberry Pi 3/4/5 on a 64-bit image | `meshtak-linux-arm64` |
| 32-bit ARM boards | `meshtak-linux-arm` |
| PC or x86 router | `meshtak-linux-amd64` |
| Mac | `meshtak-darwin-arm64` / `meshtak-darwin-amd64` |

## Set it up for your own network

Everything about your network goes in one small file on the node, `/etc/meshtak.conf`. Every line is optional.

```sh
IFACE=br-ahwlan          # the mesh's interface; the service listens on its address and lets its subnet in
PORT=8088                # the port ATAK connects to (OpenMANET itself uses 8080, 8081, 8087)
#LISTEN=10.41.0.1:8088   # or one fixed address and port instead (wins over IFACE and PORT)
#ALLOW=10.41.0.0/16,100.64.0.0/10   # networks allowed to connect, if more than the mesh subnet
```

`install.sh` writes it for you when you give options, and leaves an existing file alone when you don't:

```sh
cmd/meshtak/openwrt/install.sh install 192.168.50.1 -i br-lan -p 9000 -a 192.168.50.0/24,100.64.0.0/10
```

| You want | Give |
|---|---|
| A different mesh interface (check yours with `ip -4 addr`) | `-i <interface>` |
| A different port | `-p <port>` |
| One fixed address | `-l <address:port>` |
| Also let the tailnet or another subnet connect | `-a <networks>` |
| A binary of your own | `-b <path>` |

The service starts at boot, is restarted by procd if it dies, and waits up to two minutes for the mesh interface to have
an address, so it does not matter whether it starts before or after the mesh. It writes about 3 MB to flash and
changes no firewall, network or `openmanetd` setting; the mesh side of an OpenMANET node already accepts connections.
Check free space first with `df /overlay` on very small nodes; `install.sh` does this and stops if there is not room.

### Not an OpenWrt node, or just trying it

Run the binary yourself, from RAM, nothing installed (a reboot removes it):

```sh
meshtak -iface br-ahwlan                       # listen on that interface's address, port 8088, its subnet allowed
meshtak -listen 10.41.0.1:8088 -allow 10.41.0.0/16
meshtak -listen 0.0.0.0:8088 -allow ''         # everywhere, anyone: only on a network you trust
```

| Flag | Meaning |
|---|---|
| `-iface <name>` | The mesh interface: listen on its IPv4 address and, unless `-allow` is given, let only its subnet connect |
| `-port <n>` | The port to use with `-iface` (default 8088) |
| `-listen <addr:port>` | Listen on exactly this (default `:8088`); give the mesh address on a router that also faces the internet |
| `-allow <nets>` | Networks clients may connect from, comma separated (default: the private ranges and the tailnet's); empty allows any |
| `-q` | Log only problems and the summary |
| `-stats 10m` | How often to log a one-line summary (`0` turns it off) |

On a Linux box with systemd, a unit with `ExecStart=/usr/local/bin/meshtak -iface eth0 -q` and `Restart=always` does the
same job as the OpenWrt service.

## Point ATAK at it

On **every** device: Settings → Network Preferences → Network Connections → Manage Server Connections → **+**

| field | value |
| --- | --- |
| Description | Mesh server |
| Address | the node's address, e.g. `10.41.0.1` (shown by `install.sh` when it finishes) |
| Protocol | `tcp` |
| Port | `8088` (or what you chose) |
| Use authentication | off |

On a phone running OpenRoute with the mesh up, that address is reached through the app's VPN over the radio like any
other mesh address. Keep ATAK's multicast (SA) input on as well: the two work together, and ATAK shows each person once.
WinTAK and iTAK take the same four values.

## Is it working?

1. On the node: `install.sh status <node>` shows the process, the listening line (`10.41.0.1:8088`) and the config.
2. In ATAK: the server shows as connected; a second device appears on the map within a few seconds.
3. From any computer on the mesh, this sends ATAK's keep-alive and should print the reply (`t-x-c-t-r`):

```sh
printf '<event version="2.0" uid="check" type="t-x-c-t" how="m-g" time="2026-01-01T00:00:00Z" start="2026-01-01T00:00:00Z" stale="2026-01-01T00:01:00Z"><point lat="0" lon="0" hae="0" ce="0" le="0"/></event>' | nc -w 3 10.41.0.1 8088
```

| Symptom | Likely cause and fix |
|---|---|
| `install.sh` says it is not listening | The mesh interface has no address yet or has another name. On the node: `ip -4 addr`, then run again with `-i <name>`; `logread \| grep meshtak` shows why. |
| ATAK says connection refused or times out | Wrong address or port; or the device is outside the allowed networks (the log says `refused`): add its network with `-a`. |
| Connects, but nobody appears | The other devices have not been given the server too: it must be added on each one. |
| Everyone appears twice | Normal if ATAK's multicast input and the server both carry the same people: ATAK merges them by uid. If it does not, check each device has a unique callsign. |
| Nodes missing from the map | `meshtak` does not publish nodes; they come from `openmanetd`'s multicast awareness. Keep ATAK's multicast input on. |
| A slow device lags | It is cut off after 64 events it could not take, so it never holds up the others; it reconnects and is shown the current map. |

## What it does with the CoT it relays

* Reads whole `<event>…</event>` messages from each client and passes them on **byte for byte**; it understands only
  the type, uid, stale time, the sender's callsign and any `<marti><dest>` destinations.
* `a-*` (positions, markers), `u-d-*` (drawings) and `b-m-*` (map points, routes) are remembered until they go stale
  and shown to a client that connects later; `t-x-d-d` (delete) forgets them. Chat, pings and everything else are
  relayed once and not stored.
* A message with `<marti><dest callsign="X"/>` (or `uid=`) goes only to the client that announced that callsign or uid
  in its own position reports; one without goes to everybody else.
* `t-x-c-t` (ATAK's ping) is answered with `t-x-c-t-r` (the pong) and not passed on; the TAK protocol negotiation
  (`t-x-takp-*`) is ignored, so every client stays on plain XML.
* A client that cannot keep up loses events and is cut off after 64 in a row; one stuck phone never holds up the others.

## Limits and safety

* No encryption and no accounts: anyone who can reach the port and is in `-allow` can read and send everything. Keep it
  on the mesh. Do not forward the port to the internet.
* State is in memory only: restarting the service forgets the map until devices send their next position (they do so
  every few seconds).
* One relay per mesh. Two relays on the same mesh would each hold half the picture.
