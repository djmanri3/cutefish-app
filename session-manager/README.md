# Session manager — contrato de los 16 pasos

El arranque de una sesión de Cutefish lo ejecuta `SessionManager`
(`app/src/main/java/org/cutefish/android/SessionManager.kt`), una máquina de
estados que corre los 16 pasos de `SessionSteps.kt` en orden estricto sobre un
único hilo worker. La política es: **verificación real o el paso no pasa**; no
hay esperas fijas entre pasos, solo esperas con plazo sobre condiciones reales
(fichero, proceso vivo, latch de fotograma, descriptor de audio).

## Modelo de ejecución

- Un solo worker (`SessionManager` executor). Los pasos nunca se solapan.
- Cada paso puede reintentarse como máximo `MAX_ATTEMPTS = 3` veces con
  retroceso exponencial (1 s, 2 s). El retroceso solo se aplica después de un
  resultado `Retry`; un `Fail` aborta la sesión de inmediato.
- Resultado por paso: `Ok`, `Degraded` (continúa con aviso), `Skipped` (el
  subsistema governado aún no está integrado en el manager; ver tabla),
  `Retry` (reintentar), `Fail` (abortar).
- `Stop()` (destrucción del servicio) cancela: despierta a los espera-externos,
  interrumpe el worker y no publica más eventos.
- Eventos: `StepEvent(id, status, message, attempt)` añadidos a un historial
  (`snapshot()`) y notificados al observador **en el hilo del manager**;
  `SessionService` los reenvía al hilo principal cuando la UI necesita reaccionar.

## Logging interno

Cada evento y cada decisión se escribe en `filesDir/session.log` (con marca de
tiempo) además de `logcat` (tag `CutefishSession`). El fichero rota a
`session.log.1` al superar 512 KiB. Un fallo de E/S del log nunca aborta la
sesión. Este fichero es la primera fuente de diagnóstico del paso fallido.

## Pasos que se verifican desde la UI (informes externos)

Dos pasos dependen de la capa de presentación y se completan con informes de
`AnlandView` vía `SessionService`:

- **Paso 10 (primer fotograma real)**: `AnlandView.onFrame` se dispara cuando
  el consumidor recibe y presenta un fotograma del daemon (no basta la
  existencia del socket Wayland). Llamada a `SessionService.notifyFirstFrame()`.
- **Paso 12 (enrutado de audio)**: `AnlandView.resumeAudio()/pauseAudio()`
  informan el foco de audio vía `SessionService.notifyAudioFocus(granted)`.

El manager cachea el último informe por paso; si la UI aún no ha informado, el
paso espera con plazo y degrada o falla según el caso.

## Tabla de los 16 pasos (estado actual)

| # | Paso | Verificación hoy | Estado |
|---|------|------------------|--------|
| 1 | INSTALL | `desktop.prepare()` extrae el payload y comprueba que todas las librerías (`libraries.txt`), el binario, el loader, `xkb/`, `shell/`, `fonts.conf` y `egl.json` existen | real |
| 2 | DAEMON | `openDaemon()` JNI + existencia del socket Unix | real |
| 3 | AUDIO_BRIDGE | `audioProbe()` JNI: abre un stream AAudio de salida silencioso y comprueba que alcanza estado usable; sin daemon ni foco, sin efecto audible | real (degradado si el motor AAudio falla) |
| 4 | DEBIAN_ENV | contrato de entorno: claves requeridas no vacías (incl. `XDG_SESSION_DESKTOP`), rutas XKB/fontconfig/EGL legibles, HOME y TMPDIR escribibles | real |
| 5 | RUNTIME_DIR | creación del directorio, `chmod 700`, prueba de escritura/borrado | real |
| 6 | DBUS | — | **skipped**: el bus de sesión nace con la sesión Debian (fase 7); el compositor tolera su ausencia (verificado en QEMU) |
| 7 | PIPEWIRE | Arranca PipeWire y pipewire-pulse, espera sus sockets privados y lanza WirePlumber con el perfil policy | real |
| 8 | COMPOSITOR | `cutefish-compositor --backend anland --socket cutefish-0 --no-xwayland` + proceso vivo **y** socket `$XDG_RUNTIME_DIR/cutefish-0` creado (plazo 60 s) | real |
| 9 | DESKTOP_COMPONENTS | payload del shell (`shell/menubar`, `shell/controlcenter` con iconos) + compositor vivo + socket presente | real (el registro D-Bus completo de los servicios se verifica en fase 7) |
| 10 | FIRST_FRAME | latch del fotograma presentado por la UI (ver arriba) | real |
| 11 | STABILIZE | `child.waitFor(5 s)`: el compositor sigue vivo y el socket persiste tras el primer fotograma | real |
| 12 | AUDIO_ROUTE | contador nativo de canales de audio conectados (`audioChannels()` > 0, plazo 30 s) + foco de audio informado por la UI | real |
| 13 | CLIPBOARD | — | **skipped**: la UI bidireccional es fase 9; el canal CLIPBOARD del daemon y el backend ya operan (fase 4) |
| 14 | INPUT | — | **skipped**: el enrutado táctil/puntero está activo vía `AnlandView` (verificado fases 4–5); gestos, teclado físico y clic derecho se refinan en fase 9 |
| 15 | BACKGROUND | canal de notificación del foreground service registrado y servicio en ejecución | real |
| 16 | SHUTDOWN_READY | hook de JVM registrado (log de cierre) + `session.log` verificable (durabilidad de diagnóstico) | real |

Los pasos *skipped* no son funciones vacías: el subsistema que gobiernan existe
y funciona fuera del manager (o está planificado), y cada uno documenta su fase
de promoción. La promoción real (DBUS con rootfs, CLIPBOARD/INPUT con
la UI de fase 9) sustituirá el `Skipped` por verificación real sin cambiar el
orden ni el contrato.

## Por qué no se prueba el socket conectándose

El daemon anland tiene **un solo slots de consumidor** y expulsa al anterior
cuando llega uno nuevo (`drop_client` en `display_daemon.c`). Cualquier sonda
de conexión durante una sesión activa expulsaría al consumidor real
(`AnlandView`) y rompería la presentación. Por eso el paso 2 verifica con
`openDaemon()` + existencia del fichero, y el paso 3 usa una sonda del motor
AAudio que no toca el daemon.

## Por qué no se usa `--ready-fd`

El compositor acepta `--ready-fd` (fd ≥ 3, se marca `FD_CLOEXEC`), pero
`ProcessBuilder` en Android no permite pasar descriptores arbitrarios al
hijo. El latch del fotograma presentado (paso 10) es además una evidencia más
fuerte que un "listo" declarativo: confirma que el compositor renderizó y el
consumidor presentó un fotograma real.

## Fallo y pantalla amigable

Un `Fail` termina la sesión: `SessionService` publica `State.FAILED`, guarda
`lastFailure` ("título del paso: mensaje") y la actividad lo muestra con
reintento (recrear el servicio). Los fallos parciales (`Degraded`) dejan la
sesión en marcha y quedan registrados en `session.log` y en el historial de
eventos. La reparación automática y el panel de diagnóstico completo son fase
10; el registro interno ya permite diagnosticar desde `session.log`.
