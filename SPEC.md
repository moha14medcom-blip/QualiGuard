# QualiGuard App Specification

## Core app
Native Android carton inspection application in Kotlin. `MainActivity` retains CameraX three-angle capture, Roboflow/Gemini parallel vision analysis, API key entry, guide overlay, annotated images, and PASS/REJECT result rendering. Android configuration is minSdk 24 / targetSdk 34, Java 17 and AGP 8.2.2.

## Phase 2 integrations
- `QualiGuardApplication` attaches `Phase2Integration` to MainActivity without replacing the inspection pipeline.
- `BootReceiver` starts MainActivity at boot. MainActivity is configured to show while locked and wake the screen.
- `KioskController` applies lock task only when the package is provisioned as Device Owner. Notification and system-information shade features remain enabled; exit PIN currently defaults to 1234.
- USB OTG serial uses `Stm32Bridge` at 115200 baud. `START` and `START:<weight>` initiate inspection; final PASS/REJECT sends the matching `SERVO_PASS` / `SERVO_REJECT` line.
- Dynamic UI controls offer 2s, 9s, 12s presets, manual seconds, and PIN-protected kiosk exit. Presets populate all three existing shot delays.
- STM32 trigger enables camera torch; final result disables it. `DashboardReporter` asynchronously POSTs timestamp, verdict, reason/details, weight and speed to the configured endpoint saved as `dashboard_endpoint` in `qg_prefs`.
- `factory_dashboard.html` is Arabic-first, polls a configurable Firebase-compatible REST URL, displays KPIs and Chart.js defect charts, and suggests maintenance checks for recurring causes.

## Build
Run `./gradlew assembleDebug` (or `gradle assembleDebug` in CI). USB-serial dependency is resolved through JitPack. USB permission must be granted by the operator. Device Owner provisioning is an administrative setup step; the default PIN is a convenience value and should be customized before production deployment.
  
