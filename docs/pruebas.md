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
