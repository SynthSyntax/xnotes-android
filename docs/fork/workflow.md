# Workflow

`master` follows the original project and is never committed to. `webdav` is the fork's branch and the default one.

## Set up

JDK 17, the Android SDK and Docker (for the test server).

    export JAVA_HOME=~/Android/jdk ANDROID_HOME=~/Android/Sdk

## A change

1. Read `status.md`, and the part of `architecture.md` it touches.
2. Make it, with a test where the logic can be tested on the JVM.
3. Run the tests it touches, then try it in the simulator.
4. Update `status.md`, and `decisions.md` or `learnings.md` if there is something to add.
5. Commit with a single line: a plain imperative sentence, no prefix, no full stop.

## Tests

    docker build -t xnotes-davtest tools/davtest
    docker run -d --name xnotes-davtest -p 127.0.0.1:18080:80 xnotes-davtest
    export XNOTES_DAV_URL=http://127.0.0.1:18080/webdav XNOTES_DAV_USER=test XNOTES_DAV_PASSWORD=secret
    ./gradlew :app:testDebugUnitTest --rerun                              # everything
    ./gradlew :app:testDebugUnitTest --rerun --tests '*WebDav*'           # one part

Never point them at a server that holds real notes.

## Simulator

    $ANDROID_HOME/emulator/emulator -avd xnotes-test
    ./gradlew :app:installDebug                                           # com.xnotes.dav.debug, beside the release
    $ANDROID_HOME/platform-tools/adb reverse tcp:18080 tcp:18080          # lets it reach the test server

`tools/sim.py` taps by label and reads the screen: `python3 tools/sim.py tap:About wait:1 show:`.

## The notes page

    python3 tools/page.py test                                            # Chrome and Firefox, on a throwaway server
    python3 tools/page.py publish                                         # test, number, commit, upload, push

`publish` needs a clean `webdav` branch, and `python3 tools/page.py login` once, in a terminal. No release of the app is
needed; the next one carries the same page.

## Release

    tools/release.sh --dry-run 0.9.14-dav3 "What changed"                 # build and check only
    tools/release.sh 0.9.14-dav3 "What changed"                           # the same, then publish

It needs a clean `webdav` branch, `keystore.properties` and `gh auth login`. It raises the build number, runs every test,
checks the signing key, commits, tags, pushes, publishes, and downloads the result again to compare it.

The key and `keystore.properties` are in no repository. Without them no installed copy can ever be updated.

## A new version of the original

    git fetch origin --tags
    git switch master && git merge --ff-only origin/master && git push fork master
    git switch webdav && git merge vX.Y.Z

Expect conflicts in `app/build.gradle.kts` (keep the fork's id and version; `release.sh` sets the build number),
`strings.xml`, `SyncEngine.kt` and `SyncPane.kt`. Run every test, then release as `X.Y.Z-dav1`.
