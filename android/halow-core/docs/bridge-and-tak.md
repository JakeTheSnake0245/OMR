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

## Not verified

ATAK's *display* of mesh SA (a contact appearing from the mesh) was not watched: nothing on the mesh was sending SA
with a position, and an app socket joined the same way stands in for it. The laptop's TAK client (TAKAware) joins only
its Wi-Fi interface, so it cannot see the mesh from that laptop.
