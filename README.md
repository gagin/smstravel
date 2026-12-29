# smstravel

An Android app that forwards the SMS messages a phone receives to your own Telegram bot, so you can leave your SIM at home and still get your 2FA codes while you travel. It also keeps a log file, for example in Google Drive, in case you lose access to Telegram.

- Messages go straight from the phone to Telegram: no middleman server, account, ads or analytics.
- Each message is saved on the phone first, then retried for up to 7 days if the internet is down.
- A daily "alive" message, plus alerts for low battery and restarts, so you notice when something breaks.
- Optional forwarding of RCS chats from Google Messages.

Needs Android 8 or later. This is a personal project, tested mainly on an Android 12 emulator, with basic checks on Android 16. **Test it thoroughly on your own phone before you depend on it**, and keep another way to sign in to anything important.

## Install

1. Download [`apk/smstravel-1.7.0.apk`](apk/smstravel-1.7.0.apk) on the phone and open it. Allow installing from that source when asked. The checksum is in [`apk/SHA256SUMS`](apk/SHA256SUMS).
2. **Android 13 and later:** if Android refuses the SMS permission, open the app's page in system settings, then ⋮ → **Allow restricted settings**, and try again.
3. Open **smstravel** and tap each ❌ row under **Permissions** until all are ✅.

## Set up

1. **Telegram:** message `@BotFather`, send `/newbot`, and copy the token. Open your new bot and press **Start**. In the app, paste the token, tap **Find my chat**, then **Save and send test to Telegram**. Use a bot that does nothing else.
2. **Log file:** tap **Create log file**, choose **Google Drive** in the ☰ menu, pick a private folder and tap Save. The app writes a test line and reads it back.
   If a ❌ Drive row appears, tap it and set Drive's battery use to **Unrestricted**. Also allow Drive background data. Otherwise Android can hold back uploads while the phone is idle.
3. **SIM PIN:** turn it off, if the SIM has one. Otherwise the SIM stays locked after a restart.
4. **RCS chats** are not SMS, so Android does not pass them to this app. Do one of these:
   - Turn RCS off in Google Messages (profile picture → Messages settings → RCS chats), and on any other phone where this number uses it. This is the most reliable.
   - Or tap **Optional: also forward RCS chats** and grant notification access. The app then reads Google Messages' notifications.

## Decide about the screen lock

**With a PIN, pattern or password, nothing is forwarded after a restart until someone unlocks the phone.** Android itself holds SMS back from apps until then. The app can only send you a "restarted and is locked" alert. The held messages are forwarded after the unlock.

| | Screen lock on | No screen lock |
|---|---|---|
| After a restart | Stops until someone unlocks the phone | Carries on by itself |
| If someone gets hold of the phone | They need the PIN | They can open everything on it |

If nobody can unlock the phone while you are away, consider no screen lock, but then sign the phone in to a separate Google account that holds nothing else, and share the log folder from it with your main account. Without a SIM PIN, a screen lock does not protect new codes anyway: someone holding the phone can move the SIM to another one.

### Phones that restart themselves

Google has announced an optional Android feature that restarts a phone left locked for 3 days in a row. With a screen lock on, that would stop forwarding in the middle of a trip. It was [announced as part of Google Play services](https://9to5google.com/2025/04/16/android-auto-restart-security/), so an older Android version may not rule it out. It is also part of [Advanced Protection](https://support.google.com/android/answer/16339980), as "Inactivity Reboot". Where to look:

- **Android 16 and later:** Settings → Security & privacy → Advanced Protection. The app reads this and warns you if it is on. Turn it off on this phone.
- **Samsung:** Settings → Security and privacy → More security settings → [Inactivity restart](https://www.androidpolice.com/your-galaxy-s26-restart-itself-after-72-hours/), reported on the Galaxy S26. Apps cannot read it.
- **Others:** search Settings for "restart" and "reboot". There may be no visible setting, and apps cannot tell.

To check your phone, unlock it once, then leave it locked for at least 4 full days. The app and its "alive" messages show how long the phone has been running since its last restart.

## Before you travel

1. SIM in the phone, charger plugged in, Wi-Fi reconnects by itself after being switched off and on.
2. All permissions ✅, no red text on the screen.
3. Both test buttons succeed, and the log line is visible **from another device**.
4. With the phone untouched for an hour, a real SMS from another phone arrives in Telegram, and in the log file as seen from another device.
5. The "alive" message arrives the next day.
6. Restart the phone and do not touch it. With no screen lock, a new SMS should be forwarded. With one, the "restarted and is locked" alert should arrive, and messages should follow once you unlock it.
7. With a screen lock on, the phone has passed the 4-day test above.
8. Automatic system updates are off, if the phone allows it (Developer options).
9. Your carrier will still support the phone while you are away. Networks that shut down 3G may drop phones they have not certified for VoLTE.
10. Turn off any other SMS forwarding app, or you get every message twice.

## What to expect

- **Retries:** after 1, 5, 15 and 60 minutes, then 3 hours, then every 6 hours. After 7 days a message is marked failed. A bad token fails at once; fix it and tap **Retry now**.
- **Alive message:** daily, or every 12 hours. If it goes missing, something is wrong.
- **Battery alerts** at 30% and 15% when not charging, which means the charger or its timer has failed.
- **Flat battery:** the phone probably will not turn itself on when power returns. Someone has to press the button.
- **RCS** takes about 10 seconds longer, because the app first waits to see whether the message also arrives as an SMS. It shows the contact name instead of the number. It misses muted conversations, a conversation that is open on the screen, and pictures. Leave Google Messages' notifications on.
- **MMS** is not forwarded or logged, unless RCS forwarding is on and the message has text.
- **Android 17 and later:** codes in the formats that websites and apps fill in automatically (such as a last line like `@bank.com #123456`) reach this app three hours late. Other code messages should not be delayed, because the app targets API 36. Older Android versions have neither limit.
- **Times** are shown in Pacific time (British Columbia), whatever the phone's time zone. To change that, edit `Logic.kt`.

## The log

One JSON object per line. The app keeps the master copy in its own storage and rewrites the shared file from it, so if Drive is unavailable the file catches up later. Do not edit the shared file; the app will overwrite it. `channels` shows the state when the line was written, so it normally says `pending`.

"Last success" in the app means Drive accepted the file, not that it finished uploading; Android offers no way to check that. If a line is missing in Drive, tap **Write test log line**: it sends the whole file again.

If you reinstall the app or change destination, **Create log file** makes a new file and leaves the old one alone.

## Security

- **Telegram bot chats are not end-to-end encrypted.** Telegram can technically read what you forward, codes included. Turn on two-step verification for your Telegram account.
- The log contains full messages, including one-time codes. Keep its folder private and delete old files when you no longer need them.
- The bot token is encrypted with a key held in the Android Keystore. Anyone who has the token can act as the bot, so revoke it in `@BotFather` if the phone is lost.
- The app itself only connects to `api.telegram.org`. Drive uploads are done by the Drive app.
- Only forward messages from your own phone and number.

## Build

Needs JDK 21 and the Android SDK (path in `local.properties` or `ANDROID_HOME`).

```
./gradlew testDebugUnitTest assembleRelease
```

To sign a release, create `signing/keystore.properties` with `storeFile`, `storePassword` and `keyAlias`, and put the keystore in `signing/`. The key must use the same password as the store. That folder is excluded from git. Without it, the release APK is unsigned and cannot be installed. An APK signed with your key cannot install over the one in `apk/`; uninstall that first.

The debug build installs separately and talks only to `tools/mock_server.py`, a fake Telegram server for emulator tests.

## License

[MIT](LICENSE)
