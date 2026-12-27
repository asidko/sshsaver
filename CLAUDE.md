# AGENTS.md

Guidance for coding agents working in this repository. `AGENTS.md` is a symlink to `CLAUDE.md`: edit `CLAUDE.md`.

## What this is

SSH Saver: a single-purpose Android app. You share any file or text to it, and it uploads that over SFTP to the one SSH machine you configured, with no questions at share time. It is built with plain Android command-line tools (in Termux or on Linux), with no Gradle and no Android Studio. It has no native code, so one APK fits every CPU. The sibling app is [TG Saver](https://github.com/asidko/tgsaver), with the same structure and UI style.

## Build, test, release

```sh
./fetch-deps.sh   # downloads android.jar, JSch and Bouncy Castle into dl/, SHA-256 pinned
./build.sh        # builds SSHSaver.apk
test/run.sh       # tests Ssh.java against a throwaway sshd on localhost
```

- `build.sh` runs aapt2, `javac --release 8`, d8 (min API 26, because JSch uses `java.time`), zipalign and apksigner. In Termux it also copies the APK to `~/storage/downloads/`.
- **Upgrading a library:** change its version and SHA-256 in `fetch-deps.sh`, then rerun it. `build.sh` dexes the libraries once per version pair into `dl/lib-dex/` (packaged as `classes2.dex` and up; the app is `classes.dex`). Delete that folder if you change how they are dexed.
- **Tests:** `test/run.sh` needs a JDK and OpenSSH, and runs as a normal user, not root. It covers `Ssh` and the pure helpers in `About`. It can't cover password login. For everything else, install the APK on a device and check the screen and logcat.
- **Lint:** `shellcheck build.sh fetch-deps.sh test/run.sh`. CI fails on any finding.
- **Signing:** the release key is `sshsaver.jks`, with its password in `.ks-pass` or `$SSHSAVER_KS_PASS`. All are untracked: never commit, print, replace or lose them. An APK signed with a different key can't update an installed app. Without the key, `build.sh` signs with a throwaway one.
- **Release:** bump `versionCode` and `versionName` in `app/AndroidManifest.xml`, update "What's new" in the README, then push a `v*` tag that matches `versionName`. CI (`.github/workflows/ci.yml`) tests, builds and publishes the APK with its `SHA256SUMS`. It needs the `KEYSTORE_BASE64` and `KEYSTORE_PASSWORD` secrets.

## Architecture (`app/src/com/sshsaver/`)

- **`Ssh`**: one SFTP connection through JSch. Everything blocks, and an instance is for one thread at a time.
  - Keep it free of Android imports: the tests run it on a plain JVM.
  - JSch picks its ed25519/x25519 code through multi-release jar entries, which don't exist on Android. The static block names the Bouncy Castle classes instead. The tests turn multi-release off to match, so a missing class shows up there.
  - `setup()` connects, pins the host key and resolves the folder, but doesn't save. `open()` uses a saved `Config`.
  - `upload()` writes to a hidden `.sshsaver-<uuid>.part`, then moves it to a free name. It hard-links first, because that fails if the name was taken meanwhile, and renames only where hard links don't work (there, a file created at that very moment could be replaced). The size argument is only a hint: sharing apps get it wrong. A `.part` orphaned by a dropped connection is remembered in memory, and the next `open()` removes it.
  - JSch expands `*` and `?` in remote paths. Pass paths through `quote()`, except to `mkdir` and `realpath`, which take them as they are.
  - `message()` turns any exception into a short reason for the user.
- **`Config`**: the stored machine, in the SharedPreferences file `"ssh"`. `isConfigured()` is a cheap check, safe on the main thread. `load()` and `save()` block. Each save makes a new Keystore key and drops the old one once the save is on disk. `load()` returns null when the Keystore key is gone, even if `isConfigured()` is true: treat that as not set up.
- **`ShareActivity`**: an invisible activity that handles `SEND`/`SEND_MULTIPLE`. It forwards the ClipData URIs, text and subject to `UploadService`, then finishes immediately.
- **`UploadService`**: a foreground service with a single-thread worker. One share is one batch on one connection.
  - It streams content:// URIs straight to `Ssh.upload`, with no cache copy. The read grant on them belongs to the service start, so the service must keep running until every accepted share is read.
  - It stops itself when `inFlight` reaches 0. That check runs on the main thread, like `onStartCommand`, and uses `stopSelfResult`, so it can't race a new share.
  - One bad file doesn't stop the others. After a failed upload it calls `isAlive()` to tell a refused file from a dead connection, and only a dead one leads to a reconnect and a single retry.
  - It broadcasts `ACTION_CHANGED` inside the app after each batch, and the home screen reloads its list.
- **`Ui`**: the base class of the two screens: theme colors and shared widgets. Layouts are built in code, with no layout XML.
- **`MainActivity`**: machine setup, and the home screen with Browse & send, quick-send cards and the 5 newest files on the machine. Its state is static, so it survives rotation and background threads never hold an activity. Touch that state only on the main thread.
- **`About`**: version, credits, manual update check against GitHub releases, and a prefilled bug report.

## Security invariants

- **Host key:** trusted on first use during setup, then pinned. A mismatch is a hard failure before any login is sent, with no "connect anyway". Editing a machine with the same host and port keeps the pin. Only removing it, or changing host or port, starts over.
- **Secrets** (password, private key, passphrase) are stored only as AES-GCM ciphertext under an Android Keystore key. Keep them out of logs, exception messages, notifications and saved instance state.
- **A stored secret goes only to the host, port and user it was entered for.** If any of those change, the user must enter it again.
- **Remote files are never overwritten:** a taken name becomes `a (1).txt`.
- **Input from other apps is untrusted:** `Ssh.cleanName` sanitises file names, and `UploadService` refuses file:// URIs that point to the app's own private files.

## UI preferences (from the user)

- Keep the UI minimal: no tips or explanatory text. Machine details and actions go in the ⋮ menu.
- In the light theme, the primary button is light, not dark. The app follows the system light/dark theme.
- Ask before sending any test file or text to the user's configured machine. `test/run.sh` is always safe: it uses its own sshd.
