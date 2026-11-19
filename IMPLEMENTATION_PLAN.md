# TonerPrint implementation plan

## Environment and dependency decision

The starting workspace contained no project files. The development host has no Java, Gradle, or Android SDK installation available on PATH or in the standard Android Studio / SDK directories, so an APK build cannot currently be run here.

The app targets Android API 36 (Android 16) with minSdk 26, Kotlin, Compose, and Material 3. Gradle dependency versions are centralized in `gradle/libs.versions.toml`. `PdfRenderer` is the Milestone 1 PDF renderer: it is an Android platform API (API 21+), works offline, and carries no added library license or binary-size burden. It preserves the imported source by copying it into app-private cache and renders one page at a time. Rendering is a preview path; it does not rewrite or split PDF content.

`PdfBox-Android` is a potential later export/extraction dependency. Its upstream project is an Apache-2.0 Android port of Apache PDFBox, but the available release coordinates (2.0.27.0) should be evaluated against required export APIs and transitive dependencies before adding it. PDFBox is not needed for Milestone 1, so it is intentionally not included at this stage. Native `PdfDocument` is another export option for generated pages, but would rasterize imported backgrounds and must not be described as preserving vector content.

Primary references checked on 2026-11-19:

- [Android PdfRenderer API](https://developer.android.com/reference/android/graphics/pdf/PdfRenderer)
- [Jetpack Compose BOM](https://developer.android.com/develop/ui/compose/bom)
- [PDFBox Android port and license](https://github.com/TomRoush/PdfBox-Android)
- [Android SDK Manager](https://developer.android.com/tools/sdkmanager)

## Architecture

- `MainActivity`: Android entry point and SAF import launcher.
- `PageModel`: minimal page ordering model; imported pages refer to a source PDF page index, while blank pages have no background.
- `PdfRenderer`: opens the private cached source on `Dispatchers.IO` and rasterizes only the requested page for display. The source PDF stays unmodified.
- Compose workspace: dark editor shell, proportional A4 preview, page controls, margin guide, and page strip.
- Storage: source PDF is copied to app cache for the current editing session. Persistent project files and recovery are future milestone work.

## Milestones

### Milestone 1 — Foundation

- [x] Native Android / Compose project structure and dark workspace.
- [x] A4 proportional preview and margin guide toggle.
- [x] SAF PDF import with offline page rendering.
- [x] Page navigation and blank page insertion/deletion.
- [ ] Thumbnail raster previews, zoom/pan, landscape pages, custom margins, and PDF error fixtures.
- [ ] Build on Android SDK and verify on emulator/device.

### Milestone 2 — Layout editor

- [ ] Photo Picker and SAF image insertion; independent image objects, transforms, crop, layers, text, selection, and history.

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

The current source is a usable foundation rather than the complete product. It has no editing, export, persistence, or print implementation yet. On-device rendering uses Android's renderer and may reject password-protected or unsupported PDFs. The initial import implementation copies the document into cache and does not yet include a large-file quota or cleanup policy.
