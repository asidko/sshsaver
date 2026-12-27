#!/usr/bin/env bash
# Builds and signs SSHSaver.apk without Gradle. Run ./fetch-deps.sh once first.
# shellcheck disable=SC2046,SC2035  # our file names have no spaces or leading dashes
set -euo pipefail
cd "$(dirname "$0")"
SDK=dl/android.jar
JSCH=$(ls dl/jsch-*.jar 2>/dev/null || true); BC=$(ls dl/bcprov-*.jar 2>/dev/null || true)
[ -f $SDK ] && [ -f "$JSCH" ] && [ -f "$BC" ] || { echo "Missing dependencies: run ./fetch-deps.sh first" >&2; exit 1; }

# Release key: sshsaver.jks + its password in $SSHSAVER_KS_PASS or the file .ks-pass (both untracked).
# Without it, sign with a throwaway key: the APK works but can't update a release install.
if [ -f sshsaver.jks ]; then
    KS=sshsaver.jks
    [ -n "${SSHSAVER_KS_PASS:-}" ] || SSHSAVER_KS_PASS=$(cat .ks-pass)
else
    KS=dl/debug.jks; SSHSAVER_KS_PASS=android
    echo "No sshsaver.jks: signing with a throwaway key" >&2
    [ -f $KS ] || keytool -genkeypair -keystore $KS -storepass android -keypass android -alias debug -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=SSH Saver debug"
fi
export SSHSAVER_KS_PASS

# Libraries: dexed once per version pair, as classes2.dex and up (classes.dex is the app).
# META-INF holds multi-release classes and jar signatures: Android uses neither.
LIBDEX=dl/lib-dex/$(basename "$JSCH" .jar)+$(basename "$BC" .jar)
if [ ! -d "$LIBDEX" ]; then
    rm -rf dl/lib-dex dl/lib-tmp; mkdir -p dl/lib-dex dl/lib-tmp/out dl/lib-tmp/apk/META-INF/licenses
    cp "$JSCH" dl/lib-tmp/jsch.jar; cp "$BC" dl/lib-tmp/bcprov.jar
    zip -qd dl/lib-tmp/jsch.jar 'META-INF/*'; zip -qd dl/lib-tmp/bcprov.jar 'META-INF/*'
    d8 --release --min-api 26 --lib $SDK --output dl/lib-tmp/out dl/lib-tmp/jsch.jar dl/lib-tmp/bcprov.jar
    n=2
    for d in dl/lib-tmp/out/*.dex; do mv "$d" dl/lib-tmp/apk/classes$n.dex; n=$((n + 1)); done
    # The libraries' licenses ask to be shipped with binaries.
    for l in LICENSE.txt LICENSE.JZlib.txt LICENSE.jBCrypt.txt; do unzip -p "$JSCH" META-INF/$l > dl/lib-tmp/apk/META-INF/licenses/jsch-$l; done
    unzip -p "$BC" META-INF/LICENSE.md > dl/lib-tmp/apk/META-INF/licenses/bcprov-LICENSE.md
    mv dl/lib-tmp/apk "$LIBDEX"; rm -rf dl/lib-tmp
fi

rm -rf build && mkdir -p build/gen build/classes build/apk
aapt2 compile --dir app/res -o build/res.zip
aapt2 link -o build/unsigned.apk -I $SDK --manifest app/AndroidManifest.xml --java build/gen build/res.zip
javac -nowarn --release 8 -cp "$SDK:$JSCH:$BC" -d build/classes $(find app/src build/gen -name '*.java')
d8 --release --min-api 26 --lib $SDK --classpath "$JSCH" --classpath "$BC" --output build/apk $(find build/classes -name '*.class')
cp -R "$LIBDEX"/. build/apk/
(cd build/apk && zip -qr ../unsigned.apk *.dex META-INF)
zipalign -f -p 4 build/unsigned.apk build/aligned.apk
apksigner sign --ks $KS --ks-pass env:SSHSAVER_KS_PASS --out SSHSaver.apk build/aligned.apk
if [ -d ~/storage/downloads ]; then cp SSHSaver.apk ~/storage/downloads/SSHSaver.apk; fi # Termux
ls -la SSHSaver.apk
