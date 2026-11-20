# TonerPrint implementation plan

## Environment and dependency decision

The starting workspace contained no project files. Android Studio, Temurin 21, and Android SDK Platform 36 / Build Tools 36 are now installed on the development host. The SDK path is configured locally in ignored `local.properties`.

The app targets Android API 36 (Android 16) with minSdk 26, Kotlin, Compose, and Material 3. Gradle dependency versions are centralized in `gradle/libs.versions.toml`. `PdfRenderer` is the Milestone 1 PDF renderer: it is an Android platform API (API 21+), works offline, and carries no added library license or binary-size burden. It preserves the imported source by copying it into app-private cache and renders one page at a time. Rendering is a preview path; it does not rewrite or split PDF content.

`PdfBox-Android` is a potential later export/extraction dependency. Its upstream project is an Apache-2.0 Android port of Apache PDFBox, but the available release coordinates (2.0.27.0) should be evaluated against required export APIs and transitive dependencies before adding it. PDFBox is not needed for Milestone 1, so it is intentionally not included at this stage. Native `PdfDocument` is another export option for generated pages, but would rasterize imported backgrounds and must not be described as preserving vector content.

Primary references checked on 2026-11-19:

- [Android PdfRenderer API](https://developer.android.com/reference/android/graphics/pdf/PdfRenderer)
- [Jetpack Compose BOM](https://developer.android.com/develop/ui/compose/bom)
- [PDFBox Android port and license](https://github.com/TomRoush/PdfBox-Android)
- [Android SDK Manager](https://developer.android.com/tools/sdkmanager)

## Architecture

- `MainActivity`: Android entry point and SAF / Photo Picker launchers.
- `EditorModels`: immutable document-relative objects and page models. Image objects keep source path, crop rectangle, position, size, and rotation; text objects keep content and appearance.
- `EditorDocument`: observable page collection with bounded undo/redo snapshots. History stores metadata/path references rather than bitmaps.
- `ImageAssetStore`: copies selected image bytes into app-private storage and decodes previews through a bounded bitmap LRU cache. `PdfPageStore` caches rendered pages by source, page and resolution.
- `PageModel`: imported pages refer to a fixed source PDF page index; blank pages have no PDF background. Both can contain independent editor objects.
- `PdfRenderer`: opens the private cached source on `Dispatchers.IO` and rasterizes only the requested page for display. The source PDF stays unmodified.
- Compose workspace: dark editor shell, fixed fitted A4 preview, synchronized object transforms, crop/text dialogs, page controls, margin guide, and page strip.
- Storage: document PDFs are copied to app cache; inserted PDF-object sources and imported images stay under app-private files. Document models are held in memory and are not written to a project file.

## Milestones

### Milestone 1 — Foundation

- [x] Native Android / Compose project structure and dark workspace.
- [x] A4 proportional preview and margin guide toggle.
- [x] SAF PDF import with offline page rendering.
- [x] Page navigation and blank page insertion/deletion.
- [x] A4 preview automatically fits the available viewport.
- [x] Build on Android SDK and verify the baseline APK.
- [ ] Landscape pages, custom margins, and PDF error fixtures.

### Milestone 2 — Layout editor

- [x] Photo Picker multi-image insertion and SAF image file import; source bytes copied into private storage.
- [x] Independent image objects with document-mm positions, move, pinch resize, rotation gesture/control, corner resize handle, and non-destructive crop rectangle editor.
- [x] Single and multi-selection; group move/resize/rotation, duplicate/delete, left alignment, and layer ordering.
- [x] Import all pages of a PDF as a new sequence of A4 pages, with one cached, editable PDF-backed image object per page, while retaining open-as-document import.
- [x] Keep image content and its selection boundary under the same stable object node and transform state.
- [x] Independent text boxes with edit, font size, alignment, colour, move, resize, duplicate, and delete.
- [x] Bounded metadata-only undo/redo history; a continuous gesture is committed as one history operation.
- [x] Unit coverage for object history, per-page storage, crop constraints, and A4 coordinate scale.
- [ ] Manual interaction verification on a physical Android device; physical-device testing is delegated to the user. Automated checks here are limited to Gradle builds and lightweight JVM unit tests.

### Milestone 3 — Unified toner saver

- [x] Non-destructive grayscale-first image, region, and full-page processing with one fade slider, optional inversion, preview, reset, cancel, apply, and history.
- [x] A4-mm region selectors with presets, multi-selection, move, edge/corner resize, delete/clear, and exact outside-region pixel preservation.
- [x] Remove OCR, text-preservation modes, text masks, and their dependencies; all content in a selected target is treated uniformly.
- [x] Full-page target and strict full-page-only Apply to all pages control.
- [ ] Physical-device review of the new UI and processing results; performed by the user.

### Milestone 4 — Export and persistence

- [ ] PDF export with explicit raster/vector preservation behaviour and output DPI choice.
- [ ] Versioned ZIP project manifest, atomic saves, autosave, recovery, and recent-project list.

### Milestone 5 — Printing

- [ ] Android Print Framework submission, odd/even subsets, long/short edge order, and a confirmation-gated manual reinsertion flow.
- [ ] Calibration procedure and printer-specific profiles; never infer physical completion from job submission.

## Limitations of this foundation

Milestone 2 editing state is session-only: app process death discards page/object arrangements. Imported image files are private app files and currently lack project-driven garbage collection. Group alignment currently includes left alignment; distribution and other alignment presets are not implemented. PDF export and printing remain later milestones. On-device rendering uses Android's renderer and may reject password-protected or unsupported PDFs. The PDF import path also lacks a large-file quota and cache cleanup policy.

## Milestone 2 verification

- Root cause: pointer input was attached to a visual node whose position, size, and rotation changed during the gesture. Pointer coordinates shifted coordinate frames as each update recomposed, while previous pointer samples belonged to the old frame. This transform feedback produced unstable deltas and visible vibration.
- Gesture input now runs on a stable, untransformed viewport overlay. Pointer positions are converted into document millimetres using the viewport transform, and object state remains document-relative. Transform updates do not reload the source bitmap. One history snapshot is recorded when a gesture completes.
- The PDF-page lag came from page-wide preview work being keyed to the full `PageModel`, so each object position update could invalidate the page raster. The fixed background is now cached independently from objects; each image/PDF object and its selection outline share one keyed Compose node and one transform model.
- Rotation snapping covers 0°, 90°, 180°, and 270° with a 4° entry threshold, 7° release threshold, and temporary page alignment guide. Existing explicit rotation actions remain available.
- Crop preview preserves source aspect ratio with fit behavior. Eight handles move or resize the crop; aspect locking is enabled by default, with `Enable Free Aspect Ratio` for independent dimensions. Crop math uses original-source pixel bounds and updates layout dimensions proportionally to the cropped aspect ratio while retaining original source data.
- Emulator and connected-device tests are not run. Physical-device interaction testing is delegated to the user.

Verification run: `.\gradlew.bat testDebugUnitTest` passed (14 tests, 0 failures); `.\gradlew.bat assembleDebug` passed. APK: `app/build/outputs/apk/debug/app-debug.apk`.

Milestone 3 page adjustments are non-destructive editor previews; they do not rewrite or export PDF content. `PdfRenderer` renders each original page, then the shared pixel engine converts the visible composition to grayscale and applies inversion/fade. Embedded PDF objects are not individually extracted or rewritten. Full project persistence is planned for Milestone 4.

## Milestone 3 verification

- JVM unit tests cover fade math, grayscale, inversion ordering, alpha, region bounds, and processing history.
- Current APK size and build results are recorded in the delivery summary.
- No emulator or connected-device tests are run. Physical-device testing remains the user's responsibility.
