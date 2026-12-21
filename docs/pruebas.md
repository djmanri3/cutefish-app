# Compilación y pruebas de Cutefish para Android

Se requieren Git, JDK 21, SDK 36, NDK 27.2.12479018 y CMake 3.22.1 del SDK.
Indica el SDK mediante ANDROID_HOME o sdk.dir en local.properties.
En esta máquina el sistema tenía solo el JRE. Se extrajo el JDK de Debian en
`.tools/usr/lib/jvm/java-21-openjdk-amd64`, excluido de Git.

```bash
export JAVA_HOME="${JAVA_HOME:-$PWD/.tools/usr/lib/jvm/java-21-openjdk-amd64}"
./gradlew assembleDebug
scripts/test-device.sh
```

El script instala el APK de depuración, abre la actividad, revisa los mensajes del proceso y verifica el socket privado y el servicio. Si hay varios dispositivos, define ANDROID_SERIAL. ADB se usa solo para desarrollo.

En Linux se necesitan CMake 3.22+, Ninja, compilador C++20, pkg-config y libpipewire-0.3-dev.

```bash
cmake -S cutefish-compositor -B build/backend -G Ninja -DBUILD_TESTING=ON
cmake --build build/backend
ctest --test-dir build/backend --output-on-failure
```

## Verificación del 19 de diciembre de 2026

* Mi 9T, ARM64, API 36. Arranque en frío, servicio en primer plano, minimizar y volver, detener y reiniciar desde la actividad. El socket privado desaparece al detener el servicio.
* El APK debug conecta dos clientes al daemon, negocia screen_info y pasa cinco descriptores mediante SCM_RIGHTS. Después prueba el adaptador C++ con el consumidor de Anland, un memfd de 640 × 480 y un eventfd de prueba. Comprueba los bytes transferidos, una generación inválida, el rechazo de un segundo envío simultáneo y PRESENTED tras la confirmación. Cada prueba termina antes de abrir el socket definitivo.
* La consola ADB no pudo enlazar el socket de prueba en /data/local/tmp. La prueba integrada usa filesDir con el UID de la app. No se modificó SELinux.
* Linux x86_64. Seis pruebas CTest superadas. El flujo de GitHub Actions queda pendiente de ejecución remota.
* El adaptador aún no está conectado a CompositorShell. El ensayo no mide FPS ni comprueba píxeles en pantalla. Faltan EGL, AHardwareBuffer, sincronización GPU real, entrada, audio, PRoot y el escritorio. Probar también Android 12, suspensión, rotación, DeX y periféricos.

## Audio — verificación del 19 de diciembre de 2026, 22:09

* Anfitrión (x86_64, PipeWire 1.4.2): `scripts/test-audio.py` superado. El motor
  `anland_audio` expone `anland-speaker` y `anland-mic` vía pipewire-pulse; el plugin
  ALSA `pipewire` escribe S16LE, el socketpair del productor recibe PCM L/R y el
  micrófono sintético se capturen dos ciclos seguidos (`PipeWire + Pulse S16LE L/R
  and synthetic mic OK 1/2`). El envoltorio `audio-bridge/cutefish-audio` lanza
  pipewire + wireplumber + pipewire-pulse en un directorio de tiempo de ejecución
  privado bajo `dbus-run-session`, con lock `flock` y limpieza por `trap`.
* Mi 9T (9c78bf2e, API 36): `scripts/test-device.sh` superado (arranque en frío,
  daemon, transporte SCM_RIGHTS, EGL Adreno 618, PRESENTED, PixelCopy, servicio en
  primer plano) y `scripts/test-device-audio.py` superado: el tono breve se reprodujo
  por el altavoz (`AAudio output S16LE 48000 Hz x2`, 9600 frames consumidos) sin
  excepción ni bloqueo de AAudio.
* Pendiente en hardware real: captura de micrófono en el dispositivo (el script de
  prueba nunca activa el control de mic de la UI por seguridad; requiere prueba
  manual), conmutación de dispositivo de salida y recuperación tras suspensión.

