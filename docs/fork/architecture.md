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

### PDF copies

After a pass that sends, `SyncEngine.copies` calls `CloudService.copies`, which only WebDAV has: `PdfCopies` compares the
server's listing with the folder `xnotes-pdf` beside `xnotes`. Nothing is recorded on the device; each copy carries a
property `of`: the id and MD5 of what it is of, and its own size as made.

- A PDF is copied by the server (`COPY`). A note or canvas is drawn by `SyncHost.pdf`, from a private copy whose MD5 is the
  one on the server, so a note being edited is never drawn halfway.
- Each is uploaded as `.xnotes-part-…`, marked, and moved into place, so nobody reads half a file.
- No `of`: somebody else's file, never touched. A size other than the one marked: somebody wrote on it, so it is renamed
  "(edited)" and left to them.
- The notes are synced before this starts, a waiting pass interrupts it, and its failures never show as sync trouble.

### The notes page

`app/src/main/assets/viewer/index.html` is the whole page, without a build step or a framework; pdf.js beside it draws the
previews and the browser's own viewer shows an opened note. It has a version of its own, `viewer/VERSION`, a date and a
number, kept on the server in the page's `of` property. `tools/page.py publish` uploads it directly. `NotesPage` puts the
app's copy in `xnotes-view` where there is none or an older one, before the PDF copies are made.

Rename and Delete keep to the rules of `WebDavCloud`: the note is looked at, locked, seen to have the id and ETag it was
shown with, and then deleted; a rename is a `MOVE` that never overwrites. The PDF follows if it is still as it was made. No
message goes to the tablet: its next pass sees a deletion, and moves its copy to Trash, or the same content at another name,
and renames its own. A PDF whose note cannot be seen offers neither.

Page and app meet in three things only: the folder names, the `of` property, and `id` and `md5` on the notes. Change one of
those in both, and keep the page able to read what the last released app writes.

The page lists `xnotes-pdf` and `xnotes` itself with `PROPFIND`, using the browser's login, and joins them by the copies'
`of`: the note gives the date and kind, the copy the PDF. It looks again every minute and on focus. Previews are drawn once
for each version of a PDF and kept in the browser's IndexedDB.

`tools/page.py test` tries it in Chrome and Firefox.

## Updates

`UpdateButton` (ui) -> `AppUpdate` (platform) -> `releases/latest/download/newest.properties` on GitHub: build number,
version, SHA-256, size, notes. When the build number is higher, the APK is downloaded, checked against size and SHA-256,
and handed to Android's installer, which refuses any APK signed with another key.
