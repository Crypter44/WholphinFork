# Performance auf dem TCL 65C7K

Gerät: TCL 65C7K, Google TV 14, MediaTek MT5896 (4× Cortex-A73, nur `armeabi-v7a`), 2,4 GB RAM, UI 1920×1080.
Gemessen am 26.10.2026 auf der Startseite (Branch `perf/tv`).

## Messmethode

```sh
am force-stop <pkg>
am start -W -n <pkg>/com.github.damontecres.wholphin.MainActivity   # Kaltstart (TotalTime)
# 12 s warten, bis die Startseite geladen ist
dumpsys gfxinfo <pkg> reset
# 15× DPAD_RIGHT, 1× DPAD_DOWN, 15× DPAD_LEFT (input keyevent, 0,25 s Pause)
dumpsys gfxinfo <pkg>               # Perzentile, Slow UI thread, Slow issue draw commands
dumpsys gfxinfo <pkg> framestats    # Aufteilung UI-Thread / RenderThread / GPU
dumpsys meminfo <pkg>               # TOTAL PSS
```

Die 15× LEFT öffnen am Zeilenanfang auch den Navigation-Drawer, das gehört also mit zur Messung.

## Vorher / Nachher

| | Fork-Debug 1.0.8-20 (vorher) | Offizielles Release 1.0.9 | Fork-Release ohne Optimierung | **Fork-Release `perf/tv`** |
|---|---|---|---|---|
| ART-Status | `run-from-apk` (debuggable) | `speed-profile` | `speed-profile` | `speed-profile` |
| Kaltstart (`TotalTime`) | 5,9–6,2 s | 0,5–0,6 s | 0,41–0,54 s | **0,39–0,41 s** |
| Frames gerendert | 76 | 98 | 106–123 | **237–240** |
| Janky frames | 93 % | 88 % | 88 % | **4 %** |
| p50 | 113–129 ms | 85 ms | 85–89 ms | **13–21 ms** |
| p90 | 250 ms | 125 ms | 121–125 ms | **28–34 ms** |
| p95 | 400–950 ms | 129 ms | 125–129 ms | **34 ms** |
| p99 | 1200 ms | 150 ms | 133–150 ms | **42–53 ms** |
| Slow UI thread | 70 | 54–67 | 56–75 | **8–9** |
| Slow issue draw commands | 71 | 86–91 | 93–106 | **9** |
| GPU pro Frame (framestats, p50) | – | 47 ms | 49–51 ms | **8–16 ms** |
| Schlechtester Frame bei DOWN (Zeilenwechsel) | – | – | 287 ms | **55–69 ms** (erster), danach ~22–28 ms |
| TOTAL PSS | 251 MB | 152 MB | 187 MB | **101 MB** |

Ziel (p50 < 33 ms, p90 < 50 ms) erreicht.

## Befunde

1. **Debug-Build**: `debuggable` bedeutet, dass ART den Code nicht AOT-kompiliert (`run-from-apk`, Interpreter/JIT). Daher kamen der Kaltstart von 6 s und das zähe Scrollen.
2. **GPU-gebunden**: Im Release brauchte der UI-Thread nur ~2 ms pro Frame, die GPU dagegen ~50 ms. Der Grund war der Backdrop:
   - 4 vollflächige **Radial-Gradients** (dynamische Farben), die jeden Frame neu über 2 Mio. Pixel gerechnet wurden. Das allein kostete ~30 ms GPU.
   - Das **Backdrop-Bild** lag in einem Offscreen-Layer mit 2× `DstIn`-Masken und einem `Multiply`-Scrim. Beim Crossfade (800 ms nach jedem Fokuswechsel) wurde all das jeden Frame neu gerendert.
   - Experimente per System-Property-Schalter: Ohne Gradients sank p50 von 89 auf 34 ms, ganz ohne Backdrop auf 19 ms.
