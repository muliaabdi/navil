# Navil — Mi Band 9 (Xiaomi Vela Quick App)

Xiaomi Vela Quick App (`.rpk`) for Xiaomi Smart Band 9 (`192x490`).

## Message Contract (`system.interconnect`)

- `nav` / `vec`: Turn-by-turn HUD update (`speed`, `unit`, `overspeed`, `distance`, `street`, `maneuver`, `roundaboutExit`, `nextManeuver`, `nextDistance`, `arrowsOnly`, `orientation`: `"portrait" | "landscape" | "landscape_right"`, `offRoute`, `progress`, `statusText`, `ttsMuted`, `phoneBat`, `gpsOk`, `sleep`, `vibrate`).
- `jb` / `jc`: Chunked base64 JPEG map transfer (`jb`: `{ type, id, n }`, `jc`: `{ type, id, i, d }`).
- `idle`: Return band HUD to standby screen (optional `phoneBat`, `gpsOk`).
- `call`: Incoming call overlay (`state: "ringing" | "end"`, `caller`, `app`).
- `cmd` (band -> phone): `{ type: "cmd", action: "cycle_zoom" | "toggle_north_up" | "toggle_arrows_only" | "toggle_tts_mute" | "skip_waypoint" | "stop_nav" }`.

## Build & Tools

```bash
npm run sprites          # Regenerate left/right wrist RGBA sprites & arrows via tools/generate_band_sprites.py
npm run arcs             # Regenerate portrait & left/right landscape rally arcs via tools/generate_rally_arcs.py
npm run build            # Build debug RPK to dist/
npm run check-rpk-parity # Verify android/ and ios/ bundled navil.rpk match
```
