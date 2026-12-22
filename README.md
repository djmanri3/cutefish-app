# Cutefish para Android

Cutefish Desktop ejecutándose en Android como una sola app. La interfaz Linux usa
Wayland y el backend `anland` del compositor; Debian Trixie ARM64 se ejecuta dentro
de la app mediante PRoot. No hace falta root ni instalar Termux por separado.

El proyecto está en desarrollo. El APK actual incluye una rootfs Debian para uso
sin conexión durante la primera instalación. La pantalla inicial permite iniciar
o detener la sesión y ajustar los gráficos, el control táctil y la escala. El
escritorio funciona en dispositivos ARM64 con Android 12 o posterior; algunas
funciones siguen dependiendo del hardware y de la versión de Android.

## Cómo funciona

1. `SessionService` prepara los archivos privados de la app y ejecuta los 16
   pasos de `SessionManager`.
2. El daemon Anland entrega los fotogramas del compositor a `AnlandView`, que
   los presenta en una superficie Android y devuelve la entrada táctil y de
   teclado.
3. `cutefish-compositor` usa el backend `anland`, sin Xwayland. VirGL/ANGLE
   intenta usar la GPU del dispositivo; si falla, la sesión puede usar
   `llvmpipe`.
4. Debian aporta APT y aplicaciones Linux. Las entradas `.desktop` instaladas
   en `/usr/share/applications` se sincronizan con el menú de Cutefish.
5. El audio pasa por PipeWire y un puente AAudio. Un archivo privado comunica
   al panel de Cutefish el estado real de Wi-Fi, Bluetooth y batería de Android.
   Los interruptores de las radios en Cutefish son de solo lectura: Android
   gestiona esas conexiones.

| Ruta | Función |
|---|---|
| `app/` | App Android, interfaz, servicio, JNI y configuración Gradle. |
| `anland/` | Daemon, protocolo y transporte de pantalla. |
| `cutefish-compositor/` | Adaptador del backend Anland. |
| `patches/` | Cambios aplicados al fork de Cutefish al compilar. |
| `rootfs/` | Imagen Debian y lanzador PRoot. |
| `scripts/` | Compilación, preparación de recursos y pruebas. |
| `audio-bridge/` | Integración de audio Linux con Android. |
| `session-manager/` | Contrato y explicación de los pasos de arranque. |
| `docs/` | Pruebas y detalles técnicos. |

`build/` contiene artefactos generados y no se guarda en Git. `.refs/` contiene
fuentes de referencia y también está excluido.

## Requisitos para compilar

- Linux con Git, Python 3, Docker, `dpkg-deb`, Clang, LLD, CMake, Ninja,
  `pkg-config`, `wayland-scanner` y herramientas ELF como `readelf`.
- JDK 21 **completo** (`javac` incluido), Android SDK 36, NDK
  `27.2.12479018` y CMake `3.22.1` del SDK. Configura `ANDROID_HOME` o
  `sdk.dir` en `local.properties`.
- Paquete `fonts-inter` instalado en el anfitrión: `stage-fonts.py` toma las
  fuentes y su licencia de `/usr/share`.
- Para generar el sysroot ARM64 desde cero, la imagen Docker
  `cutefish-fork-builder:arm64-validation` con las dependencias de Cutefish.
  Su receta está en `rootfs/cutefish-builder.Dockerfile`; se puede elegir otra
  con `CUTEFISH_ARM_IMAGE`.
- Emulación ARM64 de Docker mediante `binfmt_misc`/QEMU para los pasos que
  ejecutan herramientas dentro de contenedores ARM64.

### Instalar las dependencias en Debian 13 (Trixie)

En Debian 13, instala las herramientas del anfitrión con APT:

```bash
sudo apt update
sudo apt install -y \
  git curl ca-certificates unzip python3 \
  openjdk-21-jdk docker.io qemu-user-binfmt \
  clang lld cmake ninja-build pkg-config binutils dpkg-dev \
  libwayland-bin wayland-protocols fonts-inter
```

`libwayland-bin` proporciona `wayland-scanner`; `qemu-user-binfmt` instala la
integración de QEMU para ejecutar ARM64 en un anfitrión x86_64. Para las
pruebas locales del backend y el empaquetado independiente del compositor,
instala además:

```bash
sudo apt install -y libpipewire-0.3-dev libseat-dev libpam0g-dev \
  python3-pil patchelf zstd
```

Los scripts usan Docker con el usuario actual, sin `sudo`. Arranca el servicio
y comprueba el acceso:

```bash
sudo systemctl enable --now docker
docker info
docker run --rm --platform linux/arm64 debian:trixie-slim uname -m
```

