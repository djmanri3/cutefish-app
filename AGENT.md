# AGENT.md — Cutefish for Android

> Documento de contexto/estado del proyecto. **Leer siempre al inicio de cada sesión.**
> Última actualización: 2026-12-19 22:10 (fases 1–5 completadas y verificadas; fase 6 en curso).

## Punto de reanudación — 19 de diciembre de 2026 (22:10)

- Repo git inicializado con commit base `11b4b67` (93 archivos, ~800 KB; sin artefactos pesados).
- Fase 5 COMPLETADA y verificada:
  - Anfitrión: `scripts/test-audio.py` → ALSA pipewire PCM OK + PipeWire/Pulse S16LE L/R y mic
    sintético OK ×2 (wrapper `audio-bridge/cutefish-audio` lanza pipewire+wireplumber+pipewire-pulse
    en sesión privada bajo dbus-run-session).
  - Dispositivo (Mi 9T, 9c78bf2e): `scripts/test-device.sh` OK (daemon, transporte, EGL Adreno 618,
    PRESENTED, PixelCopy, foreground service) y `scripts/test-device-audio.py` OK
    (AAudio output S16LE 48000 Hz ×2, 9600 frames consumidos). Pendiente en hardware real: captura
    de micrófono en el dispositivo (el script nunca toca el control de mic por seguridad).
- Siguiente: fase 6, session manager de 16 pasos. Luego fase 7 (rootfs PRoot).

- Fase 4 implementada. [Compilación y pruebas](docs/fase-4.md) y [APK](docs/pruebas.md). El fork permanece intacto. Usar scripts/build-compositor.sh, que aplica patches/cutefish-anland.patch a babb5fa. El directorio build/fork se regenera, no editar como fuente permanente.
- El compositor real funciona con --backend anland --socket cutefish-0 --no-xwayland. Requiere ANLAND_SOCKET. Para el consumidor Android lineal usar ANLAND_SOFTWARE=1. No usar HeadlessBackend, DRM ni un render node en Android.
- Linux x86_64 sin Xwayland: 75 fotogramas con la Radeon RX 6600 XT por DMA-BUF y otros 75 con llvmpipe. Probados cambio de tamaño, reinicio del daemon, entrada táctil, puntero, teclado, texto y portapapeles entrante en GTK. CTest 6/6.
- Debian ARM64 compilado con Clang y sysroot de Docker. Paquete build/compositor-arm64/cutefish-anland-arm64.tar.zst para integrar en la rootfs. QEMU softpipe entregó 3 imágenes de 640 × 480 con barra, cursor y dock sobre fondo negro. La prueba ARM64 se ejecutó sin D-Bus por un bucle de getsockopt bajo QEMU.
- APK debug instalado en Mi 9T API 36. EGL Adreno 618 → memoria lineal → Anland → ANativeWindow. Confirmados PRESENTED y cuatro colores por PixelCopy. No se ha ejecutado el escritorio en el móvil. Eliminar el productor de diagnóstico de la sesión cuando se conecte el compositor Debian. Pendientes AHardwareBuffer directo, Turnip y sincronización GPU asíncrona.
- Entorno local: JAVA_HOME="$PWD/.tools/usr/lib/jvm/java-21-openjdk-amd64", NDK 27.2.12479018, CMake 3.22.1, Gradle 8.13, AGP 8.13.2, Kotlin 2.2.21. PipeWire dev 1.4.2, libseat-dev local en .tools/seat. Estos datos sustituyen al inventario de fase 1.
- Siguiente fase 5, puente de audio. No confundir las pruebas gráficas con una sesión completa. Faltan PRoot, rootfs y arranque integrado. No se ha ejecutado CI remota.

## Objetivo

App Android ("Cutefish for Android"): un único APK (Kotlin + NDK/C++, Gradle/CMake) que integra
Termux + Anland-Termux + Cutefish Desktop (Wayland nativo) con Debian Trixie ARM64 vía PRoot,
**sin root, sin configuración manual del usuario, sin ADB, sin VNC/X11**. Android 12+, arm64-v8a.

Flujo: bienvenida → instalación automática del entorno (barra de progreso real) → arranca Cutefish
Desktop automáticamente. Inicios posteriores van directo al escritorio.

## Requisitos inmutables (NO negociables)

