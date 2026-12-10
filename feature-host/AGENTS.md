# Traps in `:feature-host`

The repository's root `AGENTS.md` has the working rules and the traps
that cross directories.

## Traps (Android's network model; not re-verified on a device)

- "The default network is validated" overreports: a VPN that never goes away
  (Tailscale) stays the app's validated default network with no underlying
  link (`UnderlyingNetworks: []`), so with Wi-Fi and mobile data off
  `host-state` keeps saying online (and metered, from the last network) and
  `pocketnix-online.target` stays active until the VPN app is stopped. The
  VM's own `avf_tap_fixed` is a validated ethernet network without INTERNET
  too.
