# Backend Anland de Cutefish

La integración se aplica al fork `djmanri3/cutefish-compositor`, revisión
`babb5fa85f7d0d5201eaaad47acfb6001f5abaa1`. El script extrae la revisión en
`build/fork`, aplica `patches/cutefish-anland.patch` y enlaza el adaptador de
`cutefish-compositor/src/backend/anland`. El clon de referencia se mantiene intacto.
El parche permite compilar el fork sin el adaptador si se omite CUTEFISH_ANLAND_ROOT.

## Compilación local

En Debian Trixie se necesitan las dependencias de desarrollo de `debian/control`
del fork, incluidos CutefishToolkit, CutefishClients (accounts), Mesa, PipeWire,
libseat y PAM. La compilación predeterminada del script excluye Xwayland.
No se ejecuta la instalación del sistema.

```bash
scripts/build-compositor.sh
python3 scripts/test-compositor.py
```

En esta máquina se extrajo libseat-dev en `.tools/seat`. Como solo está instalada
la biblioteca de ejecución de PAM, en la primera configuración se pasó
`-DPAM_LIBRARY=/usr/lib/x86_64-linux-gnu/libpam.so.0`. Solo se compilan los objetivos
del compositor y de transporte, sin el asistente de autenticación.

La prueba usa una sesión D-Bus propia, HOME temporal, un socket de Wayland privado,
Python 3 con Pillow y PyGObject, GTK 4 y wayland-info. El consumidor de prueba se
conecta al daemon y entrega un buffer RGBA lineal. Con Mesa llvmpipe se permite
hasta un minuto para la compilación inicial de shaders. El resto de los clientes
de Anland conserva el límite original de cinco segundos.

Para probar DMA-BUF, el **consumidor de prueba de Linux** puede reservar memoria
con GBM. Ajusta la ruta al nodo del equipo de pruebas. Android no usa esa ruta.

```bash
TEST_GBM_NODE=/dev/dri/renderD128 python3 scripts/test-compositor.py
```

Cada prueba recibe 25 imágenes por resolución. Empieza en 1024 × 640, sustituye
el consumidor por uno de 800 × 600 y reinicia el daemon antes de conectar a
960 × 640. Conserva el proceso del compositor. Comprueba los píxeles recibidos
y la salida anunciada por Wayland. El cliente GTK comprueba clic, tecla física,
texto UTF-8, portapapeles entrante y toque. Las capturas se guardan en
`build/compositor/{frame,dma}-*.png`. No es una medición de FPS.

## Sesión

El proceso de sesión debe iniciar el daemon y conectar el consumidor Android
antes de arrancar el compositor. ANLAND_SOCKET debe ser la ruta al mismo socket
privado desde Debian. XDG_RUNTIME_DIR debe existir con permisos 0700. Ejemplo
para el consumidor lineal, una vez montado el directorio correspondiente en PRoot:

```bash
export ANLAND_SOCKET="$XDG_RUNTIME_DIR/display_daemon.sock"
export ANLAND_SOFTWARE=1
cutefish-compositor --backend anland --socket cutefish-0 --no-xwayland
```

El modo Anland no crea HeadlessBackend, DrmBackend ni RemoteDesktop. La selección
`auto` conserva la conducta original del fork. La geometría inicial se obtiene
del saludo del daemon. La geometría de los buffers manda en las reconexiones.
El tamaño físico desconocido se publica como 0 × 0 mm para que DisplayManager
acepte los cambios y recoloque el dock y la barra.

Sin ANLAND_SOFTWARE, el compositor importa el DMA-BUF externo mediante EGL.
La API de captura de pantalla del fork conserva sus comprobaciones de formatos
GBM. La salida externa comparte la importación y la comprobación de framebuffer,
sin depender de que el compositor disponga de un asignador GBM. Se espera a
glFinish antes de entregar el buffer. Queda optimizar con fences nativas asíncronas.
El modo lineal lee RGBA desde un pbuffer y copia las filas en orden descendente
al memfd. La siguiente selección del consumidor confirma la presentación anterior.
La aparición del socket y la señal de buffer disponible no acreditan un primer
fotograma del escritorio.

## Android

AnlandView consume buffers lineales y los publica con ANativeWindow. La prueba
debug usa un productor EGL local, dibuja cuatro bandas, espera PRESENTED y lee
la superficie con PixelCopy. En el Mi 9T se verificó la Adreno 618 y una
superficie de 827 × 176. Es una prueba de transporte y color. El APK aún no
arranca el escritorio Debian. Faltan el arranque en PRoot, la importación directa
de AHardwareBuffer en la GPU del teléfono y el enlace con los dispositivos de
entrada y el portapapeles del sistema Android.

## Compositor para Debian ARM64

```bash
scripts/build-arm64.sh
TEST_ARM64=1 python3 scripts/test-compositor.py
scripts/package-compositor.sh
```

El primer script usa Docker para obtener las bibliotecas y cabeceras de una
imagen de compilación Debian Trixie ARM64 con CutefishToolkit y CutefishClients.
Por defecto usa la imagen local `cutefish-fork-builder:arm64-validation`.
CUTEFISH_ARM_IMAGE permite elegir otra imagen ya preparada. Para cambiar de
imagen también hay que regenerar `build/arm-sysroot`. La compilación cruzada
se hace con Clang, LLD, CMake, Ninja, pkg-config y wayland-scanner del anfitrión.
El script de empaquetado usa patchelf y zstd.

La prueba con QEMU requiere la compilación local del consumidor. Usa
qemu-aarch64 y softpipe para el compositor ARM64. Se desconecta el bus de
sesión en esta prueba porque la emulación de getsockopt se quedó repitiendo
ERANGE en este equipo. La sesión nativa sí se prueba con D-Bus.

El archivo `build/compositor-arm64/cutefish-anland-arm64.tar.zst` incluye el
ejecutable, libdisplay_producer, recursos de la shell y licencias. Se prepara
para extraerlo en la raíz de un sistema Debian ARM64 con las bibliotecas de
ejecución correspondientes ya instaladas. No incluye una distribución ni
sustituye a la futura rootfs. La biblioteca privada se busca con una ruta
relativa al ejecutable para no depender de rutas del ordenador de compilación.

## Resultados del 19 de diciembre de 2026

* Linux x86_64, Xwayland excluido. Radeon RX 6600 XT con EGL y DMA-BUF, 75
  imágenes. Mesa llvmpipe con memoria lineal, otras 75. En ambos casos
  funcionaron el cambio de tamaño, el reinicio del daemon y la entrada GTK.
  En las capturas de 800 × 600 se verificó la recolocación de la barra y el dock.
* Debian ARM64 bajo QEMU con Mesa softpipe, sin bus de sesión. Tres imágenes
  de 640 × 480. Se vieron el dock, la barra y el cursor sobre fondo negro.
  No se verificaron los servicios D-Bus ni la aceleración de esta arquitectura.
* Android 16 en Mi 9T. APK de depuración instalado, servicio iniciado, prueba
  EGL y verificación de color correctas incluso tras detener y reiniciar.
  El productor de esta prueba pertenece al APK de depuración. No debe
  ejecutarse simultáneamente con una sesión Debian en el mismo socket.
* Seis pruebas CTest superadas. Se verificaron localmente los errores de
  selección de backend y la aplicación limpia del parche sobre la revisión fijada.
  No se ha ejecutado CI remota.
