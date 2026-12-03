package com.maya.ai

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import java.util.Locale

object MayaContactEngine {

    data class ContactMatch(val name: String, val number: String)

    sealed class LookupResult {
        data class Unique(val contact: ContactMatch) : LookupResult()
        data class Multiple(val contacts: List<ContactMatch>) : LookupResult()
        data object NotFound : LookupResult()
        data object PermissionRequired : LookupResult()
    }

    private fun normalize(value: String): String =
        value.lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}]"), "")

    fun find(context: Context, spokenName: String): LookupResult {
        if (ContextCompat.checkSelfPermission(
                context, Manifest.permission.READ_CONTACTS
            ) != PackageManager.PERMISSION_GRANTED
        ) return LookupResult.PermissionRequired

        val query = spokenName.trim()
        val normalizedQuery = normalize(query)
        if (normalizedQuery.isBlank()) return LookupResult.NotFound

        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        val exact = linkedMapOf<String, ContactMatch>()
        val partial = linkedMapOf<String, ContactMatch>()

        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} COLLATE NOCASE ASC"
            )?.use { cursor ->
                val nameCol = cursor.getColumnIndexOrThrow(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME
                )
                val numberCol = cursor.getColumnIndexOrThrow(
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                )
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol)?.trim().orEmpty()
                    val number = cursor.getString(numberCol)?.trim().orEmpty()
                    if (name.isBlank() || number.isBlank()) continue
                    val key = "${name.lowercase(Locale.ROOT)}|${number.filter { it.isDigit() }}"
                    val match = ContactMatch(name, number)
                    val normalizedName = normalize(name)
                    if (normalizedName == normalizedQuery) {
                        exact[key] = match
                    } else if (normalizedName.contains(normalizedQuery) ||
                        normalizedQuery.contains(normalizedName)
                    ) {
                        partial[key] = match
                    }
                }
            }
        } catch (_: SecurityException) {
            return LookupResult.PermissionRequired
        } catch (_: Exception) {
            return LookupResult.NotFound
        }

        // Prefer exact full-name matches; never silently select the first
        // result when a contact has multiple numbers or names collide.
        val matches = (if (exact.isNotEmpty()) exact else partial).values.toList()
        return when (matches.size) {
            0 -> LookupResult.NotFound
            1 -> LookupResult.Unique(matches.first())
            else -> LookupResult.Multiple(matches)
        }
    }

    fun openDialer(context: Context, contact: ContactMatch) {
        context.startActivity(
            Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", contact.number, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
