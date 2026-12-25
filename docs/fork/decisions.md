# Decisions

Newest first. Add one when a choice was made between real alternatives; say what was turned down and why.

**PDF copies made by the app, in a folder of their own.** Turned down: a viewer for the computer, which would have to draw
everything xnotes draws, and converting on the server, for the same reason. A folder of their own, so that sync never takes
a copy for a note. PDFs among the notes are copied there too, so that one folder holds everything there is to read.

**The notes page is a file the app uploads, not a program on the server.** Nothing to install or keep running, and it works
on any WebDAV server that serves files. The previews are drawn in the browser, so imported PDFs get them too.

**Deleting on the page is for good on the server.** The tablet's Trash is the way back, as for a note deleted on another
tablet; a second trash on the server would have to be emptied, and kept out of sync. Hence the two questions, each listing
every note, and that only what is on the page can be selected.

**The page has a version apart from the app's.** It is changed more often, and a look should not need a release. The app still
carries a copy, so a new server gets it without the tool. It was first numbered by the app's build, under which updating a
tablet could have put an older page back over a newer one.

**Updates by a button, from GitHub releases.** Turned down: sending APKs by hand (too much work), Obtainium (a second app
to install and keep), the Play Store (account, fee and review for a personal app), and a folder on the user's own server
(built, then dropped: the code is on GitHub anyway, and GitHub works without a VPN). It only looks when tapped.

**Releases are built and signed on the developer's computer,** not by GitHub Actions, so the signing key never leaves it.

**An application id of its own.** The fork cannot be signed with the original's key, so it could never update it in place.

**Locks rather than `If-Match`.** Apache gives weak ETags for about a second after a write, and `If-Match` then fails.

**WebDAV on a server the user has.** Turned down: Syncthing (both devices have to be on at once) and Google Drive.

**OkHttp.** Android's `HttpURLConnection` refuses methods such as `PROPFIND` and `LOCK`.

**https only,** except to the device itself for tests: the password goes along with every request.