- Un solo APK. Nada de Termux/Anland como apps separadas, ni comandos/scripts/config manuales.
- Backend `anland` **nuevo** dentro de cutefish-compositor (conectar al daemon, crear salidas,
  negociar buffers, presentar frames, sincronizar, eventos de entrada, resolución, recuperación
  de superficie). Prohibido: headless como solución final, Weston/KWin/Xorg/Termux:X11/VNC/RDP
  como intermediarios. Ejemplo objetivo: `cutefish-compositor --backend anland --socket cutefish-0 --no-xwayland`
  (verificar opciones existentes antes de asumir nombres).
- Aceleración: EGL/OpenGL ES, Vulkan, Mesa Turnip (Adreno), Zink, AHardwareBuffer; fallback
  software; objetivo 60 FPS; sin `/dev/dri` ni DRM/KMS directo desde Android.
- Audio: PipeWire/WirePlumber/pipewire-pulse/ALSA dentro de Debian; puente vía Unix sockets +
  AAudio/Oboe nativo; dispositivos conmutables, foco de audio, recuperación de suspensión, mic
  opcional; sin TCP expuesta.
- Session manager con orden de arranque de 16 pasos (ver más abajo). Sin systemd PID1, sin sleeps fijos.
- Rootfs Debian ARM64 preconfigurada; modalidades Full (offline) y Lite (descarga en primer inicio);
  tar.zst; descargas reanudables, verificación, extracción segura, separación sistema/HOME, update
  sin perder datos, factory reset con confirmación.
- UI de ajustes estilo Cutefish (redondeado, transparencias, blur) con persistencia sin recompilar.
- Diagnóstico con recuperación automática y pantalla amigable (reintentar/reparar/diagnóstico).
- Mantener compatibilidad con el original; no sustituir Cutefish; no abandonar Wayland nativo.
- Código real y funcional, sin funciones vacías, sin inventar APIs; compilar y corregir; documentar
  lo que requiera dispositivo físico; distinguir "compilado" vs "verificado en ejecución".

### Orden de arranque del session manager (16 pasos)

1. Verificar instalación → 2. daemon anland → 3. audio bridge → 4. PRoot Debian →
5. XDG_RUNTIME_DIR → 6. D-Bus → 7. PipeWire → 8. cutefish-compositor `--backend anland` →
9. Componentes Cutefish → 10. Confirmar **primer fotograma real** (no solo existencia del socket) →
resto de pasos de estabilización/servicios.
Env vars: `XDG_SESSION_TYPE=wayland`, `XDG_CURRENT_DESKTOP=Cutefish`, `XDG_SESSION_DESKTOP=cutefish`,
`WAYLAND_DISPLAY=cutefish-0`, `QT_QPA_PLATFORM=wayland`, `GDK_BACKEND=wayland`, `LANG=C.UTF-8`.

### Android

Pantalla inmersiva, teclado virtual, BT/USB, clic derecho con pulsación larga, dos dedos scroll,
gestos, portapapeles bidireccional, SAF, pantallas externas, DeX, plegables, redimensionamiento
dinámico, sesión al minimizar, foreground service, cierre limpio.

## Estructura del proyecto final

```
app/  core/  termux/  anland/  cutefish-compositor/  audio-bridge/
session-manager/  rootfs/  scripts/  patches/  docs/  .github/workflows/
```
Workflows CI: componentes nativos ARM64, compositor con backend anland, .deb, rootfs, APK Lite/Full,
tests, artefactos, releases por tag, caché, builds reproducibles, sin credenciales en repo.

---

## Estado de las fases

| # | Fase | Estado |
|---|------|--------|
| 1 | Análisis de referencias y diseño | ✅ COMPLETADA |
| 2 | Esqueleto del proyecto (Gradle/CMake, git, NDK) | ✅ COMPLETADA |
| 3 | Integración del daemon anland en la app Android | ✅ COMPLETADA |
| 4 | Backend `anland` para cutefish-compositor (patch al fork) | ✅ Implementado y probado en Linux y QEMU |
| 5 | Audio bridge (PipeWire ↔ AAudio/Oboe) | ✅ COMPLETADA (host + Mi 9T; mic en dispositivo pendiente de prueba manual) |
| 6 | Session manager (arranque de 16 pasos) | 🔄 EN CURSO |
| 7 | Rootfs Debian Trixie ARM64 (Full/Lite, tar.zst) | ⬜ Pendiente |
| 8 | UI Android (bienvenida, instalación, ajustes estilo Cutefish) | ⬜ Pendiente |
| 9 | Integración Android (input, gestos, teclado, DeX, SAF, portapapeles) | ⬜ Pendiente |
| 10 | Diagnóstico, recuperación, CI/CD, releases, pruebas en dispositivo | ⬜ Pendiente |

