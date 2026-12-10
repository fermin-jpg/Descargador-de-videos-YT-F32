# Descargador Universal F32 — versión Android

Versión para móvil del Descargador Universal F32 de PC. Funciona sola en el móvil, sin PC:
lleva dentro Python, yt-dlp y FFmpeg (librería `youtubedl-android`).

## Instalar en el móvil
1. Pasa al móvil `APK/UniversalF32-movil-arm64.apk` (vale para casi cualquier móvil Android actual).
   Es para móviles de 64 bits (arm64). Para otros, compila el proyecto: genera también un APK universal.
2. Ábrelo en el móvil y acepta «Instalar apps de origen desconocido» cuando lo pida.
3. Primera vez: tarda unos segundos en preparar el motor.

## Uso
- Copia un enlace y pulsa **Pegar**; o desde YouTube/TikTok/Instagram/navegador: **Compartir → Universal F32**.
- Elige **Vídeo** (hasta 4K) o **Música** (MP3 320 kbps) y pulsa **Descargar**. La app recuerda tu última elección.
- La pantalla principal muestra lo que se está descargando (✕ para cancelar, ↻ para reintentar) y lo ya guardado:
  toca un archivo para abrirlo, o ⋮ para compartirlo o eliminarlo.
- Los MP3 llevan carátula (miniatura recortada en cuadrado), artista/título limpios y la letra incrustada
  si está en LRCLIB (lrclib.net). Si no hay letra, el MP3 se guarda igual.
- Los archivos se guardan en **Descargas/Universal F32**. Sigue descargando con la pantalla apagada
  (notificación de progreso).
- **Ajustes → Actualizar el motor de descarga** si una web empieza a fallar (yt-dlp también se actualiza solo una vez al día).

## Cómo está hecho
- `app/src/main/assets/web/` — interfaz propia para móvil (sin nada cargado de internet).
- `LocalServer.kt` — sustituye al FastAPI de `app.py`: mismas rutas `/api/...` en 127.0.0.1 (protegidas con token).
- `Downloader.kt` — lógica de descarga de `app.py` (calidades, MP3, playlists, DRM).
- `Library.kt` — archivos guardados: listar, miniaturas, abrir, compartir y eliminar.
- `Engine.kt` — arranque y actualización de yt-dlp/FFmpeg; arregla FFmpeg en móviles con páginas de 16 KB
  (ver `assets/webp16k/README.txt`).
- `Lyrics.kt` — busca la letra en LRCLIB y la escribe en la etiqueta ID3 USLT del MP3.
- `DownloadService.kt` — mantiene las descargas en segundo plano.

## Compilar
```
set JAVA_HOME=C:\Program Files\Android\Android Studio\jbr
gradlew assembleRelease
```
Salida: `app/build/outputs/apk/release/`.
No es apta para Google Play (Google no permite descargadores de YouTube); es para instalar a mano.

## Licencias
La app usa `youtubedl-android` (GPL-3.0), que incluye yt-dlp, Python y FFmpeg, y `libwebp` (BSD).
