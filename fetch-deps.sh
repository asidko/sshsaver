#!/usr/bin/env bash
# Downloads the build dependencies into dl/, verified by SHA-256.
set -euo pipefail
cd "$(dirname "$0")"
JSCH=2.28.8
BCPROV=1.87
MAVEN=https://repo1.maven.org/maven2

ok() { [ -f "$2" ] && echo "$1  $2" | sha256sum -c --status; } # sha256 file

fetch() { # url sha256 output
    if ok "$2" "$3"; then return; fi
    echo "Downloading ${3##*/}"
    curl -fsSL --retry 3 -o "$3.part" "$1"
    echo "$2  $3.part" | sha256sum -c --quiet
    mv "$3.part" "$3"
}

mkdir -p dl
for f in dl/jsch-*.jar dl/bcprov-*.jar; do # drop other versions: build.sh takes whatever is here
    case $f in "dl/jsch-$JSCH.jar"|"dl/bcprov-jdk18on-$BCPROV.jar") ;; *) rm -f "$f" ;; esac
done

ANDROID_JAR_SHA=14261d2817d558e7fbbf9848216c4f6ec37c134353325eab230acf2af0c25fe7
if ! ok $ANDROID_JAR_SHA dl/android.jar; then
    fetch "https://dl.google.com/android/repository/platform-33_r02.zip" \
        f851b13fe89f8510a1250df5e8593e86176b2428f4f3cbe0e304a85818c07bc8 dl/platform-33.zip
    unzip -p dl/platform-33.zip android-13/android.jar > dl/android.jar
    ok $ANDROID_JAR_SHA dl/android.jar || { echo "android.jar checksum mismatch" >&2; exit 1; }
    rm dl/platform-33.zip
fi
fetch "$MAVEN/com/github/mwiede/jsch/$JSCH/jsch-$JSCH.jar" \
    2afca1357d816028f2ac33f22407d2488a68406682973949cebb1b8ea6688a8b "dl/jsch-$JSCH.jar"
fetch "$MAVEN/org/bouncycastle/bcprov-jdk18on/$BCPROV/bcprov-jdk18on-$BCPROV.jar" \
    12d2d3dd82a9ec15e92ec7c7943ee64f6097c6dc12c07e984f1693b77565b9aa "dl/bcprov-jdk18on-$BCPROV.jar"
echo "Dependencies ready in dl/"
