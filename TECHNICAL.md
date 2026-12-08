# Fake Meter Technical Overview

**English** | [中文版](TECHNICAL_BRIEF_cn.md)


This document describes the basic implementation of the two parts (the phone app and the Aroma plugin), the data exchanged between them, and the data exchanged between the plugin and the game. The details of the implementation are in the comments in the source code.

## 1. Overall flow

```
Phone sensor / Health Connect
        │
        ▼
App: record steps per minute → calculate calories → simulate altitude / merge hike height difference
        │
        ▼  FTP (ftpiiu)
sd:/wiiu/fake_meter/users/<account ID>/meter_data.txt
        │
        ▼
Plugin: read the file and answer with the Fit Meter protocol when the game accesses the infrared serial port
        │
        ▼
Wii Fit U game: sync as with a real Fit Meter and store the data in the user's save
```

The app and the plugin are never connected directly; the only thing they share is the file on the console's SD card. The plugin only runs while Wii Fit U is running (the Japanese, American and European versions, identified by title ID).

## 2. App

### 2.1 Data sources

- **Step sensor**: reads the system's cumulative step count and takes the difference between two readings. The difference is spread evenly over the minutes in that interval.
- **Health Connect**: reads the step records and spreads each one over the minutes it covers.

Each calendar day is stored as one file (`files/days/day-YYYY-MM-DD.json`) containing the day's steps, calories, steps per minute, altitude change per minute and the hike record.

### 2.2 Calories

Calories are calculated from the metabolism supplied by the game and the steps only:

```
kcal = metabolism × (2.4 × elapsed minutes / 1440 + 0.00035 × steps)
```

Several accounts may share the same steps, each recalculating with its own metabolism. Calories of the last few days are recalculated when the account is switched or the screen is refreshed.

### 2.3 Altitude

- **Simulation**: when a day's data is first created, a small climb is scheduled for every 1000 steps, followed by the matching descent, so that the cumulative altitude returns to 0 at the end of the day. Position and size follow from the date, so regenerating gives the same result.
- **Hike**: when the user records the start and end altitude, the difference between them is written into the minutes of the hike and replaces the simulated values of that interval.
- Checks before recording: a height difference of at least 3 m; at least 5 times as many steps as metres of height in that interval; no more than 600 m/h of climbing and 800 m/h of descending.

### 2.4 Exported content

At every sync the app compiles the last 7 days into a text file (format in section 3). Besides steps and altitude change, each minute carries two fields that are used only by the in-game graph:

- **METs**: metabolic equivalent × 10. The value follows the activity of the minute, with a small fixed wobble on top (derived from the minute number, so the value does not change when exported again), so that the bar graph in the game rises and falls like the one of a real Fit Meter.

  | Minute                                                    | METs × 10                                   |
  | --------------------------------------------------------- | ------------------------------------------- |
  | Sleeping (night, or no step for an hour before and after) | 9–14, rest class (grey)                     |
  | Sitting still during the day                              | 11–27, with occasional small rises and dips |
  | 1–59 steps per minute                                     | 17–22                                       |
  | 60 steps per minute or more                               | 19–33                                       |
  | Running                                                   | 38–55                                       |
  | Ascent / descent                                          | +3 / unchanged on top of the row above      |

  Running requires an average cadence of 130 steps per minute over 5 consecutive minutes; a burst of one or two minutes counts as walking.

- **Tag**: the activity type. It decides the colour of the bar in the game and is also the basis of the cumulative altitude challenge (only ascent tags count).

  | Minute                                          | Tag | Colour in the game |
  | ----------------------------------------------- | --- | ------------------ |
  | Ascent                                          | 15  | Orange             |
  | Descent                                         | 23  | Green              |
  | Running                                         | 6   | Red                |
  | 60 steps per minute or more                     | 3   | Light blue         |
  | Sleeping                                        | 0   | Grey               |
  | Everything else (sitting still, light activity) | 2   | Dark blue          |

Every minute of the last 3 days is written to the file, including minutes of sleep and rest; older days only contain minutes with steps or altitude changes. The MET graph in the app uses the same data and is drawn like the game draws it: 120 slots for the whole day, each one showing the highest value of its 12 minutes.

### 2.5 Sync

`SyncManager` does the following over FTP:

