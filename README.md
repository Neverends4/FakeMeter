<p align="center">
  <img src="docs/Fake.png" alt="fake" width="256">
</p>

# Fake Meter — Use Your Phone to Simulate a Wii U Fit Meter

**English** | [中文说明](README_cn.md)


Use an Aroma plugin and Android apk to simulate the Fit Meter, so **Wii Fit U** syncs with data from an Android phone and you can build up steps and altitude for the Fit Meter challenges.

> The purpose of this project is only to emulate a Fit Meter so that players can access the related optional features. The data it transfers is made as plausible and accurate as reasonably possible, but it will never match the physical Fit Meter 100%.
>
> This project is not affiliated with Nintendo. Wii U, Wii Fit U and Fit Meter are trademarks of Nintendo, mentioned here only to describe compatibility.

## Features

- Reads steps from an Android phone (either the raw data of the step sensor `STEP_COUNTER`, or the Health Connect data pool; see **FAQ**) and calculates the calories burned each day using the metabolism the game assigns to each user

- Simulates the daily changes in the player's altitude; see **FAQ**

- Supports every Fit Meter-related feature of Wii Fit U: uploading daily calories, steps and altitude changes and unlocking all outfits and hats in the Fit Meter challenges. Once enough data has accumulated, the game also sets a daily calorie goal based on your calorie burn and your weight target

- Supports multiple users: different phones can be bound to different console users, so each user has their own emulated Fit Meter and the data never gets mixed up (In-game user switching support is limited, see **FAQ**)

- Fit Meter pass through mode. Disable the plugin for a user (set it to false) in the Aroma plugin settings and that user can use their physical Fit Meter as usual, so physical and emulated Fit Meters can coexist on the same console

## Installation

### Requirements

