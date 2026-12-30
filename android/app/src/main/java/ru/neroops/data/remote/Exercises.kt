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

fun videoHost(value: String): String? {
    val url = runCatching { URI.create(value) }.getOrNull() ?: return null
    if (
        !url.scheme.equals("https", true) ||
            url.host == null ||
            url.rawUserInfo != null ||
            !url.rawAuthority.matches(Regex("[A-Za-z0-9.-]+(:[0-9]+)?")) ||
            url.host.endsWith(".") ||
            (url.port != -1 && url.port !in 1..65535) ||
            value.codePointCount(0, value.length) > 2048
    )
        return null
    return url.host
}
