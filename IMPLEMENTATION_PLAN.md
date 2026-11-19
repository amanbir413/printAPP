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
- `ImageAssetStore`: copies selected image bytes into app-private storage and decodes downsampled previews through a bounded bitmap LRU cache.
- `PageModel`: imported pages refer to a fixed source PDF page index; blank pages have no PDF background. Both can contain independent editor objects.
- `PdfRenderer`: opens the private cached source on `Dispatchers.IO` and rasterizes only the requested page for display. The source PDF stays unmodified.
- Compose workspace: dark editor shell, proportional A4 preview, pan/zoom, object transforms, crop/text dialogs, page controls, margin guide, and page strip.
- Storage: source PDF is copied to app cache. Imported image bytes stay under app-private files for the current install. Document models are currently held in memory and are not yet written to a project file.

## Milestones

### Milestone 1 — Foundation

- [x] Native Android / Compose project structure and dark workspace.
- [x] A4 proportional preview and margin guide toggle.
- [x] SAF PDF import with offline page rendering.
- [x] Page navigation and blank page insertion/deletion.
- [x] A4 preview zoom/pan and fit-to-page.
- [x] Build on Android SDK and verify the baseline APK.
- [ ] Landscape pages, custom margins, and PDF error fixtures.

### Milestone 2 — Layout editor

- [x] Photo Picker multi-image insertion and SAF image file import; source bytes copied into private storage.
- [x] Independent image objects with document-mm positions, move, pinch resize, rotation gesture/control, corner resize handle, and non-destructive crop rectangle editor.
- [x] Single and multi-selection; group move/resize/rotation, duplicate/delete, left alignment, and layer ordering.
- [x] Independent text boxes with edit, font size, alignment, colour, move, resize, duplicate, and delete.
- [x] Bounded metadata-only undo/redo history; a continuous gesture is committed as one history operation.
- [x] Unit coverage for object history, per-page storage, crop constraints, and A4 coordinate scale.
- [ ] Manual interaction verification on a physical Android device; physical-device testing is delegated to the user. Automated checks here are limited to Gradle builds and lightweight JVM unit tests.

### Milestone 3 — Processing

- [ ] Image-only versus full-page modes; deterministic brightness/darkness, contrast, grayscale, invert, sharpness, masks, manual protected regions, and safe operation scope.
- [ ] OCR/classification feasibility study. Never promise text protection for uncertain flattened scans.

### Milestone 4 — Export and persistence

- [ ] PDF export with explicit raster/vector preservation behaviour and output DPI choice.
- [ ] Versioned ZIP project manifest, atomic saves, autosave, recovery, and recent-project list.

### Milestone 5 — Printing

- [ ] Android Print Framework submission, odd/even subsets, long/short edge order, and a confirmation-gated manual reinsertion flow.
- [ ] Calibration procedure and printer-specific profiles; never infer physical completion from job submission.

## Limitations of this foundation

Milestone 2 editing state is session-only: app process death discards page/object arrangements. Imported image files are private app files and currently lack project-driven garbage collection. Crop edges are adjusted through sliders with a live crop outline, rather than direct draggable edge handles. Group alignment currently includes left alignment; distribution and other alignment presets are not implemented. PDF export and printing remain later milestones. On-device rendering uses Android's renderer and may reject password-protected or unsupported PDFs. The PDF import path also lacks a large-file quota and cache cleanup policy.

## Milestone 2 verification

- `.\gradlew.bat testDebugUnitTest`: passed; eight JVM tests cover undo/redo, per-page object storage, crop constraints, A4 coordinates, duplicate/delete/rotate/layer order, group alignment/scale, and text edits.
- `.\gradlew.bat assembleDebug`: passed.
- Emulator and connected-device tests are not run. Physical-device interaction testing is delegated to the user.
