# Jelly Camera

A lightweight, ad-free camera app for the **Unihertz Jelly Star**. It provides direct
access to useful Camera2 features such as full-resolution 48 MP JPEG and RAW/DNG capture,
which are hidden or underused by the stock camera app.

The app works offline and has no ads, analytics, or accounts. Photos are saved to
`DCIM/JellyCamera`.

## Why it exists

The Jelly Star has a 48 MP rear camera, but the stock app often produces soft or noisy
photos and does not expose everything available through Camera2. On Jelly Star EEA
firmware, third-party apps can request:

- JPEG output up to **8000×6000 (48 MP)**
- **RAW/DNG** sensor output
- Autofocus with tap-to-focus metering
- Exposure compensation and flash control
- Camera metadata including the reported ISO, exposure, focus, and hardware-level ranges

Resolution is only part of image quality. Apps such as Google Camera also align and merge
several frames for HDR and noise reduction. Jelly Camera does not include that kind of
multi-frame processing. It uses the camera pipeline provided by the phone.

## Capture modes

### Quality

The everyday JPEG mode. It selects the best 4:3 output below roughly 12.5 MP. On the EEA
firmware that is **3264×2448 (8 MP)**. It creates smaller files and is the better default
for indoor and lower-light photos.

### 48 MP

Requests the largest JPEG size exposed by the camera, which is **8000×6000** on Jelly Star
EEA firmware. It is most useful in bright light with a steady hand. The larger file will
not necessarily contain more useful detail in poor lighting.

### RAW

Saves the sensor output as a DNG file. RAW bypasses most JPEG processing and needs to be
developed in a RAW editor.

## Interface

The default view keeps the Jelly Star's 3-inch screen focused on the viewfinder:

- Current capture mode, Flash, and Controls at the top
- Exact active output resolution above the shutter
- Large shutter and camera-flip controls at the bottom
- Tap anywhere in the viewfinder to focus

Open **Controls** for resolution, JPG/RAW format, exposure compensation, grid visibility,
and the live camera capability report. The panel closes when you tap the viewfinder or
take a photo.

Flash is a forced still-photo flash when selected; it is not a continuous torch. The
control is disabled automatically for cameras without a flash. After saving a
flash-enabled photo, the status message reports whether Camera2 confirmed that the
flash fired.

## Privacy

The app only requests `android.permission.CAMERA`. Android MediaStore handles saving, so
it does not need broad storage access. There is no Internet permission.

## Build and install

Open the project in Android Studio and run it on a connected device, or use an installed
Android SDK from the terminal:

```sh
./gradlew installDebug
```

The project targets Android 15 APIs and supports Android 10 and newer.

## References

- [Official Jelly Star specifications](https://www.unihertz.com/products/jelly-star)
- [Camera2 capability reference](https://developer.android.com/reference/android/hardware/camera2/CameraCharacteristics)
- [Reported Jelly Star camera outputs](https://www.camerafv5.com/devices/manufacturers/unihertz/jelly_star_jelly_star_0/)
