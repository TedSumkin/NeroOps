package ru.neroops.data.remote

import java.net.URI
import kotlinx.serialization.Serializable

@Serializable
data class Exercise(
    val id: String,
    val pet_id: String,
    val name: String,
    val videos: List<String>,
    val version: Int,
) {
    fun checkedFor(pet: String): Exercise = apply {
        requireUuid(id)
        require(pet_id == pet && version > 0)
        ExerciseDraft(pet_id, name, videos).validate()
    }
}

@Serializable
data class ExerciseDraft(val pet_id: String, val name: String, val videos: List<String>) {
    fun validate(): ExerciseDraft = apply {
        requireUuid(pet_id)
        require(
            name.isNotBlank() &&
                name.codePointCount(0, name.length) <= 120 &&
                name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }
        ) {
            "Название должно занимать одну строку до 120 знаков."
        }
        require(
            videos.size <= 10 &&
                videos.distinct().size == videos.size &&
                videos.all { videoHost(it) != null }
        ) {
            "Укажите до 10 разных ссылок HTTPS, по одной в строке."
        }
    }
}

fun exerciseDraft(pet: String, title: String, links: String): ExerciseDraft =
    ExerciseDraft(pet, title.trim(), links.lines().map { it.trim() }.filter { it.isNotEmpty() })
        .validate()

// Enforce the same ASCII DNS or canonical dotted IPv4 spelling as the web client.
// For example, a browser treats 0177.0.0.1 as octal and 0x7f000001 as hexadecimal.
private fun supportedHost(host: String): Boolean {
    val labels = host.lowercase().split('.')
    if (labels.last().all { it in '0'..'9' }) {
        return labels.size == 4 && labels.all {
            val octet = it.toIntOrNull()
            octet != null && octet in 0..255 && octet.toString() == it
        }
    }
    return labels.last().first() in 'a'..'z' && labels.all {
        it.length in 1..63 && !it.startsWith("-") && !it.endsWith("-") && !it.startsWith("xn--")
    }
}

fun videoHost(value: String): String? {
    val url = runCatching { URI.create(value) }.getOrNull() ?: return null
    if (
        !url.scheme.equals("https", true) ||
            url.host == null ||
            url.rawUserInfo != null ||
            !url.rawAuthority.matches(Regex("[A-Za-z0-9.-]+(:[0-9]{1,5})?")) ||
            !supportedHost(url.host) ||
            value.contains(Regex("[\\p{C}\\p{Z}]|%(?![A-Fa-f0-9]{2})")) ||
            (url.port != -1 && url.port !in 1..65535) ||
            value.codePointCount(0, value.length) > 2048
    )
        return null
    return url.host
}