El último comando debe imprimir `aarch64`. Si `docker info` falla por permisos,
puedes configurar [Docker sin root](https://docs.docker.com/engine/security/rootless/)
o añadir tu usuario al grupo `docker` y volver a iniciar sesión:

```bash
sudo usermod -aG docker "$USER"
```

El [grupo `docker`](https://docs.docker.com/engine/install/linux-postinstall/)
concede privilegios equivalentes a root.

El SDK de Android se instala aparte de APT. Instala Android Studio o descarga
las [herramientas de línea de comandos oficiales](https://developer.android.com/studio)
y colócalas en `$ANDROID_HOME/cmdline-tools/latest`. Después instala las
versiones que usa este proyecto:

```bash
export ANDROID_HOME="$HOME/Android/Sdk"
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --sdk_root="$ANDROID_HOME" \
  "platform-tools" "platforms;android-36" "build-tools;36.0.0" \
  "ndk;27.2.12479018" "cmake;3.22.1"
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --sdk_root="$ANDROID_HOME" --licenses
```

Si usas otra ruta para el SDK, cambia `ANDROID_HOME`. Comprueba que existen
`$JAVA_HOME/bin/javac`, `$ANDROID_HOME/platforms/android-36` y
`$ANDROID_HOME/ndk/27.2.12479018` antes de compilar. La
[guía de `sdkmanager`](https://developer.android.com/tools/sdkmanager) explica
la disposición del directorio `cmdline-tools/latest`.

La primera preparación descarga paquetes de Debian y Termux. Los scripts
verifican los hashes de los paquetes Termux fijados. El fork del compositor se
extrae de `djmanri3/cutefish-compositor` en la revisión fijada por
`scripts/build-compositor.sh` y se modifica con los parches de `patches/`.

## Compilar el APK

Desde la raíz del repositorio, con los requisitos anteriores disponibles:

```bash
docker build --platform linux/arm64 -f rootfs/cutefish-builder.Dockerfile \
  -t cutefish-fork-builder:arm64-validation rootfs
scripts/build-arm64.sh
python3 scripts/stage-desktop.py
./gradlew :app:assembleDebug
```

`build-arm64.sh` genera el compositor y el adaptador ARM64. `stage-desktop.py`
prepara los binarios, bibliotecas, iconos, fuentes, servicios y la rootfs Debian
que Gradle recoge de `build/desktop`. El resultado es
`app/build/outputs/apk/debug/app-debug.apk`.

Si solo cambias Kotlin, Java, recursos Android o JNI y `build/desktop` ya está
preparado, basta con ejecutar `./gradlew :app:assembleDebug`. Si modificas el
compositor o sus parches, repite los tres pasos. La compilación de Gradle por
sí sola no reconstruye el compositor ni la rootfs.

Si el Java del sistema es solo un JRE, instala `openjdk-21-jdk` y selecciona
el JDK completo antes de ejecutar Gradle:

```bash
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
"$JAVA_HOME/bin/javac" -version
./gradlew :app:assembleDebug
```

La tarea anterior genera un **APK de depuración**. No hay un proceso de firma
de una versión de producción documentado aquí.

En GitHub Actions, cada push a `main` ejecuta también la preparación ARM64,
compila el APK y crea una [prerelease de desarrollo](https://github.com/djmanri3/cutefish-app/releases)
con `app-debug.apk` adjunto. Cada ejecución recibe una etiqueta `dev-N` nueva.
Las pull requests compilan y guardan el APK como artefacto, sin publicarlo en
Releases. Los APK de depuración de ejecuciones distintas usan claves de firma
distintas; para instalar uno sobre otro puede ser necesario desinstalar la app
anterior, lo que elimina sus datos.

## Añadir paquetes Debian por defecto

Edita la lista de `apt-get install` en `rootfs/debian.Dockerfile`. Por ejemplo,
para incluir FeatherPad en todas las instalaciones nuevas:

```dockerfile
RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        chromium openssh-client openssh-server sudo featherpad \
    && useradd --create-home --uid 1000 --shell /bin/bash cutefish \
    && usermod --append --groups sudo cutefish \
    && printf 'cutefish ALL=(ALL:ALL) NOPASSWD:ALL\n' > /etc/sudoers.d/cutefish \
    && chmod 0440 /etc/sudoers.d/cutefish \
    && visudo --check \
    && rm -f /etc/ssh/ssh_host_* \
    && apt-get clean \
    && rm -rf /var/lib/apt/lists/*
```

Después regenera la imagen integrada y compila el APK:

```bash
bash scripts/stage-debian.sh
./gradlew :app:assembleDebug
```

`stage-debian.sh` detecta cambios en el Dockerfile, construye Debian para
`linux/arm64` y escribe `build/desktop/assets/debian.tgz`. El APK actual ya
incluye Chromium y OpenSSH cliente/servidor. Las claves de host SSH se eliminan
de la imagen para no compartir una misma identidad entre dispositivos;
`sshd` no se inicia automáticamente.

**Un APK actualizado no reemplaza la rootfs que ya existe en el dispositivo.**
Para agregar paquetes a esa instalación, abre **Terminal** en Cutefish y usa
APT dentro de Debian:

```bash
sudo apt update
sudo apt install featherpad
```

La terminal abre una shell Debian como usuario `cutefish` (UID 1000). Tiene
`sudo` sin contraseña para administrar paquetes; la actualización del APK crea
el usuario también en instalaciones anteriores sin borrar sus datos. Los
paquetes instalados así se conservan al actualizar el APK. `sudo` usa la
identidad raíz simulada de PRoot dentro de Debian; no concede root en Android.
Las apps con archivo `.desktop` visible pueden
aparecer en el menú; las que solo funcionan con X11 necesitan alternativas
Wayland porque el compositor se inicia sin Xwayland.

## Instalar y probar en Android

Activa la depuración USB y comprueba el identificador del dispositivo:

```bash
adb devices -l
adb -s SERIAL install -r app/build/outputs/apk/debug/app-debug.apk
adb -s SERIAL shell am start -n org.cutefish.android/.MainActivity
```

Sustituye `SERIAL` por el valor de `adb devices -l`. `install -r` conserva los
datos de la app. En la pantalla inicial pulsa **Iniciar** y espera a que se
muestre el escritorio. Para inspeccionar el arranque:

```bash
adb -s SERIAL logcat -s Cutefish:I CutefishSession:I CutefishStatus:I Desktop:I AndroidRuntime:E
```

La prueba de transporte `scripts/test-device.sh` instala el APK y abre una
actividad de diagnóstico; usa `ANDROID_SERIAL` si hay varios dispositivos.
Para las pruebas del backend en Linux, consulta `docs/fase-4.md`; para las
pruebas y resultados en dispositivos, `docs/pruebas.md`.

La app puede pedir permiso de Bluetooth para mostrar su estado y acceso al
almacenamiento si quieres abrir archivos Android desde Debian. El nombre de
la red Wi-Fi no se consulta: Cutefish muestra «Wi-Fi del teléfono» junto a
la intensidad y el estado reales.

## Estado y límites actuales

- La rootfs se entrega como `debian.tgz` dentro del APK. Las modalidades
  Full/Lite, las actualizaciones automáticas de la rootfs y el restablecimiento
  conservando datos todavía no están implementados.
- La integración completa del portapapeles y el soporte de más dispositivos
  siguen en desarrollo.
- La compilación ARM64 en GitHub Actions usa QEMU y descarga paquetes de
  Debian, Cutefish y Termux. Su duración depende de esos servicios externos.

## Créditos

Este APK reúne trabajo de varios proyectos. La integración Android, el puente
de audio, los cambios del compositor y el empaquetado son de
[djmanri3](https://github.com/djmanri3). Los proyectos de origen conservan sus
autores y licencias:

| Proyecto | Uso en esta app |
|---|---|
| [CutefishOS](https://github.com/cutefishos) | Escritorio, aplicaciones, iconos y fondos de Cutefish. |
| [cutefish-compositor de djmanri3](https://github.com/djmanri3/cutefish-compositor) | Compositor usado como base para el backend Android; sus autores originales figuran en la licencia incluida. |
| [Anland de SuperTurtleDev](https://github.com/SuperTurtleDev/anland) | Protocolo, daemon y transporte de la interfaz Wayland. |
| [Anland-Termux de lfdevs](https://github.com/lfdevs/anland-termux) | Referencia para la integración; su código de referencia está en `anland-termux/`. |
| [Termux](https://github.com/termux) y [PRoot](https://proot-me.github.io/) | Paquetes ARM64 usados para ejecutar Debian y para el soporte gráfico; no hace falta instalar la app Termux. |
| [Debian](https://www.debian.org/) | Rootfs Trixie y paquetes APT, incluidos Chromium y OpenSSH. |
| [PipeWire](https://pipewire.pages.freedesktop.org/pipewire/) y [WirePlumber](https://pipewire.pages.freedesktop.org/wireplumber/) | Audio de la sesión Linux. |
| [Mesa](https://mesa3d.org/), [VirGL Renderer](https://gitlab.freedesktop.org/virgl/virglrenderer) y [ANGLE](https://github.com/google/angle) | Renderizado gráfico y compatibilidad con la GPU Android. |
| [Inter](https://github.com/rsms/inter) | Tipografía del escritorio. |

Los avisos de licencia que se distribuyen con la app están en
`app/src/main/assets/licenses/` y, tras preparar el APK, en
`build/desktop/assets/licenses/`. Incluyen también los avisos de componentes
como gl4es, libepoxy y libandroid-shmem. La rootfs Debian conserva los avisos
de sus paquetes en `/usr/share/doc/*/copyright` dentro de la propia rootfs.
Consulta además `anland/LICENSE` y las licencias del código fuente de cada
proyecto para los términos completos.
