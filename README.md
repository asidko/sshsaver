<p align="center">
  <img src="docs/screenshots/banner.png" alt="SSH Saver: share anything to your own SSH machine. The app's home screen with quick-send cards.">
</p>

# SSH Saver 📥 — share anything straight to your own SSH machine

[![Android](https://img.shields.io/badge/Android-8.0+-3DDC84?style=for-the-badge&logo=android&logoColor=white)](https://www.android.com)
[![SFTP](https://img.shields.io/badge/SFTP-JSch-4B5563?style=for-the-badge)](https://github.com/mwiede/jsch)
[![Release](https://img.shields.io/github/v/release/asidko/sshsaver?style=for-the-badge&logo=github)](https://github.com/asidko/sshsaver/releases/latest)
[![CI](https://img.shields.io/github/actions/workflow/status/asidko/sshsaver/ci.yml?branch=main&style=for-the-badge&label=CI)](https://github.com/asidko/sshsaver/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue?style=for-the-badge)](LICENSE)

<p align="center">
  <a href="#install">Install</a> · <a href="#first-run">First run</a> · <a href="#use">Use</a> · <a href="#security-and-privacy">Security</a> · <a href="#build-from-source">Build</a>
</p>

A small Android app with one job: put files on your computer or server.
Share a file, a photo, a link or some text, pick **SSH machine**, and it uploads over SFTP
in the background. Nothing to install on the machine beyond its SSH server.

<p align="center">
  <img src="docs/screenshots/home.png" alt="Home screen: Browse files and send, quick-send cards for clipboard, last download and last screenshot, and recent files on the machine" width="480">
  <br><em>Home screen, shown with sample data.</em>
</p>

## What's new in v1.0.0

First release:

- **Share menu** — files and text from any app go to one machine, with no questions asked.
- **Quick send** — one tap sends the clipboard, your last download or your last screenshot.
- **Recent list** — the 5 newest files in the folder on the machine.
- **Light and dark** — the app follows the system theme.

## Install

You need Android 8.0 or newer.

1. Download `SSHSaver.apk` from the [latest release](https://github.com/asidko/sshsaver/releases/latest).
2. Open it, and allow your browser or file manager to install unknown apps if Android asks.

To check the download, put `SHA256SUMS` from the same release next to the APK and run:

```sh
sha256sum -c SHA256SUMS
```

## First run

The machine needs an SSH server with SFTP, which OpenSSH includes. On Android, enter:

1. Host, port and user.
2. A password, or a private key file with its passphrase if it has one.
3. The folder to save in. It is created if it doesn't exist. Leave it blank to use the `Downloads` folder in your home.

## Use

- **From any app** — Share → **SSH machine**. Several files at once work too. A notification shows the progress and the result.
- **From SSH Saver** — tap **Browse files & send**, or one of the quick-send cards.
- **Change or remove the machine** — in the ⋮ menu.

Files are uploaded unchanged. Text is saved as `text_<date>-<time>.txt`. If a name is taken,
the new file becomes `name (1).ext`.

## Why

Getting something from a phone to your own machine usually means a cloud drive, a chat
with yourself, or a file manager with a dozen taps. If the machine already runs SSH, one
entry in the share menu is enough.

## How it compares

- **[LocalSend](https://github.com/localsend/localsend)** — sends in both directions between nearby devices, and needs no SSH server or account. It has to be running on the receiving device. SSH Saver reaches any machine you can SSH into, with nothing extra running there.
- **[Syncthing](https://syncthing.net)** — keeps whole folders in sync, continuously. SSH Saver sends only what you pick, one way.
- **[Termux](https://termux.dev) with `scp` or `rsync`** — far more flexible, if you're happy to script it.
- **File managers with SFTP** — better if you want to browse the machine, download, or choose a folder each time. SSH Saver knows one machine and one folder.

## Security and privacy

There is no SSH Saver server, and no analytics or ads. The app connects to your machine,
and to GitHub only when you tap **Check for updates**.

- **Host key: trust on first use.** During setup the app accepts the key the machine presents, without asking, and pins it. An attacker already in the middle of that first connection would not be noticed, so do the setup on a network you trust. To verify, compare **⋮ → Host key fingerprint** with the output of `ssh-keygen -lf` for that key on the machine.
- **After that, a different key is refused** before any login is sent. There is no "connect anyway". If you replaced the key yourself, remove the machine in the ⋮ menu and set it up again.
- **Your password, private key and passphrase** are encrypted with a key held by the Android Keystore, in the app's private storage. Android backup is turned off. This doesn't protect them on a rooted or compromised device.
- **Uploads never overwrite.** A file is written under a hidden `.part` name and gets its real name once complete. If the connection drops, the leftover `.part` file is removed on the next connection; if Android ends the app first, a `.sshsaver-….part` file can stay behind.

A key made just for this app, or a separate user on the machine, limits the damage if you lose the phone.

| Permission | Why |
| --- | --- |
| Internet | Connect to your machine |
| Foreground service, wake lock | Finish uploads while the app is in the background or the screen is off |
| Notifications | Show upload progress and results |
| All files access (Android 11+), storage (Android 8–10) | Find your last download and last screenshot. Optional: sharing and browsing work without it |

## Build from source

You need Termux or Linux with JDK 17+ and the Android build-tools (`aapt2`, `d8`,
`zipalign`, `apksigner`) on your `PATH`. There is no Gradle.

```sh
./fetch-deps.sh   # download the Android SDK jar, JSch and Bouncy Castle
./build.sh        # build SSHSaver.apk
test/run.sh       # test the SSH code against a local sshd (needs OpenSSH)
```

Without the release key, the APK is signed with a throwaway key. Android won't install it
over a release copy, so uninstall that one first.

### Architecture

Plain Java, in `app/src/com/sshsaver/`:

- `Ssh` — one SFTP connection: setup, host key pinning, uploads. No Android code, so it is tested on a desktop JVM.
- `Config` — the stored machine, with encrypted secrets.
- `ShareActivity` — invisible; takes the share, hands it to the service and closes.
- `UploadService` — foreground service that sends the files and reports progress.
- `MainActivity`, `About`, `Ui` — the screens, built in code.

## About the code

SSH Saver is AI-assisted: the code was written with Claude Code, modelled on its sibling
[TG Saver](https://github.com/asidko/tgsaver). The author decided what the app does and how it looks.

CI builds the APK and tests the SSH code against a real OpenSSH server: key login, host key
pinning, uploads and name clashes. The Android side (screens, share handling, notifications,
stored secrets) and password login have no automated tests. Setup with a key,
text and file shares, and name clashes were tried on one Android 13 tablet. Password login and
other devices and Android versions are untested there. If something in the code looks
wrong, please report it like any other bug.

## Contributing

[Bug reports](https://github.com/asidko/sshsaver/issues/new?template=bug_report.md) and
pull requests are welcome. Reports from other devices and SSH servers are especially useful.

## Related

- [TG Saver 🔖](https://github.com/asidko/tgsaver) — share anything straight to your Telegram Saved Messages.

## Credits and licenses

- [JSch](https://github.com/mwiede/jsch), the maintained fork — BSD 3-clause. It includes code from JZlib (BSD 3-clause) and jBCrypt (ISC)
- [Bouncy Castle](https://www.bouncycastle.org) — MIT

The full texts are inside the APK, in `META-INF/licenses/`.

## License

[MIT](LICENSE) © Alexander Sidko
