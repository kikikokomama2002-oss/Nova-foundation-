package com.example.tools

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

sealed interface ContactLookupResult {
    data class Resolved(val displayName: String, val value: String, val kind: String) : ContactLookupResult
    data class Ambiguous(val query: String, val matches: List<Pair<String, String>>) : ContactLookupResult
    data class NotFound(val query: String) : ContactLookupResult
    data class PermissionRequired(val query: String, val reason: String) : ContactLookupResult
}

/**
 * Safe, zero-crash contact resolver that uses Android ContactsContract strictly when
 * READ_CONTACTS has been granted. Never fabricates contact records or silently guesses.
 */
class ContactResolver(
    private val context: Context
) {
    fun hasContactsPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED

    fun resolvePhone(query: String): ContactLookupResult {
        val clean = query.trim()
        if (clean.isEmpty()) return ContactLookupResult.NotFound(query)
        if (!hasContactsPermission()) {
            return ContactLookupResult.PermissionRequired(
                query = clean,
                reason = "Direct contact lookup requires READ_CONTACTS permission (not granted in this build). Provide a phone number or pick the contact in the opened app."
            )
        }
        return runCatching {
            val matches = mutableListOf<Pair<String, String>>()
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            val selection = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?"
            val args = arrayOf("%$clean%")
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                selection,
                args,
                null
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (cursor.moveToNext() && matches.size < 5) {
                    val name = cursor.getString(nameIdx).orEmpty()
                    val num = cursor.getString(numIdx).orEmpty()
                    if (num.isNotBlank()) matches.add(name to num)
                }
            }
            when {
                matches.isEmpty() -> ContactLookupResult.NotFound(clean)
                matches.size == 1 -> ContactLookupResult.Resolved(matches[0].first, matches[0].second, "phone")
                else -> {
                    val exact = matches.firstOrNull { it.first.equals(clean, ignoreCase = true) }
                    if (exact != null) ContactLookupResult.Resolved(exact.first, exact.second, "phone")
                    else ContactLookupResult.Ambiguous(clean, matches)
                }
            }
        }.getOrElse {
            ContactLookupResult.NotFound(clean)
        }
    }

    fun resolveEmail(query: String): ContactLookupResult {
        val clean = query.trim()
        if (clean.isEmpty()) return ContactLookupResult.NotFound(query)
        if (!hasContactsPermission()) {
            return ContactLookupResult.PermissionRequired(
                query = clean,
                reason = "Direct contact email lookup requires READ_CONTACTS permission (not granted in this build). Provide an email address or choose the recipient inside your email app."
            )
        }
        return runCatching {
            val matches = mutableListOf<Pair<String, String>>()
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Email.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Email.ADDRESS
            )
            val selection = "${ContactsContract.CommonDataKinds.Email.DISPLAY_NAME} LIKE ?"
            val args = arrayOf("%$clean%")
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Email.CONTENT_URI,
                projection,
                selection,
                args,
                null
            )?.use { cursor ->
                val nameIdx = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Email.DISPLAY_NAME)
                val mailIdx = cursor.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Email.ADDRESS)
                while (cursor.moveToNext() && matches.size < 5) {
                    val name = cursor.getString(nameIdx).orEmpty()
                    val mail = cursor.getString(mailIdx).orEmpty()
                    if (mail.isNotBlank()) matches.add(name to mail)
                }
            }
            when {
                matches.isEmpty() -> ContactLookupResult.NotFound(clean)
                matches.size == 1 -> ContactLookupResult.Resolved(matches[0].first, matches[0].second, "email")
                else -> {
                    val exact = matches.firstOrNull { it.first.equals(clean, ignoreCase = true) }
                    if (exact != null) ContactLookupResult.Resolved(exact.first, exact.second, "email")
                    else ContactLookupResult.Ambiguous(clean, matches)
                }
            }
        }.getOrElse {
            ContactLookupResult.NotFound(clean)
        }
    }
}