## Arranque real del compositor en Android ARM64

Con el sysroot y el compositor generados por `scripts/build-arm64.sh`, prepara
las bibliotecas antes de compilar el APK. La prueba reinicia la aplicación
instalada y conserva sus datos.

```bash
python3 scripts/stage-desktop.py
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
scripts/test-device-desktop.sh
```

El filtro de llamadas del proceso Android puede terminar glibc con SIGSYS
(código 159) al registrar la lista de mutex robustos con `set_robust_list`.
El empaquetado devuelve ENOSYS en esos puntos del cargador y libc solo en las
copias para el APK. Esto deja sin recuperación automática los mutex robustos
si muere su propietario. El sysroot Debian se mantiene intacto. Si cambia
glibc, revisa las secuencias ARM64 con `llvm-objdump -d` antes de actualizar
las firmas del script.

La prueba exige el socket Wayland, un fotograma presentado, cinco segundos
de estabilidad y el fin del arranque. El audio puede quedar degradado si
AAudio o PipeWire no están disponibles.

### Fondo y aplicaciones del escritorio

`stage-desktop.py` también extrae de la imagen ARM64 indicada por
`CUTEFISH_ARM_IMAGE` el fondo predeterminado, el tema de iconos, los archivos
.desktop y seis aplicaciones originales. Se requieren Docker, Clang y LLD.
El adaptador `android-paths.so` proporciona al toolkit las rutas privadas de
Android durante la ejecución con el cargador Debian. La configuración de
usuario se conserva en HOME.

El empaquetado requiere también el paquete Debian `fonts-inter` en la máquina
de compilación. Se incluyen Inter y su licencia en el APK. Para regenerar
únicamente el paquete tipográfico, ejecuta `python3 scripts/stage-fonts.py`
antes de compilar el APK.

En SM-X930, Fontconfig resolvió las consultas sans-serif y system-ui a Inter
Regular, la negrita a Inter Bold y monospace a Droid Sans Mono. La sesión de
Cutefish completó los 16 pasos de arranque.

### Aplicaciones instaladas en Debian

Las entradas visibles de `/usr/share/applications` se incorporan al menú de
Cutefish, con un comando que arranca cada aplicación dentro de PRoot. Los
cambios en los archivos `.desktop` se observan durante la sesión.

En SM-X930 se verificó la presencia de Chromium y su icono en el menú, además
de la creación y retirada de una entrada de prueba sin reiniciar. El binario
de Chromium de Debian terminó con SIGTRAP al intentar abrir una ventana
Wayland en este dispositivo.

#### Compatibilidad de aplicaciones Wayland en SM-X930

Se usó una instalación Debian de prueba separada del entorno del usuario.
APT descargó e instaló GTK 3 Demo, GTK 4 Demo, FeatherPad con Qt 6 Wayland y
xterm. Los procesos usaron el mismo lanzador PRoot y el socket Wayland del
escritorio. Para dar por abierta una ventana se comprobó que la aplicación
confirmó la configuración de su superficie y adjuntó un búfer al compositor.

| Aplicación | Resultado |
|---|---|
| GTK 3 Demo | Abrió y entregó un búfer por Wayland. |
| GTK 4 Demo | Abrió y entregó un búfer por Wayland. Mostró un aviso de D-Bus de sesión. |
| FeatherPad | Abrió y entregó un búfer por Qt 6 Wayland. |
| xterm | Requiere X11. El compositor se ejecuta sin Xwayland. |
| Chromium | Terminó con SIGTRAP después de intentar inicializar Wayland. |
| Firefox ESR | Mostró su ventana por Wayland. La pestaña de prueba no cargó y se mostró el informador de fallos de pestañas. |

`shm_open` fallaba con ENOENT porque Android carece de `/dev/shm`. El lanzador
expone un directorio privado de cada instalación Debian en esa ruta. La
prueba con `shm_open` y `mmap` pasó tras añadirlo. Chromium siguió cerrándose
con la memoria compartida disponible.

#### Diagnóstico del arranque de Chromium

