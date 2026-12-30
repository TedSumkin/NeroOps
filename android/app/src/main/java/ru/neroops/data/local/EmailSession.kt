package ru.neroops.data.local

import ru.neroops.data.remote.DiaryApi
import ru.neroops.data.remote.service

// Legacy credentials contain only Base64. The public prefix is a format tag,
// not a secret. Both modes seal the credential against the profile identity.
fun Profile.emailExpiry(): Long? =
    secret?.takeIf { it.startsWith("mail:") }?.substringAfter(':')?.substringBefore(':')?.toLong()

fun Profile.expired(): Boolean =
    emailExpiry()?.let { it <= System.currentTimeMillis() / 1000L } ?: false

fun Profile.openService(onUnauthorized: (() -> Unit)? = null): DiaryApi {
    require(!expired())
    val value = Vault.open(id, requireNotNull(secret).substringAfterLast(':'))
    return service(
        address,
        login,
        value,
        bearer = emailExpiry() != null,
        onUnauthorized = onUnauthorized,
    )
}