1. Lists the `users/<account ID>` directories on the console and reads each user's profile.
2. Reads the identity, personal data and Mii of the selected user and stores them on the phone.
3. Checks `owner.json` to confirm that this user is bound to this phone; otherwise the user is asked to rebind.
4. Generates `meter_data.txt` and uploads it to the user's directory, retrying up to 6 times on failure.
5. After the upload, verifies the file size and the beginning of the file to confirm that it was written completely.

## 3. Data definitions

### 3.1 Console SD card layout

One directory per console account:

```
sd:/wiiu/fake_meter/users/<account ID>/
    meter_data.txt    data uploaded by the app
    ids.bin           9 bytes: user ID, Fit Meter ID, pairing flag
    personal.bin      15 bytes: metabolism, daily calorie goal, average calories
    miiinfo.bin       Mii name and related information
    mii/bank0..7.bin  Mii bitmap, 400 bytes per block
    profile.json      summary of the files above
    owner.json        the phone this user is bound to
    pair.txt          record of the pairing moment (see 4.5)
    sync_state.txt    the values of each day at the last sync

sd:/wiiu/fake_meter/
    current.txt       current account; the app uses it to tell which user is selected
    console_tz.txt    console time zone
    fakemeter.log     plugin log
```

### 3.2 meter_data.txt

Plain text, one record per line:

```
# meter_data v2 rev=<sequence number> lines=<total lines>
# app_version=<app version>
# tz_offset_min=<phone time zone in minutes>
# export_epoch_min=<export time, minutes since 1970>
# export_utc=<export time, UTC>
# export_local=<export time, local>
# metabolism=<metabolism>
# calorie_goal=<daily calorie goal; 65535 when not set>
# avg_kcal=<average daily calories of the last 7 days>
# profile_account=<account ID>
# device_user_id=<user ID>
# device_samu_id=<Fit Meter ID>
D 2026-12-04 1614 104          ← date, steps of the day, calories of the day; newest date first
M 29959000 112 24 3 0          ← minute, steps in that minute, METs×10, Tag, altitude change (metres)
# end=1
```

- The minute of an `M` line is the absolute number of minutes since 1970, counted from 0:00 of the day; minutes that have not happened yet are never included.
- A negative altitude change is written as a negative number.
- The last line, `# end=1`, marks a complete file. If the plugin does not receive this line, it does not use the file.

## 4. Plugin

### 4.1 Start-up and routing

When the game starts, the plugin reads the current console account and the user ID and Fit Meter ID stored in that account's save, and sets its working directory to `users/<account ID>/`. The directory is determined again when the account changes. In the Aroma configuration menu the plugin offers a switch for each account; when it is off the plugin stays out of the way and the physical Fit Meter works as usual.

### 4.2 Taking over the infrared link

The plugin replaces the infrared interface calls in the game process (connect, send, receive, disconnect), so that the game no longer talks to the infrared hardware of the GamePad but to a virtual device provided by the plugin:

1. The game opens a connection; the plugin answers that it succeeded.
2. The game sends a command; the plugin parses it and prepares the answer.
3. The game reads the data; the plugin sends it in fixed-size chunks and paces the transfer so that the speed is close to a real Fit Meter.

### 4.3 Pairing

During pairing the game writes identity data, personal data, the Mii and more to the Fit Meter. The plugin stores these in the current account directory (see 3.1) for the app to read. Two kinds of data are only acknowledged and not stored: the clock setting and the UI localisation data, which a virtual Fit Meter has no use for.

When the pairing is cancelled in the game or the Fit Meter registration is deleted, the plugin clears the identity and data files in that account directory.

### 4.4 Sync

At every sync the game reads the items in the table below, one after the other. When it reads the minute data, it specifies how many minutes it wants, namely the time since the last sync plus a margin of 10 minutes, capped at 7 days (10080 minutes).

| Command | Content       | Answer of the plugin                                                              |
| ------- | ------------- | --------------------------------------------------------------------------------- |
| `0x00`  | Identity      | User ID, Fit Meter ID and pairing flag from `ids.bin`; all `0xFF` when not paired |
| `0x01`  | Time          | The console's current time                                                        |
| `0x02`  | METs          | Byte stream: METs × 10 per minute, zero-run compressed (see below)                |
| `0x03`  | Altitude      | Byte stream: altitude change per minute, in metres, zero-run compressed           |
| `0x04`  | Activity type | Byte stream: one Tag per minute, zero-run compressed                              |
| `0x05`  | Calories      | One 16-bit value per day                                                          |
| `0x06`  | Steps         | One 16-bit value per day                                                          |

