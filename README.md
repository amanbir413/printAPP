# TonerPrint

Native Android PDF workspace built with Kotlin and Jetpack Compose. The editor provides an A4 workspace, offline PDF import and rendering, page navigation, image and text layout objects, crop/transform tools, multi-selection, and undo/redo.

The A4 sheet automatically fits the available workspace and cannot be pinched or zoomed. Image and inserted PDF-page objects keep their own movable, resizable, rotatable and croppable transforms.

## Build

Requirements: JDK 17 or newer, Android SDK Platform 36, Android Build Tools 36.x, and the checked-in Gradle wrapper.

```powershell
.\gradlew.bat assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Processing

- Document content is always displayed in grayscale using perceived luminance. There is no grayscale toggle; imported PDFs and images remain unchanged in app-private storage.
- The Fade slider uses `G + (255 - G) × F` after optional grayscale inversion. It preserves alpha and leaves white pixels white when inversion is off.
- The same non-destructive processing engine handles inserted images, rectangular regions, and full-page compositions. Apply-to-all-pages is available only for full-page processing.
- Preview is recalculated from source content. Apply creates one undo entry; reset restores the default grayscale appearance.
- OCR, text-preservation modes, and text masks have been removed with their dependencies.

PDFs can be opened as multipage documents with fixed page backgrounds or inserted one page at a time as independent editable objects. Inserted PDF sources are retained in app-private storage; rendered pages use a bounded cache and are not rerendered during ordinary object gestures.

PDF export, editable project persistence, and guided duplex printing have not been implemented. Page processing is an in-app preview and does not rewrite the original PDF. Embedded PDF objects are not individually extracted. No emulator or connected-device tests are run; physical-device testing is the user's responsibility.
