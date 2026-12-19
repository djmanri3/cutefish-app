# Anland

Fuentes de [SuperTurtleDev/anland](https://github.com/SuperTurtleDev/anland/tree/457a396b8ecb615e82978eb2081cb77a71b6037d), rama legacy, bajo GPLv3 (véase LICENSE).
Se incluyen common, daemon, libdisplay_daemon, libdisplay_consumer, libdisplay_producer y CMakeLists.txt.

Adaptaciones locales del daemon para Android del 19 de diciembre de 2026
* Parada atómica, despertar de epoll mediante shutdown y tiempos límite en clientes.
* Cierre de descriptores inesperados y uso de CLOEXEC.
* Invalidación de la geometría cuando se desconecta el consumidor.

En fase 4 se expuso la espera acotada del saludo de pantalla ya existente
en el productor. El consumidor admite un límite configurable para la primera
compilación de shaders y conserva la API original con un plazo de cinco segundos.
