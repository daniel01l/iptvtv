package pl.iptv.tv.gallerycast

import pl.iptv.tv.remote.RemoteServer

/**
 * (po 7.46) Strona telefonu `/cast`: czysty HTML + CSS + JS z zasobów (`assets/gallerycast/cast.html`, bez CDN – działa bez internetu).
 * Wybór zdjęć i filmów, kolejka wysyłania (2 pliki naraz, pasek postępu), potem dotykowy pilot galerii (WebSocket `/ws/cast`).
 */
object GalleryCastPage {
    @Volatile private var template: String? = null

    fun html(device: String): String {
        val t = template ?: runCatching { RemoteServer.appContext.assets.open("gallerycast/cast.html").bufferedReader().use { it.readText() } }
            .getOrDefault("<html><body>Brak strony galerii</body></html>").also { template = it }
        return t.replace("{{DEVICE}}", device.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"))
    }
}
