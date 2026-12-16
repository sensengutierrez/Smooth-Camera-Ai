# LumaCam

An Android camera with live LUT looks for photos and video. Android 10 or newer.

Photo, portrait (AI or a focus spot without AI), night, video, cinematic, time-lapse, slow motion and WORLD (one full turn becomes a tiny planet, a tunnel and a panorama). iPhone-style finish with adjustable clarity, AI Enhance, three-shot HDR, fisheye and planet lens effects, and manual controls.
The AI (Google ML Kit) runs on the phone; photos are not uploaded.

- **Download:** newest APK under [Releases](../../releases/latest). The app offers later updates by itself.
- **LUTs:** 3D `.cube` files. In the app: LUT, then + Add LUT. The folder is set in Settings.
- **LUTs on the site:** add a `.cube` file to `docs/luts` and it is listed automatically.

Every push to `main` outside `docs/` builds, tests and publishes a new version. Releases need the
`LUMACAM_SIGNING` secret; without it the build only runs as a check.

The bundled looks are made by `tools/make_luts.py`.
