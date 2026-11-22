# kTox

A Tox chat client for desktops and Android phones, written in Compose Multiplatform on
top of tox4j from this repository.

- `shared`: the client (`ToxClient`, the SQLite store) and the UI.
- `desktopApp`: the desktop window.
- `androidApp`: the Android app. It keeps Tox connected in a foreground service and
  shows notifications for messages, friend requests and calls.

Calls are with one friend at a time, with audio and video. On Android, the microphone and
camera keep running in the background, and a call rings over the lock screen. On desktops,
audio goes through Java Sound's default devices. On Linux, video comes from Video4Linux
webcams that can capture YUYV.

## Native library

tox4j needs `libtox4j-c.so`, which has toxcore linked in. `native/build.sh` builds
everything in `~/.cache/tox4j-client` and puts the library in `native/out`. On Linux
desktops, it also builds `libktox-v4l2.so` for webcam video:

```sh
native/build.sh desktop                  # this machine
native/build.sh android arm64-v8a x86_64 # in nix-shell
```

It needs `cmake`, `ninja`, `make`, `perl`, `pkg-config`, `nasm`, a C/C++ compiler and a
JDK. If `TOXCORE_SRC` is set, desktop builds use the c-toxcore checkout there. Otherwise,
they clone c-toxcore's master. Android builds use toxcore from c-toxcore's Nix build,
which `shell.nix` puts in `TOXCORE_ANDROID`.

## Running

```sh
./gradlew :desktopApp:run                   # the desktop app
./gradlew :desktopApp:run --args='--profile DIR'
./gradlew :desktopApp:packageDeb            # also packageRpm, packageAppImage
./gradlew :androidApp:assembleDebug         # androidApp/build/outputs/apk
./gradlew :shared:jvmTest                   # needs the desktop native library
```

In the toktok-stack workspace, Bazel can also build the desktop app and its native
libraries. Android still builds with Gradle.

```sh
bazel run //jvm-toxcore-c/apps/client:ktox -- [--profile DIR]
bazel test //jvm-toxcore-c/apps/client:all
```

The desktop app stores its profile in `~/.local/share/ktox` or the `--profile`
directory. `profile.tox` is toxcore save data and `chats.db` stores chats and
settings.

A backup from the settings is a zip file with these files for each profile, encrypted
with a password like a `.tox` file. It doesn't include the files in chats.

## Bootstrap nodes

kTox bootstraps from the nodes in `Nodes.kt` and never fetches a node list itself. Run
`tools/update-nodes` before each release.
