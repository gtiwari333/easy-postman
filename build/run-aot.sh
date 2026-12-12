#!/usr/bin/env bash
# Run EasyPostman with a JDK startup cache.
#
# - JDK 25+: trains/uses the AOT cache (JEP 483/514).
# - JDK 17-24: trains/uses a dynamic CDS archive (JDK 13+).
#
# The first run trains the cache; close EasyPostman normally so the JVM can
# write it. Later runs reuse it. The cache is tied to the JAR path and its
# timestamp, so it is regenerated when the JAR changes.
#
# Usage:
#   build/run-aot.sh [app arguments...]
#
# Environment:
#   EASY_POSTMAN_JAR        override the fat JAR path
#   EASY_POSTMAN_JAVA_OPTS  extra JVM options (whitespace-separated)
#   JAVA_HOME               JDK to use (defaults to java on PATH)
set -u

ROOT_DIR=$(cd "$(dirname "$0")/.." && pwd) || exit 1

JAR=${EASY_POSTMAN_JAR:-}
if [ -z "$JAR" ]; then
    JAR=$(ls -t "$ROOT_DIR"/easy-postman-app/target/easy-postman-*.jar 2>/dev/null | head -n 1)
fi
if [ -z "$JAR" ] || [ ! -f "$JAR" ]; then
    echo "EasyPostman JAR not found." >&2
    echo "Build it first: mvn -pl easy-postman-app -am -DskipTests clean package" >&2
    echo "Or set EASY_POSTMAN_JAR=/path/to/easy-postman.jar" >&2
    exit 1
fi
JAR=$(cd "$(dirname "$JAR")" && pwd)/$(basename "$JAR")

if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
    JAVA="$JAVA_HOME/bin/java"
else
    JAVA=java
fi
if ! command -v "$JAVA" >/dev/null 2>&1 && [ ! -x "$JAVA" ]; then
    echo "java not found. Set JAVA_HOME or put a JDK 17+ on PATH." >&2
    exit 1
fi

JAVA_VERSION_LINE=$("$JAVA" -version 2>&1 | head -n 1)
SPEC=$("$JAVA" -XshowSettings:properties -version 2>&1 \
    | awk -F'= ' '/^ *java.specification.version = / { print $2; exit }')
FEATURE=${SPEC%%.*}
case "$FEATURE" in
    ''|*[!0-9]*)
        echo "Unable to determine the Java version from: $JAVA_VERSION_LINE" >&2
        exit 1
        ;;
esac
if [ "$FEATURE" -lt 17 ]; then
    echo "EasyPostman requires Java 17+. Found: $JAVA_VERSION_LINE" >&2
    exit 1
fi

JAVA_OPTS=()
if [ -n "${EASY_POSTMAN_JAVA_OPTS:-}" ]; then
    # Deliberately whitespace-split so simple options such as -Xmx2g work.
    read -r -a JAVA_OPTS <<< "$EASY_POSTMAN_JAVA_OPTS"
fi

case "$(uname -s)" in
    Darwin) CACHE_ROOT="${XDG_CACHE_HOME:-$HOME/Library/Caches}/easy-postman" ;;
    *)      CACHE_ROOT="${XDG_CACHE_HOME:-$HOME/.cache}/easy-postman" ;;
esac
CACHE_DIR="$CACHE_ROOT/startup-cache-jdk$FEATURE"
mkdir -p "$CACHE_DIR" || exit 1

if [ "$FEATURE" -ge 25 ]; then
    MODE=aot
    CACHE_FILE="$CACHE_DIR/easy-postman.aot"
else
    MODE=cds
    CACHE_FILE="$CACHE_DIR/easy-postman.jsa"
fi

case "$(uname -s)" in
    Darwin)
        FILE_SIZE=$(stat -f %z "$JAR")
        FILE_MTIME=$(stat -f %m "$JAR")
        ;;
    *)
        FILE_SIZE=$(stat -c %s "$JAR")
        FILE_MTIME=$(stat -c %Y "$JAR")
        ;;
esac
FINGERPRINT_VALUE="$JAR|$FILE_SIZE|$FILE_MTIME|$JAVA_VERSION_LINE"
FINGERPRINT_FILE="$CACHE_DIR/fingerprint"
PENDING_FILE="$CACHE_DIR/fingerprint.pending"

if [ -f "$CACHE_FILE" ] && [ -f "$FINGERPRINT_FILE" ] \
        && [ "$(cat "$FINGERPRINT_FILE")" = "$FINGERPRINT_VALUE" ]; then
    echo "EasyPostman: using ${MODE^^} startup cache: $CACHE_FILE"
    if [ "$MODE" = aot ]; then
        exec "$JAVA" "${JAVA_OPTS[@]}" -XX:AOTCache="$CACHE_FILE" -XX:AOTMode=auto \
            -jar "$JAR" "$@"
    else
        exec "$JAVA" "${JAVA_OPTS[@]}" -XX:SharedArchiveFile="$CACHE_FILE" \
            -Xshare:auto -jar "$JAR" "$@"
    fi
fi

rm -f "$CACHE_FILE" "$FINGERPRINT_FILE"
printf '%s' "$FINGERPRINT_VALUE" > "$PENDING_FILE"

if [ "$MODE" = aot ]; then
    echo "EasyPostman: first run trains the AOT startup cache with JDK $SPEC."
else
    echo "EasyPostman: first run trains the CDS startup archive with JDK $SPEC."
fi
echo "EasyPostman: close the app normally when you are done so the cache can be written."

if [ "$MODE" = aot ]; then
    "$JAVA" "${JAVA_OPTS[@]}" -XX:AOTCacheOutput="$CACHE_FILE" -jar "$JAR" "$@"
else
    "$JAVA" "${JAVA_OPTS[@]}" -XX:ArchiveClassesAtExit="$CACHE_FILE" -jar "$JAR" "$@"
fi
STATUS=$?

if { [ "$STATUS" -eq 0 ] || [ "$STATUS" -eq 130 ] || [ "$STATUS" -eq 143 ]; } \
        && [ -s "$CACHE_FILE" ]; then
    mv "$PENDING_FILE" "$FINGERPRINT_FILE"
    echo "EasyPostman: ${MODE^^} startup cache created: $CACHE_FILE"
else
    rm -f "$PENDING_FILE"
    echo "EasyPostman: startup cache was not created (exit $STATUS); the next run will retry." >&2
fi
exit "$STATUS"