---

## Fase 1 — Hallazgos completados ✅

### Referencias clonadas en `.refs/` (NO commitear; añadir a .gitignore)

- `termux-app` (GPLv3), `termux-packages`, `proot-distro` (GPL-3)
- `anland` = upstream `SuperTurtleDev/anland` rama `legacy` (GPL-3)
- `anland-termux` = `lfdevs/anland-termux` (GPL-3)
- `cutefish-compositor` (upstream) y `cutefish-compositor-fork` = `djmanri3/cutefish-compositor`
  (BSD-3-Clause, "Copyright 2026 Reion Wong"), clonado completo (todas las ramas).
  HEAD main `babb5fa`; rama `codex/crystal-glass-selkies` (54 files, +162/−1633 vs main).

### Protocolo Anland (`.refs/anland/common/protocol.h`)

- Daemon en Unix socket; canales ctrl/data; MAX_BUFS 8; dmabufs por SCM_RIGHTS.
- `INPUT_TYPE_*`: touch/key/pointer/tablet/clipboard/text_input/display_refresh/display_event/resource.
- `OUTPUT_TYPE_*`: CLIPBOARD / RESOURCES_REQUEST / SET_CONSUMER_VAR / SCHEDULING.
- Audio: socketpair dedicado (`get_audio_fd`), `AUDIO_MSG_FORMAT`/PCM/SHM, formato S16LE, roles
  playback/capture. **La ruta de audio ya existe en el protocolo → base del audio-bridge.**

### API producer (`libdisplay_producer/display_producer.h`) — API clásica

`connect_to_deamon[_deferred]`, `display_ctx_from_fds`, `get_screen_info`, `set_render_fence`,
`trigger_refresh`, `poll_buffer_ready`, `poll_input_event(_extend_data/_extend_fds)`,
`queue_output_event_with_length`, `queue_clipboard`, `set_fallback_callback`, `is_fallback`,
`is_daemon_alive`, `force_fallback`, `try_exit_fallback`, `get_data_fd`, `get_audio_fd`,
`get_buffer_ready_fd`, `get_buf_count`, `get_selected_idx(_raw)`, `get_dmabuf_fd(_at)`,
`get_dmabuf_info(_at)`.
- La lib sólo depende de **libpipewire-0.3 + threads**; incluye `anland_audio.c/.h` (referencia audio).
- `connect_to_deamon()` hace solo el handshake y deja el contexto en fallback → el backend debe
  correr loop de reconexión con `try_exit_fallback()` y callbacks de fallback.

### API moderna `anland_de_backend` (la que usa KWin — usar esta)

`anland_de_backend.h`: `create`/`create_from_fds(fds, screen_info, name)`, `destroy`,
`add_window`/`add_window_desc`/`remove_window`/`update_window`, `commit(states)`, `present`,
`dispatch(events)` / `pump(timeout)`, `reconnect`/`reopen`/`drop_session`,
`scene()`/`device()`/`present_object()`, `buffer_fd(index)`, `get_target`/`get_writable_target`,
`anland_de_target { generation, index, count, width, height, format, modifier }`.
- Eventos de escena clave: `ANLAND_SCENE_EVENT_RENDER_TARGET_READY` (señal de *render target*,
  nunca de completación; ignorar targets de otra `generation`), `BUFFER_RELEASED` (permite reutilizar
  el framebuffer, no destruirlo). Los release-fence fds los posee el llamante.
- KWin renderiza **surfaceless** (`EGL_PLATFORM_SURFACELESS_MESA` 0x31DD) e importa los dmabufs del
  daemon; necesita un render node DRM (`/dev/dri/renderD128`, en kgsl/turnip es el nodo msm) solo
  para syncobj/dmabuf feedback.
- Flujo de frame (referencia `producers/kde/anland_backend/src/backends/anland/anland_backend.cpp`):
  `get_writable_target` → renderizar (importar dmabuf del consumidor como textura/FBO) →
  `commit` (damage completo) → `present` con fence → en fallo y dispositivo desconectado, retry.
