# HRV Breath

Open-source Android app for heart rate variability (HRV) and breathing training with a Polar H10 chest strap.
No Google services, no account, no internet permission. Works on de-googled Android (CalyxOS, GrapheneOS, LineageOS).

## Features

- Live heart rate, RMSSD (rolling 60 s) and beat-to-beat heart rate chart
- Breathing rate and breathing wave from the H10's chest accelerometer
- Breathing pacer with adjustable pace (3–18 breaths/min) and inhale/exhale ratio
- Pacer cues by sound and vibration, so you can train with the phone in your pocket
- Runs as a foreground service: measurement and recording continue with the screen off
- Automatic reconnect if the strap drops out
- Session recording to `Download/HRVBreath/*.csv` plus a session summary
- English and Polish interface

Other Bluetooth heart rate straps that send RR intervals work for heart rate and HRV; breathing from the accelerometer needs a Polar H10.

## Install

Download `HRVBreath.apk` from [Releases](../../releases) (or from the latest run under Actions → Build APK → Artifacts), open it on the phone and allow installing from this source.

Requires Android 10 or newer.

## Use

1. Put on the H10 with moistened electrodes. Close other apps connected to it (the H10 accepts one Bluetooth connection unless dual mode is enabled in Polar Flow).
2. Tap **Connect**, allow Bluetooth and notifications.
3. Optional: enable the pacer, set pace and inhale share, choose sound and/or vibration.
4. Tap **Start recording**; tap **Stop and save** to get the summary and the CSV file.

Breathing rate from the accelerometer is accurate sitting or lying still and approximate while walking.

## CSV format

Same layout as [OpenHRV](https://github.com/JanCBrammer/OpenHRV): `event,value,timestamp`.

| event | value |
|---|---|
| InterBeatInterval | RR interval, ms (every beat, including rejected ones) |
| Artifact | RR interval rejected by the artifact filter, ms |
| RMSSD | rolling RMSSD over the last 60 s, ms |
| HeartRate | heart rate reported by the strap, bpm |
| BreathSignal | breathing signal: chest acceleration along the sensor's z axis with gravity removed, mG, 10 Hz |
| BreathingRate | breaths per minute, every 5 s (not while moving) |
| Motion | 1 when body movement starts (breathing not measurable), 0 when it ends |
| PacerRate / PacerInhaleShare | pacer settings when recording starts or settings change (0 = pacer off) |

## Build

Every push to `main` builds the APK with GitHub Actions. Pushing a tag such as `v0.1.0` also publishes a release with the APK attached.

Local build: Android SDK + JDK 17, then `gradle assembleRelease`.

**Signing:** test builds are signed with `keystore/test-signing.jks`, which is public in this repository. Before wider distribution, replace it with a private key stored in GitHub Secrets.

## Disclaimer

For training and self-observation only. Not a medical device.

## Credits

Breathing detection follows the real-time method of [Every Breath You Take](https://github.com/kieranabrennan/every-breath-you-take) by Kieran Brennan (MIT License).

## License

MIT, see [LICENSE](LICENSE).
