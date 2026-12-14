package dev.prism.agent.qa

import android.content.Context
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.provider.MediaStore
import dev.prism.agent.tools.FileTools
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import kotlinx.serialization.json.*

/** Exercise the gallery store with two locally generated images, independent of the foreground window. */
internal fun verifyScreenshotArtifacts(context: Context) {
    val task = "prism-screenshot-check-${UUID.randomUUID()}"
    val otherTask = "$task-reuse"
    val prefs = context.getSharedPreferences("prism_files", Context.MODE_PRIVATE)
    val uris = mutableSetOf<Uri>()
    val fixtureIds = mutableSetOf<String>()
    val files = FileTools(context) { uris.add(it) }

    fun image(color: Int): JsonObject {
        val bitmap = Bitmap.createBitmap(32, 19, Bitmap.Config.ARGB_8888)
        val bytes = ByteArrayOutputStream()
        try {
            bitmap.eraseColor(color)
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 82, bytes))
        } finally { bitmap.recycle() }
        return buildJsonObject {
            put("data", Base64.getEncoder().encodeToString(bytes.toByteArray()))
            put("mimeType", "image/jpeg"); put("width", 32); put("height", 19)
        }
    }

    fun save(from: FileTools, image: JsonObject): JsonObject {
        val receipt = from.saveScreenshot(task, "$task.jpeg", image)
        check(receipt.getValue("verified").jsonPrimitive.boolean)
        return receipt.getValue("file").jsonObject.also {
            fixtureIds.add(it.getValue("fileId").jsonPrimitive.content)
        }
    }

    try {
        val firstImage = image(Color.RED)
        val original = Base64.getDecoder().decode(firstImage.getValue("data").jsonPrimitive.content)
        // An existing download with exactly the same name, bytes and MIME type has its own file ID.
        val download = files.saveArtifact(task, "$task.jpeg", "jpeg", "image/jpeg", original)
        fixtureIds.add(download.id)
        val first = save(files, firstImage)
        val firstId = first.getValue("fileId").jsonPrimitive.content
        val uri = Uri.parse(first.getValue("uri").jsonPrimitive.content)
        check(firstId != download.id && uri != download.uri)
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        check(uri.toString().substringBeforeLast('/') == collection.toString())
        val digest = MessageDigest.getInstance("SHA-256").digest(original).joinToString("") { "%02x".format(it) }
        check(first.getValue("sha256").jsonPrimitive.content == digest)
        check(first.getValue("bytes").jsonPrimitive.long == original.size.toLong())
        check(first.getValue("width").jsonPrimitive.int == 32 && first.getValue("height").jsonPrimitive.int == 19)
        val columns = arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.IS_PENDING)
        context.contentResolver.query(uri, columns, null, null, null)!!.use {
            check(it.moveToFirst() && it.getString(0) == "Pictures/Prism/" && it.getString(2) == "image/jpeg" && it.getInt(3) == 0)
            check(it.getString(0) + it.getString(1) == first.getValue("path").jsonPrimitive.content)
        }

        val reopened = FileTools(context) { uris.add(it) }
        check(save(reopened, firstImage) == first)
        // Recreate the durable state between SHA verification and publication.
        val pending = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 1) }
        check(context.contentResolver.update(uri, pending, null, null) == 1)
        check(prefs.edit().putString("stage/$firstId", first.toString()).remove("file/$firstId")
            .putStringSet("task/$task", setOf(download.id)).commit())
        check(reopened.savedArtifacts(task).none { it.id == firstId })
        check(save(reopened, firstImage) == first && !prefs.contains("stage/$firstId"))
        val other = save(reopened, image(Color.BLUE))
        check(other["uri"] != first["uri"] && other["name"] != first["name"])
        check(reopened.filesFor(task).size == 3)
        check(reopened.savedArtifacts(task).any { it.id == firstId && it.json() == first })
        check(reopened.attachArtifact(firstId, otherTask).json() == first)
        check(reopened.readBytes(otherTask, firstId).contentEquals(original))

        // A download record written by an older version has no screenshot dimensions.
        check(download.json()["width"] == null)
        check(reopened.file(download.id)?.path == "Download/Prism/${download.name}")
        val legacyWithoutPath = JsonObject(download.json() - "path")
        check(prefs.edit().putString("file/${download.id}", legacyWithoutPath.toString()).commit())
        check(reopened.file(download.id)?.path == download.path)
    } finally {
        val edit = prefs.edit()
        for (id in fixtureIds + files.filesFor(task).map { it.id }) edit.remove("file/$id").remove("stage/$id")
        edit.remove("task/$task").remove("task/$otherTask").commit()
        for (uri in uris) context.contentResolver.delete(uri, null, null)
    }
}
