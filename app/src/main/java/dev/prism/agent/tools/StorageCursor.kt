package dev.prism.agent.tools

import android.database.Cursor

internal fun Cursor.storageText(name: String): String? {
    val column = getColumnIndex(name)
    return if (column >= 0 && getType(column) == Cursor.FIELD_TYPE_STRING) getString(column)?.takeIf { it.isNotBlank() }
        else null
}

internal fun Cursor.requireStorageText(name: String): String =
    storageText(name) ?: throw ToolProblem("文件提供方缺少有效的 $name，无法核对条目。")

internal fun Cursor.storageNumber(name: String): Long? {
    val column = getColumnIndex(name)
    if (column < 0) return null
    return when (getType(column)) {
        Cursor.FIELD_TYPE_INTEGER -> getLong(column)
        Cursor.FIELD_TYPE_STRING -> getString(column)?.toLongOrNull()
        else -> null
    }
}
