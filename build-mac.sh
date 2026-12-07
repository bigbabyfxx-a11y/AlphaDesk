#!/bin/sh
set -eu

CDPATH="" cd -- "$(dirname -- "$0")"

VERSION="5.3.0"
BUILD_DMG=0
BUILD_ZIP=0
for arg in "$@"; do
  case "$arg" in
    --dmg) BUILD_DMG=1 ;;
    --zip) BUILD_ZIP=1 ;;
  esac
done

# Auto-detect Maven & JDK 21 across standard PATH and Homebrew (Apple Silicon / Intel)
if [ -z "${MVN:-}" ]; then
  if command -v mvn >/dev/null 2>&1; then MVN="mvn"
  elif [ -x /opt/homebrew/bin/mvn ]; then MVN="/opt/homebrew/bin/mvn"
  elif [ -x /usr/local/bin/mvn ]; then MVN="/usr/local/bin/mvn"
  else echo "Error: Maven (mvn) not found." >&2; exit 1
  fi
fi

if [ -z "${JAVA_HOME_21:-}" ]; then
  if [ -x /opt/homebrew/opt/openjdk@21/bin/jpackage ]; then
    JAVA_HOME_21="/opt/homebrew/opt/openjdk@21"
  elif [ -x /usr/local/opt/openjdk@21/bin/jpackage ]; then
    JAVA_HOME_21="/usr/local/opt/openjdk@21"
  elif [ -n "${JAVA_HOME:-}" ] && [ -x "${JAVA_HOME}/bin/jpackage" ]; then
    JAVA_HOME_21="${JAVA_HOME}"
  fi
fi

if [ -n "${JAVA_HOME_21:-}" ]; then
  export JAVA_HOME="${JAVA_HOME_21}"
  JAVA_BIN="${JAVA_HOME_21}/bin/java"
  JPACKAGE="${JPACKAGE:-${JAVA_HOME_21}/bin/jpackage}"
else
  JAVA_BIN="${JAVA_BIN:-java}"
  JPACKAGE="${JPACKAGE:-jpackage}"
fi

ARCH="$(uname -m)"
if [ "$ARCH" = "arm64" ]; then ARCH_LABEL="arm64"; else ARCH_LABEL="x64"; fi

echo "[1/5] Compiling Java 21 shaded JAR & test classes..."
"$MVN" -DskipTests clean test-compile package

echo "[2/5] Running unit tests..."
"$JAVA_BIN" -Djava.awt.headless=true -cp "target/test-classes:target/alpha-bsc-monitor-${VERSION}.jar" AlphaDeskTest

echo "[3/5] Generating macOS Retina .icns icon & compiling Keychain helper..."
mkdir -p target/app-input target/dist target/icons
rm -rf "target/dist/AlphaDesk-v${VERSION}.app"
"$JAVA_BIN" -Djava.awt.headless=true -cp "target/alpha-bsc-monitor-${VERSION}.jar" AlphaMonitor --export-icons target/icons

cp "target/alpha-bsc-monitor-${VERSION}.jar" target/app-input/
/usr/bin/swiftc -O keychain-helper.swift -o target/app-input/alpha-keychain-helper
chmod +x target/app-input/alpha-keychain-helper

echo "[4/5] Packaging AlphaDesk-v${VERSION}.app..."
"$JPACKAGE" \
  --type app-image \
  --name "AlphaDesk-v${VERSION}" \
  --app-version "${VERSION}" \
  --vendor "AlphaDesk" \
  --mac-package-identifier local.codex.alpha-bsc \
  --icon target/icons/AlphaDesk.icns \
  --input target/app-input \
  --main-jar "alpha-bsc-monitor-${VERSION}.jar" \
  --main-class AlphaMonitor \
  --java-options -Dfile.encoding=UTF-8 \
  --dest target/dist

/usr/bin/codesign --verify --deep --strict "target/dist/AlphaDesk-v${VERSION}.app"
echo "Verified .app: $(pwd)/target/dist/AlphaDesk-v${VERSION}.app"

if [ "$BUILD_ZIP" -eq 1 ]; then
  ZIP_OUT="target/dist/AlphaDesk-v${VERSION}-macOS-${ARCH_LABEL}.app.zip"
  rm -f "$ZIP_OUT"
  /usr/bin/ditto -c -k --sequesterRsrc --keepParent "target/dist/AlphaDesk-v${VERSION}.app" "$ZIP_OUT"
  echo "Created ZIP: $(pwd)/$ZIP_OUT"
fi

if [ "$BUILD_DMG" -eq 1 ]; then
  echo "[5/5] Building macOS DMG installer..."
  DMG_OUT="target/dist/AlphaDesk-v${VERSION}-macOS-${ARCH_LABEL}.dmg"
  rm -f "$DMG_OUT" target/dist/*.dmg
  "$JPACKAGE" \
    --type dmg \
    --name "AlphaDesk" \
    --app-version "${VERSION}" \
    --vendor "AlphaDesk" \
    --icon target/icons/AlphaDesk.icns \
    --app-image "target/dist/AlphaDesk-v${VERSION}.app" \
    --dest target/dist
  GENERATED_DMG="$(ls target/dist/*.dmg | head -n 1)"
  if [ -n "$GENERATED_DMG" ] && [ "$GENERATED_DMG" != "$DMG_OUT" ]; then
    mv -f "$GENERATED_DMG" "$DMG_OUT"
  fi
  echo "Created DMG: $(pwd)/$DMG_OUT"
fi

echo "Done!"
