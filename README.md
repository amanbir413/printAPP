# TonerPrint

Native Android PDF workspace built with Kotlin and Jetpack Compose. Milestones 1 and 2 provide an A4 workspace, offline PDF import and rendering, page navigation, image and text layout objects, crop/transform tools, multi-selection, and undo/redo.

## Build

Requirements: JDK 17 or newer, Android SDK Platform 36, Android Build Tools 36.x, and Gradle (the checked-in wrapper is the supported entry point).

```powershell
.\gradlew.bat assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Current scope

Imported PDF pages are rendered as fixed background pages. Rendering uses Android's `PdfRenderer` off the UI thread. Images are imported through Android Photo Picker or Storage Access Framework and copied into private app storage. Image and text geometry uses A4 millimetres; image source files are retained and crop rectangles are stored separately. Undo/redo stores document metadata snapshots, not bitmap copies.

PDF export, editable project persistence, and guided duplex printing have not been implemented yet. Image-object edits currently live in the running session and are not yet saved as an editable project. See `IMPLEMENTATION_PLAN.md` for the milestone checklist and remaining limitations.

## Milestone 2 refinement

- Gestures run in stable viewport coordinates and store transforms in document millimetres. Bitmap previews remain stable during transforms.
- Manual rotation snaps to 0°, 90°, 180°, and 270° with a 4° entry threshold, 7° release hysteresis, and a temporary alignment guide.
- The crop preview preserves the source aspect ratio. Eight handles move/resize the crop; aspect lock is enabled by default, with `Enable Free Aspect Ratio` for independent dimensions. Crop bounds map to original source pixels and the object's dimensions preserve the resulting crop aspect ratio.
- Automated results are recorded in the refinement completion report. Emulator and connected-device tests are skipped; the user performs physical-device checks.

Verification: `.\gradlew.bat testDebugUnitTest` passed (14 tests, 0 failures); `.\gradlew.bat assembleDebug` passed. APK: `app/build/outputs/apk/debug/app-debug.apk`.
