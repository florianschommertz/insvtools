# InsvTools

A toolkit for cutting Insta360 camera video files (`*.insv`, `*.lrv`) without losing the camera metadata (gyro, GPS, exposure) that Insta360 Studio needs.

## Install on a Mac

Works on a default Mac — no Homebrew, no admin password, no Java setup. Open Terminal (⌘ Space, type "Terminal") and paste:

```
curl -fsSL https://raw.githubusercontent.com/florianschommertz/insvtools/master/install-mac.sh | bash
```

(From a cloned repo just run `./install-mac.sh` — it then uses your local build.)

The script installs everything into `~/Library/Application Support/InsvTools`:

* InsvTools itself (your local build, or the latest GitHub release)
* a private Java runtime — nothing is installed system-wide
* `ffmpeg`/`ffprobe` for preview thumbnails (skipped if you already have them)
* the `insvtools` command for Terminal
* **`~/Applications/InsvTools.app` — drag a clip onto it (or its Dock icon) and the cutting UI opens with that file.** Double-clicking it opens the UI with a file dialog.

To uninstall, delete `~/Library/Application Support/InsvTools` and `~/Applications/InsvTools.app`.

## Quick start

The comfy way: **drag an `.insv` or `.lrv` file onto `InsvTools.app`**. Your browser opens the cutting UI — scrub the filmstrip, mark segments (`I` = start, `O` = end), press "Cut segments".

From Terminal:

```
insvtools preview VID_20221218_231825_00_677.insv
```

The filename is optional — `insvtools preview` alone opens the UI with an "Open…" button (native file dialog). All files of the recording (VID + LRV) are processed together; segments are written as `<name>.cut1.insv`, `<name>.cut2.insv`, … next to the originals, in full quality with metadata preserved.

Cutting without the UI:

```
insvtools cut --start-time=10.500 --end-time=1:40.125 VID_20221218_231825_00_677.insv
```

If you run the jar instead of the native binary, replace `insvtools` with `java -jar insvtools.jar`.

Good to know:

* Cuts always start at a keyframe, so a segment may begin slightly earlier than the marked start time.
* The filmstrip and preview frames need [ffmpeg](https://ffmpeg.org) on your PATH (`brew install ffmpeg` on macOS). Cutting itself works without it.
* Time format is `[MM:]SS[.SSS]`.

## Commands

### preview

```
insvtools preview [--port=<port>] [--ffmpeg=<path>] [<filename>]
```

| Parameter   | Description                                                          |
|-------------|----------------------------------------------------------------------|
| `--port`    | HTTP port of the local web UI (8990 by default)                      |
| `--ffmpeg`  | Path to the ffmpeg binary (`ffmpeg` from PATH by default)            |

The page plays the video with the browser's own decoder (the low-resolution LRV file is used automatically when present). If the browser can't play the file, the page falls back to server-rendered preview frames — everything else keeps working.

### cut

```
insvtools cut [--start-time=<time>] [--end-time=<time>] [--group=<true/false>] [--out-file=<filename>] <filename>
```

| Parameter             | Description                                                                     |
|-----------------------|----------------------------------------------------------------------------------|
| `--start-time`        | Start time (beginning of file by default)                                       |
| `--end-time`          | End time (end of file by default)                                               |
| `--group`             | Also process the other files of the recording, e.g. LRV (true by default)       |
| `--out-file`          | Output file name (`<name>.cut.insv` by default)                                 |
| `--timestamp-scale`   | Gyro records timestamp scale (autodetected by default)                          |

### Metadata commands

For `*.insv` format exploration: `dump-meta`, `extract-meta`, `replace-meta`, `remove-meta`, `decompose-meta`, `compose-meta`. Run `insvtools` without arguments for their parameters.

## Building from source

Jar (needs Maven and JDK 8+):

```
mvn clean package -DskipTests
```

Produces `target/release-package/insvtools-<version>.zip` with the jar and all dependencies.

Native binary (needs Maven and [GraalVM with native-image](https://www.graalvm.org/latest/reference-manual/native-image/#prerequisites)):

```
mvn clean test-compile
mvn exec:exec@java-agent -Pnative -Dagent
mvn package -Pnative -Dagent -DskipTests
```

Produces `target/release-package/insvtools-native-<version>.zip` with the standalone `insvtools` executable.
