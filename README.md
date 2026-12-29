# cam.are.na

Move photos and videos from Android into Are.na. Android 11 or later. This is an unofficial app.

[Download the latest APK](https://github.com/tuta-amb/cam.are.na/releases/latest)

Most phones want `cam.are.na-arm64-v8a.apk`. There are also builds for `armeabi-v7a`, `x86` and `x86_64`, and `cam.are.na.apk` runs on all of them but is the largest. Every build has the same signature and version, so any of them updates an existing install.

<a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://add/https://github.com/tuta-amb/cam.are.na"><img src="docs/badges/obtainium.png" height="48" alt="Get it on Obtainium"></a>

<p><img src="docs/screenshots/01-sign-in.png" width="200" alt="Sign in"> <img src="docs/screenshots/02-collections.png" width="200" alt="Collections"> <img src="docs/screenshots/03-all.png" width="200" alt="All"> <img src="docs/screenshots/04-editions.png" width="200" alt="Editions"> <img src="docs/screenshots/05-date-range.png" width="200" alt="Date range"> <img src="docs/screenshots/06-channel.png" width="200" alt="Channel"> <img src="docs/screenshots/07-upload.png" width="200" alt="Uploading"> <img src="docs/screenshots/08-results.png" width="200" alt="Results"> <img src="docs/screenshots/09-delete-confirm.png" width="200" alt="Delete forever"></p>

Emulator captures with generated photos, refreshed on each release.

1. Sign in with Are.na and allow access to the photos or videos you want to move.
2. Open a folder or All. Tap to select a file, long-press and drag or set two endpoints to select a range, or use Date range. Open an editions badge to pick specific files in a stack.
3. Choose a channel, search your channels, or paste an Are.na channel ID or URL. Confirm the destination before starting the batch. Files are sent one at a time, and the next one starts while earlier ones are still being checked.
4. Check the results and open the channel. Trash only offers verified uploads by default; the app compares the downloadable original against the file on the device. The optional skipped/failed-file switches are off by default. Delete forever requires its own confirmation. Android also asks before either removal, unless you allow the optional media management access (offered once; also under Settings > Apps > Special app access).

Images over 25 MiB or videos over 250 MiB are not uploaded. A DNG is uploaded using a `.tiff` filename, without changing the bytes. Uploads request original media, including any GPS stored in the file. If Are.na cannot serve the original bytes, the device file is kept. Check the channel and try a batch of disposable copies before using this for an archive.

BMP, TIFF and DNG are uploaded as they are. Their block description gets a link to the viewer, which decodes TIFF and DNG in the browser and saves the untouched original: **Preview original .bmp image**, **Preview original .tif image** or **Download original .dng image**. JP2, TGA, PPM, QOI and camera raws other than DNG (CR2, CR3, NEF, ARW, RAF and so on) are refused by Are.na, as are 3GP, TS, WMV and FLV video, so the gallery shows them but does not let you select them.

Are.na cannot process MKV, so a compatible one is uploaded as an MP4 copy, without re-encoding: one H.264, HEVC, AV1 or VP9 video with at most one AAC or Opus track. Chapter starts and names are carried over (as a `chpl` list, which QuickTime does not show); writer and title tags are not. Every frame and chapter is compared before upload and again against what Are.na stores. MKVs with subtitles, more audio tracks, attachments, other tags or HDR metadata are not uploaded and are listed as unsupported.

HEIC, HEIF, AVIF, JPEG XL and ICO are uploaded as EPUB attachments with a separate JPEG cover. The EPUB contains the original file, uncompressed and unchanged. Use **Download original .ext image** in the Are.na block description to open the image in a browser, or unzip the EPUB to get the `original` file. Right-click or long-press and save the link (or Alt-click on desktop) to save the original. If a cover cannot be made on the device, the upload fails rather than silently dropping it or converting the file.

Only byte-verified uploads (and paths you explicitly import) go into uploaded history. Prior versions did not keep verification results for past batches, so the app can only identify already-recorded unverified paths from the last batch.

## Build and checks

GitHub Actions runs the unit tests, Android lint, and an emulator smoke check. `./gradlew testSmokeUnitTest lintSmoke assembleSmoke` runs the first three build steps locally with Android SDK 37.1 and the build tools specified in `app/build.gradle.kts`. The emulator's screenshot app is a separate preview package with generated photos and no Are.na traffic. That build does not ship. The production OAuth callback is the exact HTTPS route at `tuta-amb.github.io/cam.are.na/oauth-callback`.

### Filename notes

The Pixel Camera `11.0.073.961838058.30` Google-signed Android 17 base APK (version code `69623218`, acquired via [APKPure](https://apkpure.net/google-camera/com.google.android.GoogleCamera/download)) was inspected for filename behavior. It supports `PXL_` and a UTC timestamp with millisecond precision. Its writer paths include `RAW`, `NIGHT`, `NIGHT.RAW`, `PANO`, `MACRO_FOCUS`, `MACRO_FOCUS.RAW`, numbered `TS-000` forms, `VB-01.COVER`/`VB-02.MAIN`, and `NS-01.COVER`/`NS-02.MAIN`. An `EC-02.MAIN` form also appears in a recording path; the label stays `EC` rather than assigning it a product name.

The [Android Motion Photo format](https://developer.android.google.cn/media/platform/motion-photo-format) describes the `MP` filename ending and embedded video. Legacy portrait and exported burst, edit, and exposure variants have separate [historical](https://9to5google.com/2020/08/20/google-camera-7-5-pxl/) and [export](https://github.com/Kjegla/ArchivePrep/blob/main/GOOGLE_TAKEOUT_NOTES.md) evidence. One Camera build cannot establish which suffixes every device, later release, Google Photos export or external editor writes. A suffix is not proof of file format. Unrecognized names are not treated as proof two files are editions of one another.

## Slop disclaimer

AI-generated slop made at the account owner's request. Read the code before trusting it with private files or deleting originals. Unofficial, not affiliated with Are.na.

[The Unlicense](UNLICENSE) applies to project code. The launcher graphic combines Are.na's mark with a viewfinder. Are.na's mark is theirs.