Write commands:

| Command | Content         | Handling                    |
| ------- | --------------- | --------------------------- |
| `0x80`  | Identity data   | Saved as `ids.bin`          |
| `0x81`  | Clock setting   | Acknowledged only           |
| `0x82`  | UI localisation | Acknowledged only           |
| `0x83`  | Mii bitmap      | Saved to `mii/` in 8 blocks |
| `0x84`  | Mii information | Saved as `miiinfo.bin`      |
| `0x85`  | Personal data   | Saved as `personal.bin`     |

Conventions of the answers:

- Every byte between the game and the plugin is XORed with `0xAA`, and every packet ends with a CRC-8 checksum.
- Minute data is ordered from newest to oldest; the most recent minute comes first.
- For minutes without data, METs are reported as 20, Tag as 2 and altitude change as 0.
- The game's minute-stream decoder interprets a value byte followed by `0x00` as a run of that many zero minutes (two bytes consumed), skips `0xFE` and `0xFF` without occupying a minute, treats `0xFC`/`0xFD` as day separators and drops a leading `0x00`. All three minute streams (METS, altitude, Tag) must therefore run-length encode consecutive zero minutes as the two bytes "repeat count (at most 249), `0x00`", and the stream is padded to the requested length with `0xFF`.
- In the altitude stream, a positive change is the value itself and a negative change is encoded as `0x7F − change` (−120 m becomes 0xF7); values are clamped to −120…+127 so that no data byte collides with a control byte.
- If a minute stream is not zero-run compressed this way, the decoder misreads it: raw `0x00` bytes (for example the Tag of a sleep minute) are swallowed, the following minutes shift, and on multi-day syncs earlier days lose their climb totals. This applies equally to all three streams.
- The calories and steps of a day are reported as the day's totals, not as the increase since the last sync. The game only counts the part that exceeds the value at the last sync as "transferred".
- Days without data are marked `0xFFFF`; the game skips them.

**The plugin only answers when there is new data.** While the game waits on the sync screen, the plugin checks every few seconds whether `meter_data.txt` has been updated and only accepts a connection when it has. You can therefore start the upload from the phone after entering the sync screen in the game.

### 4.5 Pairing record

After a pairing is completed, the game resets the last sync time of the account, so the first sync reads a full 7 days of data. The app's data is shared by all accounts, so without further handling the 7 days before the pairing would go into the new account as a whole. The plugin therefore writes `pair.txt` when the pairing succeeds, recording the moment of pairing and that day's values. From then on, for this account:

- Days before the pairing day are not reported.
- On the pairing day, only the part added after the pairing is reported.
- Minutes before the pairing moment are reported as rest and produce neither altitude nor challenge progress.

Deleting `pair.txt` restores the inheritance of the full history for that account.

### 4.6 Time and time zone

`M` lines use absolute time, while the game interprets the minute data in the console's local time, so the plugin needs to know the console's time zone. The console does not provide it directly. The plugin determines it by comparing the export time in the app's file (which carries both absolute and local time) with the console's clock, and saves it to `console_tz.txt` for later use. If the two differ by more than 2 hours, the automatic detection is abandoned.

## 5. Code map

| Content                                                       | Location                                                                                                                     |
| ------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------- |
| Step recording, calories, altitude simulation, export file    | `DayStore`, `AltitudeSim`, `MeterFile` under `android/app/src/main/java/com/avin/fakemeter/`                                 |
| User interface                                                | `MainActivity`, `SettingsActivity`, `HikeActivity`, `HistoryActivity`, and the strings under `res/values/`, `res/values-zh/` |
| FTP sync                                                      | `SyncManager`, `FtpClient`                                                                                                   |
| Plugin entry, infrared interface replacement, account routing | `plugin/src/main.c`, `route.cpp`                                                                                             |
| Protocol answers                                              | `plugin/src/meter.c`                                                                                                         |
| Configuration menu, file I/O, logging                         | `plugin/src/fm_config.c`, `fm_io.c`                                                                                          |
