# Photomingo

**One gallery. All your photos.**

Photomingo is an Android app that shows the photos on your phone and in the clouds you
connect as a single gallery, and lets you copy, import and clean up photos between them.
It runs entirely on the device. There is no Photomingo server.

- Google Play: https://play.google.com/store/apps/details?id=com.photomingo.app
- Website: https://photomingo.app

## Features

- One merged timeline of photos and videos across the phone and every cloud you
  connect: Dropbox, OneDrive, pCloud and any WebDAV server (Nextcloud, Synology or
  another NAS).
- A badge on each thumbnail shows where that photo is stored. The same photo in several
  places is collapsed into one entry.
- Filter by source, folder or album, or show only the photos a cloud is missing.
- Upload from the app to Dropbox, OneDrive, pCloud or WebDAV, one photo at a time or in
  bulk.
- Import from Google Photos in batches through Google's own photo picker.
- Find identical photos across all sources and choose where each copy lives. Photos
  removed from the device go to the gallery trash for about 30 days.

## Privacy

- No account to create. You sign in directly with your own cloud accounts.
- No Photomingo server. The app talks only to the services you connect.
- No analytics, no ads, no tracking.
- Sign-in tokens are stored encrypted on the device, with a key held in the Android
  Keystore.
- The photo index is a local database. It stays on the device and is removed when you
  uninstall the app.

## Building

Requirements:

| Tool | Version |
| --- | --- |
| Android Studio | a recent stable release, with its bundled JDK 21 |
| Android SDK | compileSdk and targetSdk 36, minSdk 26 |
| Gradle | 8.11.1 (through the wrapper) |
| Android Gradle Plugin | 8.7.3 |
| Kotlin | 2.1.0 |

Steps:

1. Clone the repository and open the folder in Android Studio, or use the command line.
2. Copy `local.properties.sample` to `local.properties`. Android Studio adds its own
   `sdk.dir` line; leave it in place.
3. Fill in the keys for the clouds you want to test. Every key is optional: a blank key
   only turns that cloud's sign-in off. With no keys at all the app still builds and
   works as a local gallery, and WebDAV needs no key.
4. Build and install a debug build:

   ```
   ./gradlew :app:installDebug
   ```

Keys in `local.properties`:

| Key | What it is | Where to get it |
| --- | --- | --- |
| `DROPBOX_APP_KEY` | Dropbox app key | [Dropbox App Console](https://www.dropbox.com/developers/apps): create an app with scoped access and full Dropbox, then copy the app key. Register the redirect URI `<applicationId>://oauth2redirect`. |
| `ONEDRIVE_CLIENT_ID` | Microsoft application (client) ID | [Azure Portal](https://portal.azure.com), App registrations: create a registration for personal Microsoft accounts. Register the redirect URI `<applicationId>://oauth2redirect`. |
| `GOOGLE_CLIENT_ID` | Google OAuth client ID of type Android | [Google Cloud Console](https://console.cloud.google.com): enable the Google Photos Picker API, then create an Android OAuth client with your `applicationId` and the SHA-1 of your signing key. |
| `PCLOUD_CLIENT_ID` | pCloud client ID | [pCloud My Apps](https://docs.pcloud.com/my_apps/): register an app and copy the client ID. The client secret is not used and must not be added. |
| `RELEASE_STORE_FILE` | Path to your release keystore | Create one with `keytool`. Keep it outside the repository. |
| `RELEASE_STORE_PASSWORD` | Keystore password | Yours. |
| `RELEASE_KEY_ALIAS` | Key alias in the keystore | Yours. |
| `RELEASE_KEY_PASSWORD` | Key password | Yours. |

The four `RELEASE_` keys are only needed for a signed release build. Debug builds ignore
them.

None of the cloud sign-ins uses a client secret. Dropbox, OneDrive and Google use OAuth
with PKCE. pCloud has no PKCE, so the app uses pCloud's token flow.

## Forks

If you publish your own build, please make it your own:

- Change `applicationId` in `app/build.gradle.kts`. The OAuth redirect scheme follows
  it, so also update `appAuthRedirectScheme` there and the `REDIRECT_URI` constants in
  `connectors/dropbox/DropboxAuth.kt` and `connectors/onedrive/OneDriveAuth.kt`.
- Change the app name (`app_name` in `app/src/main/res/values/strings.xml`) and replace
  the icons. The Photomingo name and logo are not covered by the GPL; see
  [TRADEMARKS.md](TRADEMARKS.md).
- Register your own client IDs with Dropbox, Microsoft, Google and pCloud. The IDs used
  for the Google Play release are not in this repository and are tied to its package
  name and signing key.
- pCloud only accepts `https` redirect URIs. The published app uses a page on
  `photomingo.app` together with Android App Links. A fork needs its own page and its
  own `assetlinks.json`, and must update `REDIRECT_URI` and `REDIRECT_SCHEME` in
  `connectors/pcloud/PCloudAuth.kt` and the matching intent filters in
  `AndroidManifest.xml`.

## Project layout

All code is in one Gradle module, `app`. The source package is `com.photohub.app` (the
project's first name), under `app/src/main/java/com/photohub/app/`:

| Folder | Contents |
| --- | --- |
| `connectors/` | One package per source: `dropbox`, `onedrive`, `pcloud`, `webdav`, `local` (the device's MediaStore) and `googlephotos` (picker import). Each handles sign-in, listing, thumbnails, upload and delete for its service. |
| `data/` | The Room database with the photo index and content hashes, the encrypted token store, and the repository that refreshes sources. |
| `ui/` | Jetpack Compose screens and dialogs, and `GalleryViewModel`. |
| `work/` | WorkManager jobs for indexing and the Google Photos import. |

`MainActivity.kt` hosts the UI and starts the sign-in flows. `PCloudRedirectActivity.kt`
receives the pCloud redirect.

## Contributing

Issues and pull requests are welcome.

There are no automated tests yet. Until there are, please say in your pull request how
you tested the change on a device or emulator: which Android version, which sources were
connected, and what you did. Screenshots help. Changes that upload or delete photos
deserve extra care; test them with photos you can afford to lose.

Keep keys, tokens and keystores out of commits. They belong in `local.properties`, which
is git-ignored.

## Support development

Photomingo is free. If you want to support it, you can leave a tip on Ko-fi:
https://ko-fi.com/photomingoapp. Tips are voluntary and unlock nothing; every feature is
available to everyone.

## License

Copyright © 2026 A&A Creations

This program is free software: you can redistribute it and/or modify it under the terms
of the GNU General Public License as published by the Free Software Foundation, either
version 3 of the License, or (at your option) any later version.

This program is distributed in the hope that it will be useful, but WITHOUT ANY
WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
PARTICULAR PURPOSE. See the [GNU General Public License](LICENSE) for more details.

The Photomingo name and the teal aperture logo are reserved and are not covered by this
license. See [TRADEMARKS.md](TRADEMARKS.md).