- Env de arranque (referencia `anland-termux/scripts/startplasma-anland.sh`): `EGL_PLATFORM=surfaceless`,
  `MESA_LOADER_DRIVER_OVERRIDE=kgsl`, `TURNIP_KMD=kgsl`, `FD_FORCE_KGSL=1`; unsetear
  `ANLAND_NO_DRM_DEVICE`, `EGL_PLATFORM` conflictivo, etc.

### Daemon (`daemon/daemon.c`, `libdisplay_daemon/display_daemon.h`)

- Standalone = 32 líneas: `daemon_create(&ctx, sock_path)` → señales → `daemon_run` → `daemon_destroy`.
- Socket por defecto en anland-termux: `$TMPDIR/anland/display_daemon.sock`.
- **Decisión**: el daemon se integrará como hilo nativo dentro de la propia app Android (enlazar
  `libdisplay_daemon`), NO con sharedUserId con Termux ni modo "compatible"/Binder bridge.

### Fork cutefish-compositor (arquitectura mapeada)

- Opciones actuales en `src/core/compositor_options.cpp`: ya tiene `--socket`, `--no-xwayland`,
  `--no-drm`, `--headless-outputs`, `--scale`, `--ready-fd`, `--shell-control-socket`.
  **NO tiene `--backend`** → hay que añadirlo (valores p.ej. `auto|drm|headless|anland`).
- `src/core/compositor_shell.cpp/.h`: selección de backend en `initHeadless()` (~1111) y
  `initDrm()` (~1145). `m_backend` es `std::unique_ptr<backend::DrmBackend>` — **no existe clase
  base Backend común**. `m_headless` es `std::unique_ptr<backend::HeadlessBackend>`.
- `HeadlessBackend`: `outputSize()` estático (1920×1080), `createOutputs()`, señal `aboutToPresent`,
  `startClock()`. Se usa cuando `options.remote` (env `CUTEFISH_WEBTOP=1`) o `--no-drm`.
- `DrmBackend`: `open`, `createOutputs`, `initRenderer`, `refreshDevices`, `allOutputs`, `fd`,
  `renderer()`, `primaryOutput()`, `expectAnimation()`, `outputsInvalidated`,
  `hasMonotonicPresentationClock()`, `topologyEpoch`, `reprobe`, `tryNextConfigurationResources`,
  `invalidateOutputsLater`.
- **Acoplamiento profundo**: `src/display/display_runtime.{h,cpp}` recibe `backend::DrmBackend*`
  y usa EDID, portPath, reprobe, topology epoch, `renderOffscreen`, etc. Refactorizar a interfaz
  común sería muy invasivo.
- **Piezas clave ya existentes en el fork** (rama webtop/selkies):
  - `EglRenderer::createSurfaceless()` (`src/render/egl_renderer.cpp:62`) — renderer EGL sin GBM.
  - `EglRenderer::create(gbm_device*, format)` — ruta DRM normal.
  - `Renderer::captureToDmaBuf(context, size, DmaBufAttributes, paint)` — renderiza la escena a un
    dmabuf concreto. **Es el gancho exacto para presentar al consumidor anland.**
  - `EglRenderTarget::createPbuffer(...)`, `importDmaBuf(attributes)`, `releaseTarget`.
- **Referencia de inyección de entrada** (sin libinput/DRM): `src/core/remote_desktop.cpp` —
  inyecta en `InputManager`: `onPointerMotionLogical(time, {x,y})`, `onPointerButton(time, btn,
  pressed)`, `seat()->setRemoteKeymap(xkb)`, scroll acumulado. Patrón a seguir para el backend anland.
- El fork tiene efecto **Crystal Glass** en `crystal-glass/` (settings.h/.cpp, schema.h,
  `org.cutefish.CrystalGlass.xml`) — fuente para los ajustes solicitados.
- Build: CMake ≥3.22, C++20, requiere `find_package(CutefishToolkit REQUIRED)` y PipeWire;
  empaquetado Debian con `tools/build-packages.sh` (dpkg-buildpackage).

### Entorno de desarrollo verificado

- Java 21, CMake, Ninja, clang, git, curl, zstd. SDK Android en `~/Android/Sdk`
  (platforms android-34/35/36/37.0; build-tools 34/35/36; cmdline-tools; platform-tools).
