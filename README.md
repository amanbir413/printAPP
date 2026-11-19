# TonerPrint

Native Android PDF workspace built with Kotlin and Jetpack Compose. The project currently implements the Milestone 1 foundation: an A4 page workspace, offline PDF import and rendering, page navigation, blank-page insertion/deletion, and printable-margin guides.

## Build

Requirements: JDK 17 or newer, Android SDK Platform 36, Android Build Tools 36.x, and Gradle (the checked-in wrapper is the supported entry point).

```powershell
./gradlew.bat assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Current scope

Imported PDF pages are rendered as fixed background pages. Rendering uses Android's `PdfRenderer` and runs off the UI thread. The app requests only the selected PDF through Android's Storage Access Framework; it has no network permission, account requirement, analytics, or cloud processing.

Image editing, document export, editable project persistence, and guided duplex printing have not been implemented yet. See [IMPLEMENTATION_PLAN.md](IMPLEMENTATION_PLAN.md) for the milestone checklist and architectural decisions.