En SM-X930, el trazado de PRoot muestra que Chromium intenta crear un proceso
con `CLONE_NEWUSER`, que PRoot retira de la llamada, y comprueba
`/proc/self/ns/user` justo antes de terminar con SIGTRAP. El kernel de la
tablet tiene `CONFIG_USER_NS` y `CONFIG_PID_NS` deshabilitados, y el espacio de
nombres de usuario tampoco existe desde Android. Chromium de Debian busca
además su ejecutable auxiliar `chrome-sandbox`. El paquete instalado carece de
ese archivo, y el aislamiento Linux alternativo también necesita poder crear
un espacio de nombres de PID. [Código de Chromium](https://chromium.googlesource.com/chromium/src/+/main/content/browser/zygote_host/zygote_host_impl_linux.cc)

#### Chromium desde el icono de Cutefish

Se observó Chromium funcionando en Termux + PRoot con `--no-sandbox`. En
Cutefish, el lanzador ahora selecciona Wayland para Chromium y aplica ese
modo cuando Android carece de los espacios de nombres de usuario o PID.

En SM-X930 la prueba con un perfil temporal confirmó una ventana Wayland,
la ejecución de JavaScript en una página local y la entrega de un búfer al
compositor. Con el APK actualizado, el icono inició Chromium en el entorno
Debian de Cutefish y se verificó la carga de una página pública. El aviso de
Chromium sobre la pérdida de su aislamiento interno permanece visible.

#### Aceleración gráfica de Cutefish y Chromium

En SM-X930, el APK corregido activó VirGL. La sonda de EGL renderizó un píxel
y el compositor identificó el dispositivo como Mali-G925-Immortalis a través
de ANGLE y Vulkan. Chromium indicó `ANGLE (Mesa, virgl … Mali-G925 …)` en
`WEBGL_debug_renderer_info`.

Se comparó una animación local de Canvas con 500 rectángulos translúcidos,
un área de contenido de 1248 × 615 y la misma versión de Chromium.

| Configuración | FPS | Mediana entre fotogramas | Percentil 95 |
|---|---:|---:|---:|
| Antes, compositor llvmpipe | 0,5 | 1940,1 ms | 2103,0 ms |
| Después, VirGL | 9,1 a 9,5 | 103,4 a 111,4 ms | 127,9 a 140,3 ms |

VirGL registró un framebuffer incompleto al iniciar un contexto de Chromium.
El navegador abrió otro contexto y terminó la prueba. No se midió la
aceleración de vídeo.

Para comprobar el resultado visual, arranca en frío sin tocar la pantalla.
Espera a que aparezcan el fondo y el dock después del primer fotograma.
Comprueba que se abren Archivos y Calculadora desde el dock y que el lanzador
muestra también el editor de texto y el monitor del sistema. El primer
fotograma por sí solo no garantiza que el fondo se haya decodificado.

## Pantalla de inicio, ajustes y teclado — 20 de diciembre de 2026

**Estado: compilado y verificado en ejecución en SM-X930 (Galaxy Tab S10
Ultra, Android 16, `gts11uwifi`), excepto lo listado como pendiente.**
`./gradlew assembleDebug` superado; los símbolos JNI nuevos
(`AnlandView_pointerRelative`, `AnlandView_button`, `AnlandView_text`) están
presentes en `libcutefish.so` del APK (`llvm-nm -D`). Pruebas del 20 de
diciembre (16:26–16:47) con el payload de escritorio instalado:

* **Panel al abrir**: `am force-stop` + `am start`; a los 3 s el dump de UI
  muestra el panel completo (ajustes, memoria interna, modos, campo de
  escritura) sobre el splash «Iniciando Cutefish…». El panel sigue visible
  cuando la sesión termina.
* **Sesión tras arranque limpio**: 16/16 pasos, «sesión lista: 16 pasos
  completados» (16:47). Sin crashes de la app ni del compositor.
* **Botón atrás**: con el teclado abierto, atrás lo cierra y deja el panel
  visible (`mInputShown=false`); con el teclado cerrado, atrás abre panel +
  teclado (`mInputShown=true`). La superficie no se destruye ni reconecta.
* **Texto al escritorio** (cadena completa verificada con efecto observable):
  en el campo del panel se escribió `echo CUTEFISH_OK>` + ruta absoluta y se
  pulsó Enter; el archivo apareció en HOME del escritorio con contenido
  `CUTEFISH_OK`. Ruta: campo → TextWatcher (sufijos incrementales) → JNI
  `text()` → `INPUT_TYPE_TEXT_INPUT` → compositor `commitText` → terminal con
  foco → `/bin/sh`. El campo admite multilínea: Enter inserta `\n` y también
  se envía (así se ejecutó el comando). «Borrar campo» resincroniza sin
  reenviar texto viejo.
* **Modo gráfico DRIVERS en SM-X930**: `virgl_test_server_android
  --angle-vulkan` aborta (SIGABRT en `libvirgl_server.so` durante la init
  epoxy/vulkan); la sonda lo detecta (`!server.isAlive`) y cae a
  `gpuEnabled=false` → `GALLIUM_DRIVER=llvmpipe` sin romper el arranque
  (16/16 igualmente). Es un fallo específico de este dispositivo.
* **Persistencia**: el modo gráfico (DRIVERS) sobrevive a force-stop
  (SharedPreferences `cutefish-settings`).
* Nota: con la pantalla bloqueada el paso 10 (primer fotograma) no puede
  completarse; probar siempre con la pantalla desbloqueada.

Pendiente de verificar en hardware real:

1. **Modo de control**: táctil directo y touchpad (deltas relativos, tap
   rápido = clic con botón 272, cursor sin saltos). No probado sistemáticamente
   en esta sesión. Pendiente también la verificación manual del arrastre por
   pulsación larga del modo touchpad (≥300 ms + movimiento = botón 272
   mantenido y arrastre de ventanas; `HOLD_DRAG_MS` en `AnlandView.kt`).
2. **Edición en medio del texto** y borrado parcial (resincronización del
   TextWatcher sin reenvío).
3. **Persistencia del modo de control** tras matar la app.
4. **Flujo «Conceder acceso»**: abrir la pantalla de All files access y el
   cambio de estado del panel. En el dispositivo de prueba el permiso ya
   estaba concedido.
5. **Gesto predictive back** (swipe): se verificó `keyevent BACK`
   (OnBackInvokedCallback), no el gesto.
6. **Mi 9T / Android 12**: botón atrás heredado y sonda VirGL sobre Adreno
   618 (`gpuEnabled=true` esperado si `gpu-probe` tiene éxito).
7. Teclado físico/BT (no afecta a esta ruta), portapapeles bidireccional,
   gestos de dos dedos, DeX/plegables.

## Teclado sobre el escritorio (20 de diciembre de 2026)

APK compilado con `assembleDebug --offline` e instalado en SM-X930 (Android 16).

- Con el escritorio visible, Atrás abrió el teclado Samsung y Android asignó la
  conexión de entrada directamente a `AnlandView`. Atrás lo cerró y volvió a abrir.
- En el terminal con foco, se escribió `echo okx`, se borró la última letra y se pulsó
  Intro. El terminal ejecutó `echo ok` y mostró `ok`.
- El botón «Ajustes» que aparece junto al teclado abrió el panel. El teclado se cerró y
  «Volver al escritorio» recuperó la vista de Cutefish sin un nuevo `Desktop PRESENTED`.
- La pulsación de Atrás se comprobó con ADB. El deslizamiento inyectado desde el
  borde no abrió el teclado. Queda pendiente la comprobación manual del gesto
  predictivo y la ruta de Android 12.

## Texto de los paneles bajo VirGL (20 de diciembre de 2026)

Problema: con `GALLIUM_DRIVER=virpipe`, los glifos Skia de los paneles de
Cutefish (ruta `EmbeddedGpu` → texture subida por VirGL) podían perderse.
Arreglo: `initAnland()` desactiva el renderizado GPU de los paneles
(`toolkit::setGpuRenderingAllowed(false)`) cuando el driver es `virpipe`; la
escena y los clientes siguen en VirGL.

Cadena de compilación y verificación en SM-X930 (serial R52Y9038ZRD):

1. `patches/cutefish-anland.patch` aplica limpio sobre la revisión del fork
   (`build/fork` regenerado con la marca de hash correcta).
2. `scripts/build-arm64.sh` compila `build/compositor-arm64/cutefish-compositor`
   (430/431, Release -O1, sysroot ARM64).
3. `python3 scripts/stage-desktop.py` estaciona 164 ELF (el compositor nuevo
   coincide por hash con `build/desktop/jniLibs/arm64-v8a/libdebian_cutefish_compositor.so`).
   Nota: la imagen Docker `cutefish-fork-builder:arm64-validation` ya no está
   disponible; `stage-shell.sh` ahora reutiliza el escritorio estacionado en
   ese caso en vez de abortar.
4. `./gradlew assembleDebug --offline` e `adb install -r` sin errores.
5. `scripts/test-device-desktop.sh`: arranque en frío 16/16, primer fotograma
   presentado y compositor estable. Logcat: `modo gráfico: drivers (VirGL);
   gpuEnabled=true` y `cutefish.render: GLES renderer: virgl (ANGLE (ARM,
   Vulkan 1.3.278 (Mali-G925-Immortalis MC1…)))`. Sin advertencias de Skia
   («Skia cannot draw…»/«GPU context was lost» ausentes).
6. Benchmark Chromium (`build/virgl-benchmark/run.py textfix-virgl virpipe
   --no-sandbox`): `CUTEFISH_BENCH fps=9.8 median=99.9 p95=136.8
   renderer=ANGLE (Mesa, virgl (ANGLE (ARM Vulkan 1.3.278 (Mali-G925…), OpenGL
   ES 3.1)` — misma gama que la medición previa (9,1–9,5 FPS). Sin
   `--no-sandbox` el Chromium directo de PRoot volvió a terminar en SIGTRAP
   (espacios de nombres), como ya se documentó.
7. Captura de la pantalla con el escritorio: `build/virgl-benchmark/text-fix-check.png`.

Pendiente: confirmación visual del texto de los paneles/dock por el usuario.

## Ajustes de Cutefish: iconos y tamaño del dock (21-12-2026)

- En SM-X930, APK de depuración actualizado: sesión 16/16 con bus D-Bus local.
- Ajustes muestra los símbolos del menú lateral y las ilustraciones de
  posición del dock que antes aparecían vacíos.
- El deslizador de tamaño cambió `Dock/IconSize` en
  `files/home/.config/cutefish/shell.conf` de 54 a 92; se restauró a 54.

## Modo oscuro y teclado ampliado (21-12-2026)

- `cutefish-services` quedó activo tras el primer fotograma. Ajustes y
  Archivos se mostraron oscuros; al pulsar «Light», Ajustes pasó a claro y
  `services.conf` cambió a `DarkMode=false`. Se restauró el modo oscuro.
- El servicio escribió `gtk-application-prefer-dark-theme=true` y
  `color-scheme='prefer-dark'` para las aplicaciones GTK/GSettings. Los SVG
  CSS se copian al Debian invitado y su lanzador comparte el bus de sesión.
- La barra de teclado se observó en la SM-X930 tanto con el teclado Samsung
  flotante como dividido. El botón Táctil/Touchpad alternó el modo y lo guardó
  en SharedPreferences; Ctrl se resaltó al activarse.

## Desplazamiento táctil (21-12-2026)

- En modo Táctil directo, un deslizamiento hacia arriba dentro de Apariencia
  desplazó el panel de Ajustes en la SM-X930. El toque en la categoría
  Apariencia siguió abriéndola.
- En modo Touchpad se envían eventos de rueda horizontal y vertical según el
  movimiento medio de dos dedos, sin mover el puntero ni generar un clic al
  levantarlos. La compilación e instalación del APK se completaron; este
  gesto de dos dedos requiere una comprobación manual en la pantalla física.