- **Falta el NDK** → instalar con sdkmanager (pendiente, Fase 2).
- El anfitrión ya tiene CutefishOS instalado: `cutefish-compositor 1.0-1+crystalglass.23`,
  `cutefish-toolkit`, wayland-server 1.23.1, egl 1.5, gbm, glesv2, xkbcommon 1.7, libdrm 2.4.124.
  **Faltan** dev de libseat y pipewire-0.3 (pkg-config) → compilación completa del compositor se
  hará en CI/Docker; local solo verificación de sintaxis. No hay sudo sin contraseña.

### Decisiones de diseño tomadas

1. **App final**: sin sharedUserId con Termux; daemon anland como hilo nativo en la propia app.
2. **Backend anland del compositor**: usar la API moderna `anland_de_backend` (igual que KWin),
   **no** la API clásica `display_producer` (legacy).
3. **Integración en CompositorShell**: añadir `initAnland()` como **tercera ruta de init paralela**
   a `initHeadless()`/`initDrm()` (estilo `m_remote`), dejando `m_backend == nullptr`, para evitar
   el refactor profundo de `DisplayRuntime`/`DrmBackend`. `m_backendMode` (Drm|Headless|Anland).
4. **Renderizado**: `EglRenderer::createSurfaceless()` + `captureToDmaBuf()` por buffer del
   consumidor; import de dmabufs del daemon vía `importDmaBuf`; render node `/dev/dri/renderD128`
   (msm) dentro de PRoot para syncobj/fences.
5. **Entrada**: mapear eventos del daemon (`poll_input_event` / scene events) a `InputManager`
   siguiendo el patrón de `RemoteDesktop` (onPointerMotionLogical, onPointerButton, keymap XKB).
6. **Resolución**: dinámica desde `screen_info`/target del daemon (no estático como Headless);
   recuperación de superficie vía `anland_de_backend_reconnect/reopen/drop_session`.
7. **Audio**: reutilizar el socketpair de audio del protocolo anland (S16LE, negociación
   `AUDIO_MSG_FORMAT`) puentado a AAudio/Oboe en el lado Android.

---

## Pendientes (próximos pasos concretos)

### Fase 2 — Esqueleto del proyecto
- [x] Crear estructura: `app/ core/ termux/ anland/ cutefish-compositor/ audio-bridge/
      session-manager/ rootfs/ scripts/ patches/ docs/ .github/workflows/`
- [x] `git init` + `.gitignore` (incluir `.refs/`, `build/`, `.gradle/`, `local.properties`)
- [x] `settings.gradle` / `build.gradle` (AGP compatible, Kotlin, NDK/CMake), gradle wrapper
- [x] Instalar NDK: `~/Android/Sdk/cmdline-tools/*/bin/sdkmanager "ndk;<versión>"`
- [x] Esqueleto mínimo compilable (Activity + build nativo CMake con daemon real arm64) para validar toolchain

### Fase 3 — Daemon anland en la app
- [x] Portar/enlazar `libdisplay_daemon` (CMake externo o fuentes en `anland/`), hilo nativo
- [x] Ciclo de vida: arranque, socket, Señales (SIGPIPE ign), parada limpia, foreground service

### Fase 4 — Backend anland en cutefish-compositor (patch al fork)
- [x] Añadir `--backend` en `compositor_options.cpp` (+ `--socket`/`--no-xwayland` ya existen)
- [x] Adaptador independiente `src/backend/anland/anland_backend.{h,cpp}`: conexión al daemon, ventana fullscreen
      (`add_window_desc`), commit/present, dispatch/pump, RENDER_TARGET_READY, reconexión implementada
- [x] Verificar reconexión con cambio de consumidor, EGL y dimensiones reales
- [x] `initAnland()` en CompositorShell + ramas en el shell donde se usa `m_backend`/headless
- [x] Entrada Anland → InputManager, InputMethodManager y selección del asiento Wayland
- [x] Portar libdisplay_producer (submódulo o fuentes en `cutefish-compositor/` + `patches/`)
- [x] Verificar compilación nativa y cruzada ARM64 con sysroot Docker, CutefishToolkit, PipeWire y libseat-dev

### Fase 5 — Audio bridge
- [x] Lado Debian: PipeWire/WirePlumber/pipewire-pulse; sockets Unix
      (`audio-bridge/cutefish-audio`, runtime dir privado, lock con flock, limpieza con trap)
