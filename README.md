<p align="center"><img src="screens/vigil-icon.svg" width="96" height="96" alt="Vigil CCTV icon"></p>

<h1 align="center">Vigil CCTV</h1>

<p align="center"><b>A spare phone as a security camera.</b><br>A free Android app. No adverts, no tracking.</p>

<p align="center"><a href="https://torusapps.com/vigil/"><b>Download Vigil CCTV APK</b></a> &nbsp;·&nbsp; <a href="https://torusapps.com/apps/">All Torus apps</a> &nbsp;·&nbsp; <a href="https://torusapps.com/vigil/privacy/">Privacy policy</a></p>

<p align="center"><img src="screens/vigil-1.webp" width="220" alt="Vigil CCTV screen 1"> <img src="screens/vigil-2.webp" width="220" alt="Vigil CCTV screen 2"> <img src="screens/vigil-3.webp" width="220" alt="Vigil CCTV screen 3"></p>

## Open source

Vigil is free and open source under the [GNU GPL version 3](LICENSE), with the additional terms in [NOTICE](NOTICE). Anyone can read the code, check what it does and build it themselves.

- **Source code:** the [`Vigil/`](Vigil/) folder.
- **How it is secured:** [SECURITY.md](SECURITY.md) explains what it protects against and how.
- **Every release is checked:** the [Verify release](../../actions/workflows/verify.yml) workflow builds Vigil from this code and confirms the published APK matches it file for file (apart from its signature).
- **Forks are welcome,** but they must keep the credit "Based on Vigil by Jonathan Jackson – torusapps.com" in their About screen, use their own name and icon, and stay under GPL-3.0.
- **Questions and ideas:** [Torus Apps community](https://github.com/CustomGPTer/torus-community/discussions).

### Build it yourself

JDK 21 and the Android SDK:

```
cd Vigil
echo "sdk.dir=/path/to/android-sdk" > local.properties
./gradlew :app:assembleRelease
python3 ../.github/verify_apk.py Vigil.apk app/build/outputs/apk/release/app-release-unsigned.apk
```

Without the signing files the build is left unsigned. The last line compares your build with an APK downloaded from torusapps.com or the Releases page.

## About Vigil CCTV

Vigil CCTV turns a phone you no longer use into a camera for your home, your pets or your site cabin. It spots people, vehicles and sounds, and saves clips to your own Google Drive.

### Watching

- **What it sees and hears:** People, pets, vehicles and any movement; smoke alarms, breaking glass, a baby crying, a dog barking and shouting.
- **Clips that start before the event:** Five seconds of lead-in, so you see the person walk in.
- **Zones and tripwires:** Watch only the area that matters, and be told when someone crosses a line.
- **Night and low light:** A brighter picture as it gets dark, a night mode, and the torch on detection.
- **Up to four cameras:** Each with its own name and settings, shown together on one screen.

### Answering back

- **Live view and talk-back:** A direct, encrypted link between your phones. Hold to talk or open a two-way call.
- **Deterrents:** A siren, a flashing torch and a spoken warning, by hand or on detection.
- **Alerts with a picture:** See what set the camera off before you open the app.
- **Widget and quick tile:** Arm or disarm from your home screen or the pull-down panel.

### Looking back

- **The day on one line:** A 24-hour timeline marked by what was seen.
- **The day in a minute:** A one-minute time-lapse of each day.
- **Web viewer:** Watch live, play recordings and arm or disarm from any modern browser.
- **A rolling recording:** A non-stop recording kept on the camera phone itself, if you want one.

### Privacy and care

- **Privacy masks:** Black out a neighbour's window or the pavement so it is never recorded.
- **Sound is your choice:** Decide for each camera whether sound is recorded.
- **Roles for each phone:** Full control or view only, for a child's or a relative's phone.
- **Looking after itself:** Tamper and health alerts, restarts after a power cut, and Wi-Fi only uploads.

> **Please read before you download:** Some uses of Vigil can break the law. [What the law says](https://torusapps.com/law/#vigil).

## Download the Vigil CCTV APK

- **Official download:** [torusapps.com/vigil](https://torusapps.com/vigil/), where you confirm you have read the note above before the APK downloads.
- **Needs:** Android 10 or later. **Works on:** phones, tablets, foldables.
- **Updates:** the free [Torus Apps](https://torusapps.com/torusapps/) app installs every Torus app and keeps them up to date.

## Privacy

| Adverts | Trackers | Internet access |
| :---: | :---: | :---: |
| None | None | Yes |

Full details: [privacy policy](https://torusapps.com/vigil/privacy/) and [terms of use](https://torusapps.com/vigil/terms/).

---

Vigil CCTV is developed by Jonathan Jackson and is one of the free Android apps at [Torus Apps](https://torusapps.com/), all with no adverts and no tracking. Questions: [hello@torusapps.com](mailto:hello@torusapps.com).

If it's useful to you, you can [buy me a coffee](https://torusapps.com/coffee?from=github). Even one helps, and nothing is ever locked.
