# Status

What is true now and what comes next. Update this file in the same commit as the work it describes; move finished
reasoning to `decisions.md` and surprises to `learnings.md`.

## Works

- Sync with a WebDAV server (Sync page, "Connect a WebDAV server"). Google Drive sync still works as upstream made it.
- "Update app" on the About page, fed by this repo's GitHub releases.
- One-command releases: `tools/release.sh`.

## Known limits

- The Chinese strings do not cover what the fork added or reworded; those lines show in English.
- WebDAV has no revisions, covers or storage figure, so the parts of the Sync page that show them stay empty.
- `.xnote` and `.xcanvas` open only in xnotes. A note converts to PDF and stays editable as one; a canvas can only be
  exported, as a snapshot.
- Two real tablets have not been synced against each other yet; two simulated devices have, in `WebDavCloudTest`.

## Ideas, not started

- PDF copies made by the app: whenever a note or canvas syncs, upload a readable PDF of it to a separate folder on the
  server, so a computer can read everything without converting by hand. `Editor.exportFileToPdf` already draws both kinds.
