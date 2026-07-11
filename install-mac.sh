#!/bin/bash
# InsvTools installer for macOS.
# No Homebrew and no admin rights required: everything is installed into
# ~/Library/Application Support/InsvTools and an 'insvtools' command is put on your PATH.
#
# Usage:
#   ./install-mac.sh              (from a cloned repo, uses the local build if present)
#   curl -fsSL https://raw.githubusercontent.com/florianschommertz/insvtools/master/install-mac.sh | bash
#
# Uninstall: remove ~/Library/Application Support/InsvTools and the PATH line in ~/.zprofile.
set -euo pipefail

APP_DIR="$HOME/Library/Application Support/InsvTools"
REPO="florianschommertz/insvtools"
UPSTREAM_REPO="alex-plekhanov/insvtools"

case "$(uname -m)" in
    arm64)  JRE_ARCH="aarch64"; FFMPEG_ARCH="arm64" ;;
    x86_64) JRE_ARCH="x64";     FFMPEG_ARCH="amd64" ;;
    *) echo "Unsupported architecture: $(uname -m)"; exit 1 ;;
esac

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

mkdir -p "$APP_DIR/bin"

# ---------------------------------------------------------------- insvtools itself

find_local_zip() {
    local script_dir
    script_dir=$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")" 2>/dev/null && pwd) || return 1
    ls "$script_dir"/target/release-package/insvtools-*.zip 2>/dev/null | grep -v native | head -1
}

release_zip_url() { # $1 = github repo
    curl -fsSL "https://api.github.com/repos/$1/releases/latest" 2>/dev/null |
        grep -o '"browser_download_url": *"[^"]*insvtools[^"]*\.zip"' |
        grep -v native | grep -o 'https://[^"]*' | head -1
}

ZIP=$(find_local_zip || true)

if [ -n "$ZIP" ]; then
    echo "Installing InsvTools from local build: $ZIP"
else
    URL=$(release_zip_url "$REPO" || true)
    [ -n "$URL" ] || URL=$(release_zip_url "$UPSTREAM_REPO" || true)

    if [ -z "$URL" ]; then
        echo "No local build found and no downloadable release available."
        echo "Build the project first (mvn clean package -DskipTests) and re-run this script."
        exit 1
    fi

    echo "Downloading InsvTools: $URL"
    ZIP="$TMP/insvtools.zip"
    curl -fSL --progress-bar -o "$ZIP" "$URL"
fi

rm -rf "$APP_DIR/app"
mkdir -p "$APP_DIR/app"
unzip -qo "$ZIP" -d "$APP_DIR/app"

JAR=$(ls "$APP_DIR"/app/*/insvtools.jar 2>/dev/null | head -1)
if [ -z "$JAR" ]; then
    echo "insvtools.jar not found in the archive."; exit 1
fi

# ---------------------------------------------------------------- Java runtime

if [ ! -x "$APP_DIR"/jre/*/Contents/Home/bin/java ] 2>/dev/null; then
    if /usr/libexec/java_home -v 1.8+ >/dev/null 2>&1; then
        echo "Using the Java already installed on this Mac."
    else
        echo "Downloading a private Java runtime (Temurin JRE 17, ~45 MB)..."
        curl -fSL --progress-bar -o "$TMP/jre.tar.gz" \
            "https://api.adoptium.net/v3/binary/latest/17/ga/mac/$JRE_ARCH/jre/hotspot/normal/eclipse"
        rm -rf "$APP_DIR/jre"
        mkdir -p "$APP_DIR/jre"
        tar -xzf "$TMP/jre.tar.gz" -C "$APP_DIR/jre"
    fi
fi

# ---------------------------------------------------------------- ffmpeg (optional, for the preview UI)