1. A Wii U console with the latest [Aroma](https://github.com/wiiu-env/Aroma) installed
2. [ftpiiu plugin](https://github.com/wiiu-env/ftpiiu_plugin) enabled; the app reads and writes files on the console through it
3. An Android phone with Android 10 or later and a step sensor

### Plugin

Copy `FakeMeter.wps` to the following location and restart the Wii U console once:

```
sd:/wiiu/environments/aroma/plugins/FakeMeter.wps
```

### Android app

Install `FakeMeter.apk`. Android 10 or later is required. Note that Android is about to introduce **Developer Verification**. For an unverified APK like this one, the "advanced flow" (a 24-hour waiting period before installation) is required from January 1, 2027. If that bothers you, blame Google, not me. Other major Android vendors (OPPO, vivo, Xiaomi, Honor and so on) already have similar procedures of their own.

<div align="center">
  <div style="display: flex; justify-content: center; align-items: center; gap: 40px;">
    <img src="docs/apken01.jpg" width="300" />
    <img src="docs/apken02.jpg" width="300" />
  </div>
</div>

**Permissions:**

| Permission                                                                                                     | Purpose                                                                                                                                                                                        |
| -------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Network access (INTERNET)                                                                                      | Connects to the Wii U console over FTP on the local network to read the user profile and upload data. The app does not contact any other network address                                       |
| Physical activity recognition (ACTIVITY_RECOGNITION)                                                           | Reads the phone's step sensor to count the daily steps                                                                                                                                         |
| Location (ACCESS_FINE_LOCATION / ACCESS_COARSE_LOCATION)                                                       | Used only for GPS positioning when reading the altitude in the hike record. No background location, and the location itself is never saved or uploaded                                         |
| Health Connect: all categories (steps, exercise, distance, calories, speed, elevation, heart rate, sleep) | Reads the data from Health Connect when it is selected as the step source                                                                                                              |

## First-time setup

1. On the Wii U, open the Fit Meter screen in Wii Fit U and choose "Register" to start pairing. The plugin captures the required data automatically and saves it to the SD card, and the game reports that a Fit Meter was registered.

2. Open the app on the phone and enter the Wii U's local IP address when prompted. ftpiiu uses port 21 and needs no user name or password.
   *Until the IP is filled in, the "History" and "Settings" tabs cannot be opened.*

3. The app reads and lists the users on the console together with their Mii. Select the right user; the app reads that user's profile and returns to the home screen. Step 1 must be completed first, otherwise "(not paired)" is shown after the user name and no data can be fetched.

## Daily use

- Carry the phone with you as usual to accumulate steps and altitude changes. If that is still inconvenient, a fitness tracker that can write to the Health Connect (HC) data pool can supply the steps instead; see **FAQ**.
- The next time you open Wii Fit U, the game goes to the Fit Meter sync screen automatically. Open the Fake Meter app and tap "Sync"; the steps, altitude changes and calories accumulated so far are uploaded to the console. The plugin picks up the new data automatically and passes it to the game. You can then view the data in the game and enter the Fit Meter challenges to complete them with the steps and altitude you have accumulated.
- Note: the game allows at most **7 calendar days** between two syncs. Syncing after a longer interval may lead to unexpected results. Never goes beyond it if you treasure your save data!

### Hike record

Start and end altitude of a hike can be recorded manually in the hike record to further fill the altitude change if required:

1. Before the hike, tap "Read altitude", wait for the phone to get a GPS fix, then tap "Set start".
2. After the hike, tap "Read altitude", wait for the GPS fix, then tap "Set end".
3. The start and end points can only come from a GPS fix. Once set they cannot be changed, and **only one hike can be recorded per day**.
4. For a hike that crosses midnight, the end point can be recorded the next day; the height difference is split between the two days in proportion to their steps.

The hike record has a few restrictions to keep the data plausible: a height difference below 3 m is ignored; every metre of height needs at least 5 steps; and the climbing and descending speed must stay within reasonable limits. The idea is to encourage real hiking and climbing rather than gaining altitude with an elevator, these restrictions can be of course easily bypassed...

### Switching to a new phone or reinstall

Each console user can only be bound to one phone. After switching phones, reinstalling or clearing the app data, the app shows "This user is bound to another phone"; tap "Rebind to this phone" to continue. The app does not actually limit binding or rebinding, but it is still recommended to keep one phone for one console user and not rebind back and forth, so that the uploaded data stays consistent.

## Plugin settings

Fake Meter can be found in the Aroma plugin configuration menu:

<p align="center">
  <img src="docs/pluginen.png" alt="pluginen" width="512">
</p>

- **The plugin can be enabled or disabled for each user individually**: when set to **true**, the plugin intercepts the infrared data and emulates a Fit Meter for that user; when set to **false**, that user can use a physical Fit Meter as usual.
- **Raw data capture**: logs the raw communication between a physical Fit Meter and the console, for debugging. It is only valid for users whose plugin is set to **false**.

## FAQ

- **Q1: Is this a vibe coding project?**

- A1: Yes. I came up with the initial idea of a console plugin plus a phone APK, all of the code was written by AI, and I then debugged it on real hardware over many rounds, feeding the results back to the AI until it reached its current state.

- **Q2: What is the difference between the step sensor and Health Connect as the data source? When should I use Health Connect?**

  A2: By default, Android 14 and later come with Health Connect built in, but the only device writing to it is the phone's own step sensor. In that case the step sensor and Health Connect should return exactly the same steps. However, not every phone ROM includes Health Connect, and on Android below 14 the Health Connect APK has to be installed manually, which is why the step sensor is the default data source — 99% of Android phones available since 2020 should have this sensor.
  
  Health Connect has many advantages: not only the day's steps are not lost when the phone reboots, but Fake Meter can also access step speed and use it as the basis to render METs curve. For this reason, as long as Health Connect is supported by your phone, choose it as the data source even the only thing writes to it is the phone's step sensor. You can check if Health Connect is supported in the Setting (manual authorization required).
  
  If you have a fitness tracker that writes to HC (can be achieved by installing GadgetBridge with a supported device), remember to choose it as the data source instead of the phone in the setting, so that the app can use its steps, sleep, speeds and other data to draw a more meaningful METs curve and have a more solid calculation basis. A fitness tracker avoids the lost steps when you leave the phone behind, and is the most convenient and most modern way to use the app. **-- Note that the app's support for activity calories from HC is currently limited.**

- **Q3: Why are the daily altitude changes simulated?**

  A3: The physical Fit Meter has a barometer that derives altitude changes from air pressure, which is how it measures the height you climb. Most Android phones do not have this sensor (only the Google Pixel, the Samsung S series and a few other flagships do), so the app combines two methods to "simulate" altitude changes:
1. Every 1,000 steps produce a simulated altitude change of 3–4 m

2. Before and after a hike, the real height difference can be added manually with a GPS fix (with a few restrictions; see **Hike record** above)

- **Q4: The plugin reports that there is no new data when syncing**

  A4: Today's steps have not changed yet, or you have not synced the latest data from the app. Tap "Sync" in the app and try again.

 - **Q5: I cannot see the daily calorie goal set by the game**

   A5: Tap "Sync" in the app and try again, another sync is required to fetch calorie data set by the game. 

- **Q6: The app reports that connecting to the console failed**

  A6: Check that the console is on, that the IP address is correct and that the ftpiiu plugin is enabled. The console cannot be reached for two or three seconds while a game is starting or closing; wait a moment and try again.

- **Q7: Fit Meter sync failed after in-game user switching**

  A7: Due to the restriction of current plugin design, in-game user switching is not supported. You can either: exit game, switch user in the Wii U OS, reenter the game and sync; or call out FakeMeter plugin config menu and set **the user before switching** to false and sync again, note it is the user before the switching, as the plugin only identify user upon entering the game. Remember to set the user back to true after the switch and sync.

- **Q8: You have ruined this game...**

  A8: I have merely provided a way to access the optional features of the game without a physical Fit Meter. Whether and how to use it is up to you.

- **Q9: Fine, then I want to ruin the game even further...**

  A9: All the source code is in this repository; change whatever you like. Climbing Mount Everest in a single day in the game is possible if you wish. Just back up your save file first in case you feel regret XD
  

## To do: Improve the handling of Health Connect data


## Possibly to do: Physical barometer sensor support

After I got hands on a phone with it...


## Unlikely to do: iOS support/Pairing of two Fake Meter apps



## Building from source

The two parts are independent and can be built separately.

- **Plugin**: requires devkitPro (devkitPPC + wut), WiiUPluginSystem and libnotifications. Run `make clean && make` in the `plugin/` directory; the result is `plugin/FakeMeter.wps`.
- **App**: requires JDK 17 or 21 and Android SDK Platform 35. Run `./gradlew clean assembleDebug` in the `android/` directory; the result is `android/app/build/outputs/apk/debug/app-debug.apk`.

When building the app more than once, use `clean`, otherwise the size of the APK doubles.

## Disclaimer

This project is for personal use by players who own a legitimate copy of the game and the console. It contains no Nintendo code, assets or keys, and does not provide game downloads. Any save data or account problems caused by using this tool are the responsibility of the user.

The code is released under the MIT license; see [LICENSE](LICENSE).
