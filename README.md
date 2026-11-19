# TonerPrint

Native Android PDF workspace built with Kotlin and Jetpack Compose. Milestones 1 and 2 provide an A4 workspace, offline PDF import and rendering, page navigation, image and text layout objects, crop/transform tools, multi-selection, and undo/redo.

## Build

Requirements: JDK 17 or newer, Android SDK Platform 36, Android Build Tools 36.x, and Gradle (the checked-in wrapper is the supported entry point).

```powershell
./gradlew.bat assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Current scope

Imported PDF pages are rendered as fixed background pages. Rendering uses Android's `PdfRenderer` off the UI thread. Images are imported through Android Photo Picker or Storage Access Framework and copied into private app storage. Image and text geometry uses A4 millimetres; image source files are retained and crop rectangles are stored separately. Undo/redo stores document metadata snapshots, not bitmap copies.

PDF export, editable project persistence, and guided duplex printing have not been implemented yet. Image-object edits currently live in the running session and are not yet saved as an editable project. See [IMPLEMENTATION_PLAN.md](IMPLEMENTATION_PLAN.md) for the milestone checklist and remaining limitations.

## Milestone 2 verification

- `.\gradlew.bat testDebugUnitTest` — passed (8 JVM unit tests).
- `.\gradlew.bat assembleDebug` — passed.
- Physical-device interaction checks are left to the user. Emulator tests are skipped per the development instruction.
