#!/usr/bin/env bash
# Tests Ssh.java (and the Android-free parts of About.java) against a throwaway sshd on localhost, run as the current user. Works in Termux and on Linux.
# Needs ./fetch-deps.sh first, a JDK, aapt2 and OpenSSH. Keys, configs and uploads live in a temp dir, removed on exit.
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)

die() { echo "$*" >&2; exit 1; }

find_sshd() { # sshd has to be started by its absolute path, and is often not on a user's PATH
    local f
    for f in "$(command -v sshd || true)" /usr/sbin/sshd /usr/local/sbin/sshd; do
        if [ -x "$f" ]; then echo "$f"; return; fi
    done
    die "sshd not found: install openssh (Termux) or openssh-server"
}

find_sftp_server() {
    local f
    for f in "${PREFIX:-/usr}/libexec/sftp-server" /usr/lib/openssh/sftp-server \
             /usr/libexec/openssh/sftp-server /usr/lib/ssh/sftp-server; do
        if [ -x "$f" ]; then echo "$f"; return; fi
    done
    die "sftp-server not found"
}

SSHD=$(find_sshd)
SFTP=$(find_sftp_server)
if [ "$(id -u)" = 0 ] && [ ! -d /run/sshd ]; then die "As root, sshd needs /run/sshd: run this as a normal user"; fi
ANDROID=$ROOT/dl/android.jar
LIBS=$(printf '%s:' "$ROOT"/dl/jsch-*.jar "$ROOT"/dl/bcprov-*.jar)
[ -f "$ANDROID" ] && [[ $LIBS != *\** ]] || die "Missing dependencies: run ./fetch-deps.sh first"

T=$(mktemp -d "${TMPDIR:-/tmp}/sshsaver-test.XXXXXX")
PIDS=()
cleanup() {
    local status=$?
    trap - EXIT
    if [ ${#PIDS[@]} -gt 0 ]; then
        kill "${PIDS[@]}" 2>/dev/null || true
        wait "${PIDS[@]}" 2>/dev/null || true
    fi
    if [ $status -ne 0 ]; then tail -n 15 "$T"/*.log 2>/dev/null >&2 || true; fi
    chmod -R u+rwx "$T"; rm -rf "$T"
    exit "$status"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

mkdir "$T/home" "$T/keys" "$T/classes"

key() { ssh-keygen -q -C test -f "$T/keys/$1" -N "$2" "${@:3}"; }
key host_ed25519 '' -t ed25519
key host_rsa '' -t rsa -b 2048
key host_other '' -t ed25519
key ed25519 '' -t ed25519
key rsa '' -t rsa -b 2048
key locked 'pass phrase é' -t ed25519
key locked_pem 'pass phrase é' -t rsa -b 2048 -m PEM
key stranger '' -t ed25519
cat "$T"/keys/{ed25519,rsa,locked,locked_pem}.pub > "$T/authorized_keys"
chmod 600 "$T/authorized_keys"

# start_sshd NAME HOSTKEY...: starts one on a free port and sets PORT.
start_sshd() {
    local name=$1 pid k try i
    shift
    for try in 1 2 3 4 5 6 7 8; do
        PORT=$((20000 + RANDOM % 30000))
        {
            echo "Port $PORT"
            echo "ListenAddress 127.0.0.1"
            for k in "$@"; do echo "HostKey $T/keys/$k"; done
            echo "AuthorizedKeysFile $T/authorized_keys"
            echo "PidFile none"
            echo "StrictModes no"
            echo "PubkeyAuthentication yes"
            echo "PasswordAuthentication no"
            echo "KbdInteractiveAuthentication no"
            echo "LogLevel DEBUG1"
            echo "Subsystem sftp $SFTP -d $T/home" # -d: a stand-in for the home folder
        } > "$T/$name.conf"
        "$SSHD" -D -e -f "$T/$name.conf" 2> "$T/$name.log" &
        pid=$!
        PIDS+=("$pid")
        for ((i = 0; i < 100; i++)); do
            if grep -q "Server listening on" "$T/$name.log"; then return; fi
            kill -0 "$pid" 2>/dev/null || break
            sleep 0.1
        done
        echo "sshd $name did not start on port $PORT (attempt $try)" >&2
    done
    die "Can't start sshd"
}

start_sshd both host_ed25519 host_rsa; BOTH=$PORT
start_sshd rsa host_rsa; RSA=$PORT
start_sshd other host_other; OTHER=$PORT

mkdir "$T/gen" # About.java refers to R.java
aapt2 compile --dir "$ROOT/app/res" -o "$T/res.zip"
aapt2 link -o "$T/res.apk" -I "$ANDROID" --manifest "$ROOT/app/AndroidManifest.xml" --java "$T/gen" "$T/res.zip"
CP=$LIBS$ANDROID
javac -nowarn -Xlint:-options --release 8 -encoding UTF-8 -cp "$CP" -sourcepath "$ROOT/app/src:$T/gen" \
    -d "$T/classes" "$ROOT/test/SshTest.java"

# Multi-release classes off: d8 drops them, so this is what the app has on Android.
java -Djdk.util.jar.enableMultiRelease=false -Dfile.encoding=UTF-8 -Djava.io.tmpdir="$T" -Duser.home="$T/home" \
    -cp "$T/classes:$CP" com.sshsaver.SshTest "$T" "$(id -un)" "$BOTH" "$RSA" "$OTHER"
