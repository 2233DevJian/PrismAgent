package dev.prism.agent.tools

import android.content.ContentResolver
import android.content.ContentUris
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.Contacts
import android.provider.ContactsContract.Data
import kotlinx.serialization.json.*

internal fun findLocalContacts(resolver: ContentResolver, query: String, limit: Int): JsonObject {
    val uri = Contacts.CONTENT_FILTER_URI.buildUpon().appendPath(query)
        .appendQueryParameter(ContactsContract.DIRECTORY_PARAM_KEY, ContactsContract.Directory.DEFAULT.toString())
        .appendQueryParameter(ContactsContract.LIMIT_PARAM_KEY, (limit + 1).toString()).build()
    val contacts = resolver.query(uri, arrayOf(Contacts._ID, Contacts.DISPLAY_NAME_PRIMARY), null, null, Contacts.SORT_KEY_PRIMARY)
        ?: throw ToolProblem("通讯录未返回搜索结果，请检查系统联系人服务。")
    return contacts.use { rows ->
        var more = false
        val matches = buildJsonArray {
            while (rows.moveToNext()) {
                if (rows.position >= limit) { more = true; break }
                val id = rows.getLong(0)
                val name = rows.getString(1).orEmpty()
                val dataUri = ContentUris.withAppendedId(Contacts.CONTENT_URI, id).buildUpon()
                    .appendPath(Contacts.Data.CONTENT_DIRECTORY).build()
                val data = resolver.query(dataUri, arrayOf(Data.MIMETYPE, Data.DATA1),
                    "${Data.MIMETYPE} IN (?, ?)", arrayOf(Phone.CONTENT_ITEM_TYPE, Email.CONTENT_ITEM_TYPE), null)
                    ?: throw ToolProblem("无法读取匹配联系人的电话号码或邮箱。")
                val phones = linkedSetOf<String>()
                val emails = linkedSetOf<String>()
                val truncated = data.use { details ->
                    var skipped = false
                    while (details.moveToNext()) {
                        val value = details.getString(1)?.takeIf { it.isNotBlank() } ?: continue
                        val values = if (details.getString(0) == Phone.CONTENT_ITEM_TYPE) phones else emails
                        if (values.size < 10) {
                            values.add(value.take(320))
                            if (value.length > 320) skipped = true
                        } else if (value !in values) skipped = true
                    }
                    skipped
                }
                addJsonObject {
                    put("name", name.take(200)); put("contactId", id)
                    putJsonArray("phones") { phones.forEach { add(it) } }
                    putJsonArray("emails") { emails.forEach { add(it) } }
                    put("detailsTruncated", truncated)
                }
            }
        }
        buildJsonObject { put("contacts", matches); put("moreMatches", more) }
    }
}