- [x] Lado Android: AAudio (playback/capture), negociación S16LE (`AUDIO_MSG_FORMAT`),
      conmutación de dispositivos (route), foco de audio, recuperación de suspensión,
      mic opcional (`app/src/main/cpp/audio.{h,cpp}`)
- [x] Verificado en anfitrión (test-audio.py) y en Mi 9T (test-device-audio.py);
      captura de mic en dispositivo = prueba manual pendiente

### Fase 6 — Session manager
- [ ] Máquina de estados de 16 pasos con verificación real de primer fotograma; reintentos;
      sin sleeps fijos; logging interno

### Fase 7 — Rootfs Debian Trixie ARM64
- [ ] Full/Lite, tar.zst, descargas reanudables + verificación (sha256), extracción segura,
      sistema/HOME separados, update sin pérdida, factory reset con confirmación

### Fase 8 — UI Android
- [ ] Bienvenida con logo, instalación con progreso real, ajustes estilo Cutefish
      (resolución, escala, FPS, aceleración, renderizador, volumen, latencia, modo táctil/ratón,
      autoinicio, keep-background, transparencia, blur, Crystal Glass), persistencia

### Fase 9 — Integración Android
- [ ] Inmersión, teclado virtual, gestos (clic derecho = pulsación larga, 2 dedos scroll),
      portapapeles bidireccional, SAF, pantallas externas/DeX/plegables, resize dinámico,
      sesión al minimizar, cierre limpio

### Fase 10 — Diagnóstico/CI/Pruebas
- [ ] Detección de fallos (pantalla negra, socket inexistente, EGL/buffers/D-Bus/PipeWire,
      PRoot, pérdida de superficie) + recuperación automática + pantalla amigable
- [ ] Workflows CI (.github/workflows): nativos ARM64, compositor+backend anland, .deb,
      rootfs, APK Lite/Full, tests, releases por tag, reproducibles, sin credenciales
- [ ] Plan de pruebas en dispositivo físico (documentar qué requiera hardware real)

---

## Archivos de referencia clave

| Tema | Ruta (en `.refs/`) |
|------|--------------------|
| Protocolo Anland | `anland/common/protocol.h` |
| API producer clásica | `anland/libdisplay_producer/display_producer.h` |
| API moderna DE | `anland/libdisplay_producer/anland_de_backend.h`, `anland_present.h`, `anland_device.h`, `anland_scene.h` |
| Audio producer | `anland/libdisplay_producer/anland_audio.{h,c}` |
| Daemon | `anland/daemon/daemon.c`, `anland/libdisplay_daemon/display_daemon.h` |
| Backend KWin referencia | `anland/producers/kde/anland_backend/src/backends/anland/` (anland_backend.cpp 1674 L, anland_egl_backend.cpp 704 L) |
| Backend niri referencia (Rust) | `anland/producers/niri/anland_backend/` |
| Integración Termux | `anland-termux/termux/anland/`, `anland-termux/scripts/startweston-anland.sh`, `startplasma-anland.sh` |
| Fork compositor | `cutefish-compositor-fork/src/core/compositor_shell.{h,cpp}`, `src/core/compositor_options.cpp` |
| Backends del fork | `cutefish-compositor-fork/src/backend/{drm,headless,input}/` |
| Render del fork | `cutefish-compositor-fork/src/render/egl_renderer.{h,cpp}` (createSurfaceless, captureToDmaBuf), `egl_dmabuf_importer.h`, `egl_render_target.h` |
| Inyección de entrada referencia | `cutefish-compositor-fork/src/core/remote_desktop.cpp` |
| Crystal Glass | `cutefish-compositor-fork/crystal-glass/` |
| Termux/PRoot | `termux-app/`, `termux-packages/`, `proot-distro/` |

## Notas operativas

- Los clones de referencia viven en `.refs/` y **no** deben commitearse.
- Mantener este archivo (y/o PROGRESS.md) actualizado tras cada hito: completadas, pendientes,
  decisiones, errores encontrados.
- Distinguir siempre en los reportes: *compilado* vs *verificado en ejecución*; marcar explícitamente
  lo que requiera dispositivo físico (GPU Adreno, audio, DeX, teclado BT, etc.).
- Avanzar automáticamente entre fases sin pedir confirmación, salvo decisiones de arquitectura
  nuevas que contradigan algo de este documento.