3. **Unnötige Hintergrundarbeit**: Jeder Fokuswechsel startete einen Download des Backdrops in voller Auflösung, das Dekodieren als ARGB-Bitmap und eine Palette-Analyse. Nichts davon wurde abgebrochen, wenn der Fokus weiterwanderte.
4. **Profilabdeckung**: Die mitgelieferten Baseline-Profile der Bibliotheken decken nur deren Startpfade ab. Beim Zeilenwechsel (DOWN) lief Compose deshalb im Interpreter/JIT (simpleperf: 47 % „Jit thread pool“). Das ergab einen Frame von 287 ms. Mit `-m speed` waren es nur ~25 ms.

## Änderungen

| Commit | Änderung |
|---|---|
| Build | Release-Variante (R8 Minify + Resource-Shrinking war schon aktiv) mit `applicationIdSuffix = ".debug"`, signiert mit `~/.android/debug.keystore`. Sie ersetzt die bisherige Debug-App, deshalb muss der Launcher nicht angepasst werden. |
| Backdrop-Service | Farbextraktion bricht nach der 500-ms-Verzögerung ab, wenn der Fokus schon weiter ist. Für Palette wird das Bild nur mit 256 px dekodiert. |
| Backdrop-Rendering | Die Gradients werden in 1/8 Auflösung in einen gecachten Layer gerendert und von der GPU hochskaliert. Das sieht identisch aus, weil die Verläufe sehr weich sind. Kanten-Fades und Top-Scrim werden per Coil-Transformation (`BackdropMaskTransformation`) **einmal beim Laden** in die Bitmap eingebacken, der Offscreen-Layer entfällt. Das Abdunkeln bei offenem Drawer übernimmt ein `SrcAtop`-Farbfilter. |
| Baseline-Profil | `app/src/main/baseline-prof.txt` mit Wildcards für App-Code, Compose, TV-Material, Navigation3, Lifecycle, Coil, Coroutines, Kotlin, OkHttp/Okio und das Jellyfin-SDK. Damit kompiliert `speed-profile` den ganzen UI-Stack vorab, und das übersteht auch den Hintergrund-Dexopt des Systems. |
| Profiling | `<profileable android:shell="true"/>` im Manifest und `-dontobfuscate` in R8 (Shrinking und Optimierung bleiben aktiv), damit simpleperf und Stacktraces lesbar sind. |

## Bauen und installieren

Gradle braucht mehr Heap als die 2 GB aus `gradle.properties`, sonst stürzt der Kotlin-Compiler mit OOM ab. Außerdem müssen die Upstream-Tags vorhanden sein, weil daraus `versionCode` und `versionName` berechnet werden (`git fetch upstream --tags`).

```sh
export JAVA_HOME="$HOME/Applications/Android Studio.app/Contents/jbr/Contents/Home"
./gradlew -Dorg.gradle.jvmargs="-Xmx6g -XX:MaxMetaspaceSize=1g" -Pkotlin.daemon.jvmargs="-Xmx4g" assembleDefaultRelease
adb install -r app/build/outputs/apk/default/release/Wholphin-default-release-*-armeabi-v7a.apk
# App einmal starten, damit profileinstaller das Profil schreibt, dann:
adb shell am broadcast -a androidx.profileinstaller.action.INSTALL_PROFILE \
  com.github.damontecres.wholphin.debug/androidx.profileinstaller.ProfileInstallReceiver
adb shell cmd package compile -m speed-profile -f com.github.damontecres.wholphin.debug
```

Updates mit `adb install -r` behalten die Daten. Die ursprüngliche Debug-App war mit einem anderen Schlüssel signiert. Deshalb wurden ihre Daten (Login, Einstellungen, Home-Layout) per `run-as` gesichert, in einen Debug-Build mit dem neuen Schlüssel zurückgespielt und dann in place auf das Release aktualisiert. Die Sicherung liegt unter `/Users/js/Documents/TV/backup/wholphin-debug-data-2026-10-26.tar`.
