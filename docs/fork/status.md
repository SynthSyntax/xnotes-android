# Status

What is true now and what comes next. Update this file in the same commit as the work it describes; move finished
reasoning to `decisions.md` and surprises to `learnings.md`.

## Works

- Sync with a WebDAV server (Sync page, "Connect a WebDAV server"). Google Drive sync still works as upstream made it.
- Readable PDF copies: every note, canvas and PDF gets a PDF in `xnotes-pdf` on the WebDAV server, kept level by itself.
- A web page to read them, `xnotes-view` on the WebDAV server: folders, previews, search, recent notes, renaming, and
  deleting one or many after two questions. Folders cannot be renamed or deleted there.
  Published apart from the app with `tools/page.py`.
- "Update app" on the About page, fed by this repo's GitHub releases.
- One-command releases: `tools/release.sh`.

## Known limits

- The Chinese strings do not cover what the fork added or reworded; those lines show in English.
- WebDAV has no revisions, covers or storage figure, so the parts of the Sync page that show them stay empty.
- `.xnote` and `.xcanvas` open only in xnotes. Everything else reads the copies in
  `xnotes-pdf`, which are for reading: what is written on one does not come back to the note.
- A copy is drawn by a device that holds the note, with xnotes open or just left. There is no progress or off switch.
- Drawn as Export PDF draws, so where a page takes its paper colour from the theme, so does its copy.
- Two real tablets have not been synced against each other yet; two simulated devices have, in `WebDavCloudTest`.

## Ideas, not started

None written down yet.
