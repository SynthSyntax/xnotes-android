# Learnings

Things that cost time once. One line of what happens, one of what to do.

## Build and tests

- **Gradle fails with only a version number, such as `25.0.4`.** The system's Java is too new. Use JDK 17 through `JAVA_HOME`.
- **Tests "pass" in two seconds.** Gradle handed back old results: it does not see the `XNOTES_DAV_*` variables change. Pass
  `--rerun`, as `tools/release.sh` does.
- **`WebDavCloudTest` is skipped without a server.** Skipped is not passed; `release.sh` treats it as a failure.
- **`adb install` refuses a debug APK built for one ABI.** It is marked test-only: add `-t`, or use `:app:installDebug`.

- **`File.createTempFile` throws on a prefix under three letters.** Easy to do in a test helper.

## The simulator

- Tapping Pen while it is the tool opens its options, and the next stroke only closes them. A new canvas starts on Pan.
- Puppeteer's `authenticate` leaves Firefox's PDF viewer empty. Test the notes page through a proxy that adds the login.
- A `<dialog>`'s `close` event comes after the next dialog can already be open. Answer from the buttons and `cancel` instead.
- The connect dialog moves when the keyboard opens: go from field to field with `input keyevent 61` (Tab), not taps.

## WebDAV on Apache

- A folder's URL needs its trailing slash, or the answer is a 301. `WebDavClient` never follows redirects, since one would
  carry the password along; pass `folder = true`.
- `PUT` returns no ETag, and an ETag is weak (`W/`) for about a second after a write.
- `PROPFIND` with depth infinity is refused with 403. Walk the tree a level at a time.
- **An `index.html` in a folder makes Apache answer 405 to `PROPFIND` there.** Never put one in `xnotes` or `xnotes-pdf`.
- `LOCK` on a name with nothing there makes an empty file of it. Look before locking.
- `PUT` into a folder locked by someone else can answer 207, not 423. Treat 207 on a `PUT` as a failure.

## Android

- The release build blocks plain http, even to 127.0.0.1. Test against a local server with the debug build.
- "App storage" is `Android/data/<application id>/files/Notes`. It goes when the app is uninstalled, and another build of
  the app cannot open it. Recommend a folder of the user's own.
- The first time the app hands Android an update, Android asks to allow installs from it, then goes on to
  the update by itself. If that screen is closed, a second tap on the button brings it back.
- The simulator keeps `hw.keyboard=no` until `config.ini` says otherwise and it is started with `-no-snapshot-load`.
- `adb reverse` is lost whenever the simulator restarts.
