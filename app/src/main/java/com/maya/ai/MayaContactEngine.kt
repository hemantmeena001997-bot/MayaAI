package com.maya.ai

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat

object MayaContactEngine {

    data class ContactMatch(val name: String, val number: String)

    sealed class LookupResult {
        data class Unique(val contact: ContactMatch) : LookupResult()
        data class Multiple(val contacts: List<ContactMatch>) : LookupResult()
        data object NotFound : LookupResult()
        data object PermissionRequired : LookupResult()
    }

    fun find(context: Context, spokenName: String): LookupResult {
        if (ContextCompat.checkSelfPermission(
                context, Manifest.permission.READ_CONTACTS
            ) != PackageManager.PERMISSION_GRANTED
        ) return LookupResult.PermissionRequired

        val query = spokenName.trim()
        if (query.isBlank()) return LookupResult.NotFound

        val found = linkedMapOf<String, ContactMatch>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        val selection =
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?"
        val args = arrayOf("%$query%")

        try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection, selection, args,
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
                    if (name.isNotBlank() && number.isNotBlank()) {
                        found["${name.lowercase()}|$number"] =
                            ContactMatch(name, number)
                    }
                    if (found.size >= 8) break
                }
            }
        } catch (_: SecurityException) {
            return LookupResult.PermissionRequired
        } catch (_: Exception) {
            return LookupResult.NotFound
        }

        val matches = found.values.toList()
        return when (matches.size) {
            0 -> LookupResult.NotFound
            1 -> LookupResult.Unique(matches.first())
            else -> LookupResult.Multiple(matches)
        }
    }

    /**
     * Safe default: opens the dialer with the selected number.
     * Direct calling should be added only with explicit user permission and
     * a unique, confirmed contact match.
     */
    fun openDialer(context: Context, contact: ContactMatch) {
        context.startActivity(
            Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", contact.number, null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
