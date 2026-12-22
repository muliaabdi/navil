# BandNav — Mi Band 9 (Xiaomi Vela Quick App)

Skeleton Quick App (`.rpk`) for Xiaomi Smart Band 9 (`192x490`).

## Message Contract (from iPhone)

- Text HUD packet:
  ```json
  { "type": "nav", "speed": 25, "distance": "50 m", "street": "Jl. Simpang Pahlawan 2", "vibrate": true }
  ```
- Live raster frame packet:
  ```json
  { "type": "frame", "src": "<local-cached-image-path>" }
  ```

## Next Steps

1. Add app icon at `src/common/icon.png`.
2. Build `.rpk` using Xiaomi Vela Quick App IDE (`aiot-ide`) / CLI.
3. Sideload onto Mi Band 9 and pair message channel with the iOS app.