if ! command -v ffmpeg >/dev/null 2>&1 && [ ! -x "$APP_DIR/bin/ffmpeg" ]; then
    echo "Downloading ffmpeg + ffprobe (used by 'insvtools preview' for thumbnails)..."
    for tool in ffmpeg ffprobe; do
        if curl -fSL --progress-bar -o "$TMP/$tool.zip" \
                "https://ffmpeg.martin-riedl.de/redirect/latest/macos/$FFMPEG_ARCH/release/$tool.zip"; then
            unzip -qo "$TMP/$tool.zip" -d "$APP_DIR/bin" "$tool" 2>/dev/null ||
                unzip -qo "$TMP/$tool.zip" -d "$APP_DIR/bin"
            chmod +x "$APP_DIR/bin/$tool" 2>/dev/null || true
        else
            echo "  Could not download $tool - the preview UI will work without thumbnails."
        fi
    done
fi

# ---------------------------------------------------------------- launcher

# Opens a file in the preview UI: reuses a running preview server if there is one,
# otherwise starts a new one. Used by the drag&drop app, works standalone too.
cat > "$APP_DIR/bin/insvtools-open" <<'OPENER'
#!/bin/bash
DIR="$HOME/Library/Application Support/InsvTools"
URL="http://127.0.0.1:8990"

if curl -s -m 1 "$URL/info" >/dev/null 2>&1; then
    if [ -n "${1:-}" ]; then
        printf '{"path":"%s"}' "$1" | curl -s -X POST -d @- "$URL/open" >/dev/null
    fi
    open "$URL/"
elif [ -n "${1:-}" ]; then
    exec "$DIR/bin/insvtools" preview "$1"
else
    exec "$DIR/bin/insvtools" preview
fi
OPENER
chmod +x "$APP_DIR/bin/insvtools-open"

# Drag&drop app: drop an *.insv/*.lrv file onto it (or its Dock icon) to open the preview UI.
if command -v osacompile >/dev/null 2>&1; then
    cat > "$TMP/droplet.applescript" <<'DROPLET'
on open theFiles
	do shell script openerPath() & " " & quoted form of (POSIX path of item 1 of theFiles) & " >/dev/null 2>&1 &"
end open

on run
	do shell script openerPath() & " >/dev/null 2>&1 &"
end run

on openerPath()
	return quoted form of ((POSIX path of (path to home folder)) & "Library/Application Support/InsvTools/bin/insvtools-open")
end openerPath
DROPLET
    mkdir -p "$HOME/Applications"
    rm -rf "$HOME/Applications/InsvTools.app"

    if osacompile -o "$HOME/Applications/InsvTools.app" "$TMP/droplet.applescript" 2>/dev/null; then
        DROPLET_NOTE="Drag&drop app installed: ~/Applications/InsvTools.app (drop a video onto it, or keep it in the Dock)."
    else
        DROPLET_NOTE=""
    fi
fi

cat > "$APP_DIR/bin/insvtools" <<'LAUNCHER'
#!/bin/bash
DIR="$HOME/Library/Application Support/InsvTools"
export PATH="$DIR/bin:$PATH"
JAVA=$(ls "$DIR"/jre/*/Contents/Home/bin/java 2>/dev/null | head -1)
[ -n "$JAVA" ] || JAVA=java
JAR=$(ls "$DIR"/app/*/insvtools.jar | head -1)
exec "$JAVA" -jar "$JAR" "$@"
LAUNCHER
chmod +x "$APP_DIR/bin/insvtools"

# ---------------------------------------------------------------- PATH

PATH_LINE='export PATH="$HOME/Library/Application Support/InsvTools/bin:$PATH"'

if [ -w /usr/local/bin ]; then
    ln -sf "$APP_DIR/bin/insvtools" /usr/local/bin/insvtools
    echo
    echo "Done. Try it:  insvtools preview <your video>.insv"
elif ! grep -qs "InsvTools/bin" "$HOME/.zprofile" 2>/dev/null; then
    printf '\n%s\n' "$PATH_LINE" >> "$HOME/.zprofile"
    echo
    echo "Done. Open a NEW Terminal window, then try:  insvtools preview <your video>.insv"
else
    echo
    echo "Done. Try it:  insvtools preview <your video>.insv"
fi

if [ -n "${DROPLET_NOTE:-}" ]; then
    echo "$DROPLET_NOTE"
fi
