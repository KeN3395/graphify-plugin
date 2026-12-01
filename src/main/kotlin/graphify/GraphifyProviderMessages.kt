package graphify

import com.google.gson.JsonObject

internal fun providerError(result: JsonObject): String {
    val endpoint = result["endpoint"]?.asString.orEmpty()
    return when (val error = result["error"]?.asString) {
        "provider-url" -> "Укажите корректный HTTPS URL API."
        "provider-key" -> "Введите ключ API или сохраните его для этого URL."
        "provider-model" -> "Выберите модель из списка."
        "provider-http" -> {
            val status = result["http_status"].asInt
            val detail = when (status) {
                401 -> "ключ не принят"
                403 -> "ключу запрещён доступ"
                404 -> "проверьте базовый URL и наличие метода"
                429 -> "достигнут лимит запросов"
                in 300..399 -> "сервер перенаправил запрос. Укажите конечный URL API"
                in 500..599 -> "ошибка на стороне провайдера"
                else -> "провайдер отклонил запрос"
            }
            "$endpoint · HTTP $status · $detail."
        }
        "provider-timeout" -> "$endpoint · сервер не ответил вовремя."
        "provider-tls" -> "$endpoint · не удалось проверить TLS-сертификат сервера."
        "provider-dns" -> "$endpoint · не удалось определить адрес сервера."
        "provider-network" -> "$endpoint · не удалось подключиться к серверу."
        "provider-response" -> "$endpoint · ответ не соответствует формату OpenAI API."
        "provider-empty" -> "$endpoint · провайдер не вернул доступных моделей."
        else -> "Проверка профиля завершилась ошибкой${error?.let { " ($it)" }.orEmpty()}."
    }
}
