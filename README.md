# LumaCam

An Android camera with live colour looks for photos and video. Android 10 or newer.

Photo, portrait (AI or a focus spot without AI), night, video, cinematic, time-lapse, slow motion, panorama, macro and WORLD (one full turn becomes a tiny planet, a tunnel and a panorama). Luma Natural finish with adjustable clarity, PRODUCT mode (plain backdrops, true white), Smart AI (colour, light, straight lines), live photos, selfie-first worlds that put you into the planet like a 360 camera, drawings (pencil, ink, comic, watercolour, neon) and AI effects (colour pop, sketch world, dream glow, spotlight), 21 own looks, a watermark designer (letters, colours, glow), spoken guides (English or Tagalog), "Add me" with the front camera (as one selfie from above that is bent into the middle of the world like a 360 camera, on a stick or standing), watermark, three-shot HDR, fisheye and planet lens effects, and manual controls. Motion-sensor video stabiliser, and focus and depth that can be changed after the shot.
The AI (Google ML Kit) runs on the phone; photos are not uploaded.

- **Download:** newest APK under [Releases](../../releases/latest). The app offers later updates by itself.
- **Luma Looks:** 3D `.cube` files. In the app: Looks, then + Add look. The folder is set in Settings. Eight Film looks (slide, negative, portrait, cine, mono, night) come with a film texture: grain, a glow around lights, darker corners and crisper detail (Looks → Film texture: Auto, Off, Light, Strong). Twelve Bold looks (Cine, Moody, Night Neon, Golden, Clean, Matte, Street, Pastel, Warm Film, Fresh, Sunset, BW) change the picture at a glance; look strength goes to 200%.
- **Looks on the site:** add a `.cube` file to `docs/luts` and it is listed automatically.

Every push to `main` outside `docs/` builds, tests and publishes a new version. Releases need the
`LUMACAM_SIGNING` secret; without it the build only runs as a check.

The bundled looks are made by `tools/make_luts.py`. With the maker's passcode in `LUMA_PASSCODE`, every
number carries a hidden mark in its last decimal; photos carry one in the picture itself (`Mark.kt`). The app checks
both in Settings, under "Check who made a photo or look".

Copyright (c) 2026 sensengutierrez. All rights reserved, see [LICENSE](LICENSE).
