// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

package fr.gallifree.unchaineddroid.caps

import android.content.Context
import android.net.Uri
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds
import org.json.JSONArray
import org.json.JSONObject

/** Read-only access to the contacts provider (READ_CONTACTS). */
class Contacts(private val app: Context) {
    fun call(tool: String, a: JSONObject): Any = when (tool) {
        "contacts_search" -> search(a.getString("query"), a.optInt("limit", 20))
        "contacts_get" -> get(a.getLong("id"))
        else -> error("unknown tool $tool")
    }

    private fun search(query: String, limit: Int): JSONObject {
        val uri = Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_FILTER_URI, Uri.encode(query))
            .buildUpon().appendQueryParameter(ContactsContract.LIMIT_PARAM_KEY, limit.toString()).build()
        val projection = arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY)
        val contacts = JSONArray()
        app.contentResolver.query(uri, projection, null, null, null)?.use { c ->
            while (c.moveToNext() && contacts.length() < limit) {
                val id = c.getLong(0)
                contacts.put(JSONObject().put("id", id).put("name", c.getString(1) ?: "").put("phones", phones(id)))
            }
        }
        return JSONObject().put("contacts", contacts)
    }

    private fun phones(id: Long): JSONArray {
        val out = JSONArray()
        app.contentResolver.query(
            CommonDataKinds.Phone.CONTENT_URI, arrayOf(CommonDataKinds.Phone.NUMBER),
            "${CommonDataKinds.Phone.CONTACT_ID} = ?", arrayOf(id.toString()), null,
        )?.use { c -> while (c.moveToNext()) c.getString(0)?.let(out::put) }
        return out
    }

    private fun get(id: Long): JSONObject {
        val out = JSONObject().put("id", id)
        val (phones, emails, addresses) = Triple(JSONArray(), JSONArray(), JSONArray())
        // DATA1 is the main value of every kind read here; DATA2/DATA3 are the type and its custom label.
        val projection = arrayOf(ContactsContract.Data.MIMETYPE, ContactsContract.Data.DATA1, ContactsContract.Data.DATA2, ContactsContract.Data.DATA3, ContactsContract.Data.DATA4)
        val found = app.contentResolver.query(
            ContactsContract.Data.CONTENT_URI, projection, "${ContactsContract.Data.CONTACT_ID} = ?", arrayOf(id.toString()), null,
        )?.use { c ->
            while (c.moveToNext()) {
                val value = c.getString(1) ?: continue
                val (type, label) = c.getInt(2) to c.getString(3)
                when (c.getString(0)) {
                    CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE -> out.put("name", value)
                    CommonDataKinds.Phone.CONTENT_ITEM_TYPE ->
                        phones.put(JSONObject().put("number", value).put("type", CommonDataKinds.Phone.getTypeLabel(app.resources, type, label)))
                    CommonDataKinds.Email.CONTENT_ITEM_TYPE ->
                        emails.put(JSONObject().put("address", value).put("type", CommonDataKinds.Email.getTypeLabel(app.resources, type, label)))
                    CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE -> addresses.put(value)
                    CommonDataKinds.Organization.CONTENT_ITEM_TYPE -> out.put("organization", value).put("job_title", c.getString(4) ?: JSONObject.NULL)
                    CommonDataKinds.Note.CONTENT_ITEM_TYPE -> if (value.isNotEmpty()) out.put("note", value)
                    CommonDataKinds.Event.CONTENT_ITEM_TYPE -> if (type == CommonDataKinds.Event.TYPE_BIRTHDAY) out.put("birthday", value)
                }
            }
            c.count > 0
        } ?: false
        if (!found) error("No contact with id $id. Use contacts_search.")
        return out.put("phones", phones).put("emails", emails).put("addresses", addresses)
    }
}
