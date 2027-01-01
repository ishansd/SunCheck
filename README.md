# SunCheck — 10-Second Terrace Solar Checker

An idiot-proof Android app that measures real rooftop & terrace solar potential — accounting for **actual trees, parapet walls, water tanks, and neighboring structures** that satellite calculators miss.

## Install & Auto-Update via Obtainium

1. Install **[Obtainium](https://github.com/ImranR98/Obtainium)** on your Android phone.
2. Tap **Add App**.
3. Paste the repository URL:
   ```text
   https://github.com/ishansd/SunCheck
   ```
4. Leave defaults (Obtainium automatically detects `SunCheck-v*.apk` on GitHub Releases) and tap **Add** → **Install**.

Whenever a new `v*.*.*` release tag is pushed, Obtainium automatically notifies you and installs the signed upgrade in place.

### Optional: Direct Obtainium JSON Import
In Obtainium → **Import/Export** → **Obtainium Import** (or paste URL directly):
```json
{
  "id": "com.ishansd.suncheck",
  "url": "https://github.com/ishansd/SunCheck",
  "author": "ishansd",
  "name": "SunCheck",
  "additionalSettings": "{\"apkFilterRegEx\":\"SunCheck-.*\\\\.apk\"}"
}
```

## How to Use on Your Terrace

1. Stand at the terrace spot where you want panels (hold phone at planned panel height) and tap **Start Terrace Scan**.
2. Slowly turn in a circle (focusing **East → South → West**). An on-device **11.3 MB Apache-2.0 `PP-MobileSeg-Base` ADE20K (150-class, FP16 ONNX with fused ArgMax)** semantic segmentation model runs 100% offline via ONNX Runtime (MIT) with zero calibration — cleanly separating **Sky (Green)** from dark storm clouds, **Trimmable Trees/Palms (Amber)**, and **Buildings/Parapet Walls (Red)**.
3. *(Optional)* If steel rebar throws off your phone's compass, aim the center reticle at the sun in daytime and tap **Sun Lock** to lock exact True North astronomically.
4. Tap **See My Solar Score** for your 0–100 score, #1 shadow culprit, interactive **Raise Panel Stand (+0–3 m)** simulator, INR/USD yearly savings, and **Copy PVGIS** export.

## Cutting a New Release

```bash
git tag v1.0.1
git push origin v1.0.1
```

GitHub Actions automatically runs unit tests, builds the signed `SunCheck-v1.0.1.apk`, and publishes a GitHub Release picked up by Obtainium.
