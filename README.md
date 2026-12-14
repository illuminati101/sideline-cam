# Sideline Cam

A personal Android camera app that keeps recording when the phone is locked or you switch to another app (WhatsApp, email and so on).

Built by GitHub Actions on every push. Not published on the Play Store; it is installed straight onto your phone.

## Get the APK

1. On your phone, open this repo on GitHub and go to **Releases** (or the **Actions** tab → latest run → *SidelineCam-apk*).
2. Download `SidelineCam.apk` and open it.
3. If Android asks, allow your browser or file app to **install unknown apps**, then tap **Install**.
4. Newer builds install over the old one. Your videos are not affected.

## Using it

- Open the app and point the camera. Tap the red button (or press a volume button) to record.
- Lock the phone or switch apps; recording continues. A notification shows it's running.
- **Volume buttons while the phone is locked:** either button stops and saves the clip. Press again to start a new clip. You'll feel one buzz when recording starts and two when a clip is saved.
- While the phone is unlocked and you're in another app, the volume buttons work as normal.
- Volume-button control stays on from when you open the app until you tap **Close** in the notification, swipe the app away in Recent apps, or it sits for an hour without recording.
- Videos are saved to your gallery in **Movies › Sideline Cam**.
- Hold the phone sideways for landscape video. The screen stays upright, but the clip is saved the way you hold the phone.

## Tips

- Tap **Allow background recording** in the app once, so the battery saver doesn't stop it.
- Samsung: also go to Settings → Battery → Background usage limits and make sure Sideline Cam isn't a "sleeping app".
- If music is playing, the volume buttons change the music volume instead of controlling recording.
- Typing messages or emails while it records is fine. Opening another app that uses the **camera** (video call, taking a photo) takes the camera away. A phone call or voice note can silence the audio while it lasts.
- Full HD uses a few GB per hour, so check your free space before a long game.

## Tech

Kotlin, CameraX 1.4, a camera/microphone foreground service. Requires Android 10 or newer.

`app/sideline.keystore` signs every build with the same key so updates install over each other. It is only for this personal, sideloaded app.
