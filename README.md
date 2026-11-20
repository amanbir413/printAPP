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

- Stable viewport-coordinate gestures preserve document-mm transforms. Rotation snaps at 0°, 90°, 180°, and 270°. Cropping uses source pixel bounds and updates object aspect ratio.
- Physical-device checks remain the user's responsibility. No emulator or connected-device tests are run.

## Milestone 3 processing

- Inserted images, selected regions, and full pages use separate adjustment targets. Processing parameters and text masks are stored in document metadata and undo/redo snapshots; source images and imported PDFs remain unchanged.
- Darkness, brightness, contrast, grayscale, invert, and sharpness share one pixel algorithm. Image opacity remains an image-object property. Reset, per-control reset, preview, apply, cancel, and one-step history are supported.
- Region rectangles use A4 millimetres, support drag creation, movement, edge/corner resize, multiple independent targets, delete/clear, and dimension presets. Page operations flatten only for display, so objects remain editable in the document model.
- Image-only mode protects editable text boxes, user-drawn masks, detected PDF text bounds on Android API 35+, and OCR text bounds. Text masks can be added/removed and are shown in the workspace/preview. The bundled ML Kit Latin+Devanagari model runs on-device without a runtime model download.
- Apply to all pages is offered only from the full-page adjustment panel. Each page uses its own composition and text masks.
- OCR cannot guarantee full text preservation. It can miss small, faint, rotated, stylized, or overlapping text; review the green masks and add manual masks when needed.
- `PdfRenderer` exposes text bounds on API 35+, but does not expose embedded image pixels/placements for editing. PDF background adjustments therefore process a rendered page composition in the editor; they do not rewrite individual PDF image objects or the original PDF. PDF export is a later milestone.
- ML Kit's bundled OCR is an offline, on-device Google SDK under the [ML Kit Terms of Service](https://developers.google.com/ml-kit/terms), not an Apache-licensed library. OCR input is processed on-device and is not sent to Google servers.

Verification: `.\gradlew.bat testDebugUnitTest` passed (23 tests, 0 failures); `.\gradlew.bat assembleDebug` passed. The APK is `app/build/outputs/apk/debug/app-debug.apk` (63,938,854 bytes). Its size includes the bundled offline Latin and Devanagari OCR models.
