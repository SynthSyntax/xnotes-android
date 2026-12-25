# Architecture

Kotlin, Jetpack Compose, one Gradle module (`app`). The namespace is `com.xnotes`; the fork's application id is
`com.xnotes.dav`, so it installs beside the original.

| Package | Holds |
|---|---|
| `core/` | Models and logic, tested on the JVM. `core/sync` decides what sync does |
| `format/` | Reading and writing `.xnote` and `.xcanvas`: a ZIP of `manifest.json` and `assets/` |
| `platform/` | What touches Android: PDF, audio, storage. `platform/sync` talks to the clouds |
| `canvas/`, `gl/` | Ink input and drawing |
| `ui/` | Compose screens. `Backstage.kt` is the explorer, `Editor.kt` (over 11,000 lines) the open note |
| `vendor/`, `cpp/` | Third-party code, pdfium and tree-sitter among it |

## Sync

    SyncPane (ui) -> SyncEngine (one per process) -> Syncer + Planner (core/sync) -> Cloud
                                                                                      |- DriveCloud -> DriveApi
                                                                                      '- WebDavCloud -> WebDavClient

- `Planner` compares three things, as Git does: the folder here, the server, and the record of what both last agreed on
  (`SyncStore`). It knows nothing of Drive or WebDAV.
- `CloudService` is the seam the fork added: `Cloud` plus what `SyncEngine` needs to set one up. A new kind of server is
  one more implementation of it, chosen in `SyncEngine.cloudFor`.
- `SyncStore.Account` with `server` set is a WebDAV account: `refresh` then holds the password and `name` the user name,
  in the app's private, never backed up storage. Code for Google must ignore such an account (`SyncEngine.token`).

### On the server

Everything is in one `xnotes` folder at the address given. Each file carries properties the app writes (`PROPPATCH`):

| Property | Why |
|---|---|
| `id` | Follows a file through renames, as WebDAV knows files only by path |
| `md5` | The content, so nothing is downloaded to be compared |
| `etag` | The ETag `md5` was taken at. If the file's ETag has moved on, something else wrote it: read and mark it again |
| `device`, `created` | Shown when two versions clash |

The folder has an `id` of its own. If it differs from the one remembered, the folder was replaced, and the records are
cleared rather than read as "every note was deleted".

A write or delete takes a WebDAV lock, checks that the file is still the one last seen, and only then goes ahead.

## Updates

`UpdateButton` (ui) -> `AppUpdate` (platform) -> `releases/latest/download/newest.properties` on GitHub: build number,
version, SHA-256, size, notes. When the build number is higher, the APK is downloaded, checked against size and SHA-256,
and handed to Android's installer, which refuses any APK signed with another key.
