# Plume + Hue Sync

A fork of [Plume](https://github.com/aradhyas8/Plume_Launcher) that adds **Hue Sync**: the screen's colours on a Philips Hue
entertainment area (made for a Hue Play gradient lightstrip behind the TV), with no other app.

- A bulb on the top bar turns the sync on and off, along with the lights.
- Plume settings › Hue Sync: connect the bridge, pick the entertainment area, brightness, reaction.
- Starts with the TV, stops and switches the lights off when the screen goes off.
- Black bars left out, livelier colours, a dim glow in dark scenes, faster on cuts than on grain.
- Protected apps (Netflix, Disney+, Prime) show black to the screen capture: the lights stay dark there.

Code: `HueSync.kt` (capture and DTLS stream), `HueBridge.kt` (bridge REST API), the Hue block in `MainActivity.kt`.
The one dependency is BouncyCastle, for DTLS.

## Versions

Plume's version plus a fourth number for the fork: Plume 1.8 → `1.8.0.1`, `1.8.0.2`… Plume 1.9 → `1.9.0.1`.
`versionCode` is Plume's × 100 plus that number (11 → 1101).

The TV still checks Plume's releases and says when one is out (a toast, a dot on Plume settings, a line in Updates),
but it can't install one: the install button is gone and the app has no permission to install APKs. Take the
release into the fork (below), then install the fork's APK over ADB:
`adb install -r app/build/outputs/apk/release/app-release.apk`.

## Taking a new Plume release

```sh
git remote add upstream https://github.com/aradhyas8/Plume_Launcher.git   # once
git fetch upstream --tags
git merge v1.9          # or upstream/main
# conflicts: app/build.gradle.kts versions -> 1.9.0.1 and (Plume's code x 100 + 1)
./gradlew testDebugUnitTest assembleRelease
git push
```

## Publishing a release

Releases must be signed with the key already on the TV, or Android refuses the update. Today that is the debug key
of the Mac that built them (`~/.android/debug.keystore`, used when `keystore.properties` is missing): keep a copy.

```sh
./gradlew assembleRelease
cp app/build/outputs/apk/release/app-release.apk Plume.apk
gh release create v1.8.0.1 Plume.apk --repo maximechbt/Plume_Launcher --title "1.8.0.1"
```

The asset must be named `Plume.apk`: that is the name the in-app updater downloads.
