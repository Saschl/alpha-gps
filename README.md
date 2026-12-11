# Alpha GPS

**Website: [alphagps.app](https://alphagps.app)** — features, supported cameras and FAQ.

<p>
  <a href="https://apps.apple.com/us/app/alpha-gps-camera-geotagging/id6760982303"><img width="144" height="48" alt="Download on the App Store" src="Download_on_the_App_Store_Badge_US-UK_RGB_blk_092917.svg" /></a>&nbsp;
  <a href="https://play.google.com/store/apps/details?id=com.saschl.cameragps"><img width="162" height="48" alt="Get it on Google Play" src="https://github.com/user-attachments/assets/775cb6fc-a297-4208-9249-43291c52d045" /></a>&nbsp;
  <a href="https://f-droid.org/packages/com.saschl.cameragps/"><img width="161" height="48" alt="Get it on F-Droid" src="website/public/branding/fdroid-badge.svg" /></a>
</p>

You can also get the Android APK
from [GitHub Releases](https://github.com/Saschl/alpha-gps/releases) and install it directly on your
phone, or add the repository URL to Obtainium.

<a href="https://hosted.weblate.org/engage/alpha-gps/">
<img src="https://hosted.weblate.org/widget/alpha-gps/svg-badge.svg" alt="Übersetzungsstatus" />
</a>


## What is it?

App for transmitting location data to sony cameras. I was fed up with the official app and found a python script (https://github.com/anoulis/sony_camera_bluetooth_external_gps) that got the protocol right, so I thought let's make a better app.

Also big thanks to https://github.com/mlapaglia/AlphaSync which provided insights into how to enable the functionality for devices that use the Sony creators's app instead of Imaging Edge.

It makes use of the companion device manager APIs of Android which *should* provide a reliable way to launch the transmission even when the app is in the background and the screen is off. However, due to limited devices, there might be differences. I have tested Android 10, 12, 13, 15 and 16 up to now, but your mileage may wary

> [!NOTE]
> I will move and add documentation to the new webpage at https://alphagps.app in the future


## Error monitoring with Sentry

<a href="https://sentry.io/">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="website/public/branding/sentry-light.svg" />
    <img src="website/public/branding/sentry-dark.svg" width="200" alt="Sentry" />
  </picture>
</a>

Alpha GPS uses [Sentry](https://sentry.io/) for error monitoring. The iOS and Google Play versions
use Sentry for crash reports and diagnostic logs to help find and fix bugs. Reporting is opt-in and
can be disabled in settings at any time. The F-Droid version does not include Sentry.

## Prepare a source checkout

Before building Android, initialize the pinned libheif and libde265 source submodules:

```bash
git submodule update --init --recursive
```

Run this again after pulling changes that update the dependencies. Native builds use these local
sources without downloading dependencies. F-Droid build recipes must enable `submodules: true`.

## How can I contribute?
As the project is open source, contributions are welcome! Just check out the repo, open Android Studio and create a Pull Request.

For a walkthrough of the connection layers, sessions, live view, photo transfer, and coroutine
lifetimes, start with the [Wi-Fi architecture guide](docs/wifi-architecture.md).

If you wish to improve the translations, the project is also available on Weblate. Check it
out [here](https://hosted.weblate.org/engage/alpha-gps/)

iOS permission messages use the String Catalog `iosApp/alphagps/InfoPlist.xcstrings`. A separate
Weblate component can translate `localization/ios/*.xliff` using **XLIFF 1.2 with Apple
extensions**. The local bridge exports/imports these files with Xcode while preserving the catalog
format; no legacy `.strings` files are needed.
See [the iOS localization bridge](tools/ios_localization/README.md) for commands, Weblate settings,
source-update ordering and adding languages.

If you want to contribute financially, consider supporting my work via [Buy Me A Coffee](https://buymeacoffee.com/wj8tism4dq)

<a href="https://buymeacoffee.com/wj8tism4dq"><img width="244" height="54" alt="bmc-brand-logo" src="https://github.com/user-attachments/assets/59ffdcd5-d287-479f-b067-d97b67519691" /></a>


## How does it work?

### Associate the device
- Make sure you grant the app the needed permissions. Background location is important so that the app runs properly when the phone is not in use.
- Select Start and follow the instructions. Make sure bluetooth is turned on and the camera is in coupling mode (if it was not coupled before already, then this step is not neccesary). The app should prompt you to bond the device if needed.
- After selecting the device, it should appear on the list of associated devices and will start transmitting the location data.
- When turning off the camera, the transmission will stop. Once android realizes the device is gone, the service will also be destroyed, releasing any resources the app uses.
- Check the logs if any issues are found and post them here.

## It doesn't work!

As always with Android, not all devices are created equal. Different manufacturers might implement Android features differently or even produce bugs while doing the customizations. For troubleshooting you can try the following steps.

- Turn off the camera - wait one minute - turn it on again
- Remove the association and try again (tap on the device on the main screen to get to this option)
- Check if any battery optimizations are active (those shouldn't hurt the app, but one never knows). Also see https://dontkillmyapp.com for instructions
- Use the "Always On" mode. In the device details screen (accessible by tapping the device name on the main screen), enable the "Always on" toggle. This will start a Foreground Service which will stay active as long as the option is enabled. This might potentially use more battery, but I have optimized it that it more or less idles when the camera is not connected. That means:
   - No location data will be accessed
   - No transmission of data is performed
until the device is connected again (this will happen automatically once the camera is turned on again, no action required from your side!

### Still no luck?
 - Feel free to open an issue here on Github and paste the logs if possible (accessible from the main screen by clicking on the icon with the three lines). I will take a look then

## Which cameras are supported?

Sony cameras that support Bluetooth location linking with Imaging Edge Mobile or Creators' App
should work. GPS geotagging has been confirmed on these models:

- A1
- [A7 III](https://github.com/Saschl/alpha-gps/issues/260)
- [A7 IV](https://github.com/Saschl/alpha-gps/issues/301)
- [A7 V](https://github.com/Saschl/alpha-gps/issues/79)
- A7C II — confirmed by email.
- [A7CR](https://github.com/Saschl/alpha-gps/issues/362#issuecomment-7317028584)
- [A7R III](https://github.com/Saschl/alpha-gps/issues/95#issuecomment-5609520240) — enable
  **Location Info. Link** in the camera menu.
- [A7R IV](https://github.com/Saschl/alpha-gps/issues/161#issuecomment-4557857560) — use **Location
  Info. Link** with Bluetooth remote control off.
- [A7R V](https://github.com/Saschl/alpha-gps/issues/199)
- [A7R VI](https://github.com/Saschl/alpha-gps/issues/368) — GPS geotagging, remote shutter and
  time correction confirmed; Wi-Fi features did not work.
- [A99 II](https://github.com/Saschl/alpha-gps/issues/294) — GPS confirmed; remote control, time
  correction and area adjustment were disabled in the report.
- [A6100 (ILCE-6100)](https://github.com/Saschl/alpha-gps/issues/313) — the report confirms
  geotagging and shutter control when used separately.
- [A6400](https://github.com/Saschl/alpha-gps/issues/195)
- [A6500](https://github.com/Saschl/alpha-gps/issues/301) — geotagging confirmed; other features are
  limited by the camera's capabilities.
- [A6700](https://github.com/Saschl/alpha-gps/issues/294)
- [RX100 VI](https://github.com/Saschl/alpha-gps/issues/362#issuecomment-7292317660)
- [RX100 VII](https://www.reddit.com/r/RX100/comments/1siwhba/comment/ofxuh1u/) — set **Bluetooth
  Rmt Ctrl** to **Off** for geotagging. One Android user reported inconsistent tagging
  in RAW+JPEG mode.
- [ZV-1](https://github.com/Saschl/alpha-gps/issues/100)
- [ZV-E1](https://github.com/Saschl/alpha-gps/issues/303#issuecomment-6322840890)
- [ZV-E10](https://github.com/Saschl/alpha-gps/issues/67#issuecomment-3678222970)
- [DSC-HX99 / DSC-RX10 IV](https://github.com/Saschl/alpha-gps/issues/376) — GPS geotagging and
  automatic reconnection confirmed; the reporter notes the other features were not tested in
  depth.

These are user reports of geotagging, not a guarantee that every model supports remote shutter or
all time-sync options. Wi-Fi-only models such as the
[A6000](https://github.com/Saschl/alpha-gps/issues/236) cannot use Bluetooth geotagging. Reports are
welcome, as I do not own all
cameras! [Share your results](https://github.com/Saschl/alpha-gps/issues).


<img width="242" height="512" alt="unnamed (1)" src="https://github.com/user-attachments/assets/0ee0e403-70a1-431c-bb68-99ddf03b95c3" />

<img width="242" height="512" alt="unnamed (3)" src="https://github.com/user-attachments/assets/7acf30f5-3bbd-4d66-a5c0-bd779c47ccc8" />
<img width="242" height="512" alt="unnamed (4)" src="https://github.com/user-attachments/assets/60c69256-10be-4422-8864-525b146d174f" />
