# Gree LAN protocol: Gree+ 1.27.3.3

How OnlyHeat talks to a Gree / Sinclair Wi-Fi module on the home network, and what Gree+ 1.27.3.3 was seen
doing differently. The cloud path is in [`gree-cloud-api-1.27.3.3.md`](gree-cloud-api-1.27.3.3.md).

## 1. Protocol (as implemented in `shared/.../ac/Gree.kt`)

- JSON over UDP, module port 7000. Requests are sent to each LAN address directly (some units ignore broadcast).
- Envelope: `{"cid":"app","i":<1 = generic key, else 0>,"t":"pack","uid":0,"tcid":"<mac>","pack":"<base64>"}`.
- `pack` is AES-128-ECB with PKCS#7 padding. `scan` and `bind` use the generic key every unit shares; `bind`
  returns the unit's own key, used for everything after.
- Messages: `{"t":"scan"}`, `bind`, `status` (`cols` → `dat`), `cmd` (`opt` + `p` → `res` with `val`/`p`).
- A reset module runs its own Wi-Fi (`<last 8 MAC hex digits>`, password `12345678`) at `192.168.1.1`, and takes
  `{"t":"wlan","ssid":…,"psw":…}` there.

## 2. What Gree+ does (observed, 2026-11)

Gree+ 1.27.3.3 can't be read statically: the Java layer and its assets are packed (360 Jiagu, `libjgcgg.so`), and
the device screens are a Cordova web plugin (`files/assets/Plugins/10001`) shipped encrypted. What could be seen
without root, from `/proc/net/udp6` and its logcat:

- **One long-lived UDP socket.** Gree+ binds one unconnected socket and keeps it, on the same local port, for
  hours, including while backgrounded. OnlyHeat used to bind a new socket (new source port) for every request.
- **Status asks for 28 fields**, not 4: `Pow, Mod, TemUn, SetTem, TemRec, WdSpd, Tur, Quiet, SwUpDn,
  SwingLfRig, Air, Blo, Health, SvSt, Lig, StHt, SwhSlp, SlpMod, LigSen, UvcControl, Dmod, Dwet, HeatCoolType,
  AllErr, AppTimer, AIEnSaveDis, hid, ModelType`. `hid` returns the module firmware file, e.g.
  `362001000748+U-CS532Z(LT)V3.75.bin`.
- **Both ciphers.** `libGcmLib.so` (mbedTLS) has AES-GCM and AES-ECB; Gree+ picks per unit. The V3.75 module
  above answers ECB, so ECB is right for it.
- The plugin bridge reports `"deviceState":3` for a reachable unit; what the other values mean is not known.

## 3. Why OnlyHeat now reuses one socket

A V3.75 module repeatedly went silent on Wi-Fi (no ARP, no cloud) after 1–12 h while OnlyHeat polled it every
2 minutes, and never re-associated until it was re-provisioned. Gree+ users don't report this. The working theory,
**not proven**, is that the module keeps per-client (address:port) state and a new port every poll exhausts it.

So `udpExchange` now keeps one socket for the app's lifetime, as Gree+ does:

- one reader hands each datagram to the exchanges waiting on its sender, so exchanges run side by side and a
  silent host doesn't hold up another;
- each exchange filters replies by type. A LAN command also reads back the unit's state because a late reply
  can match a repeated command;
- send errors are handled per destination. When the reader closes the socket, the next exchange binds a new one.

`GreeUdpTest` checks that consecutive exchanges share one source port and that a late duplicate reply is dropped.

## 4. Open questions

- Does the reused socket stop the module freezing? Compare uptime against the 1–12 h seen before.
- Does the module also want Gree+'s slower cadence? Gree+ sends nothing while backgrounded; OnlyHeat polls every
  2 minutes while the Rooms tab is shown (`App.kt`).
- Meaning of `deviceState`, and when Gree+ chooses LAN over cloud at home.
