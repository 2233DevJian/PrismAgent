---
name: prism-files
description: 手机上的授权目录、跨任务成品、ZIP、CSV/TSV 与图片处理；用于查找、整理、转换或交付这些材料。
---

先用 `list_task_files()` 取得当前任务的 `fileId`。授权目录中的原件先经 `import_folder_file(folderId, path, name)` 导入，再列出本任务文件确定 ID。在用户指定的系统目录里工作时，先用 list_folders 取得 folderId，再用 list_folder_items 查询相对路径。用户尚未授权的目录可以在「权限与文件夹」中选择。处理其他任务的成品，可用 find_saved_files 按名称查找，核对后用 attach_saved_file 加入当前任务。

- 读写 CSV/TSV 使用 read_delimited_table、write_delimited_table。保留表头、空单元格及带换行的字段。需要公式或多张工作表时改用 prism-sheets。核对统计结果可用 calculate，明示单位和空值处理方式。
- 要移除文件时，向用户确认目录和名称，重查 `list_folder_items(folderId, path)`。用 `delete_folder_item(folderId, path, name, expectedModifiedMillis)` 传入最新条目的 `lastModifiedMillis`（若有）。核对 `deleted` 或 `already_absent` 后再次列目录。目录递归删除由用户在系统文件管理器处理。
- 图片先 inspect_image，需要看图时调用 preview_image。convert_image 按 EXIF 方向校正，保存旋转、压缩或缩放后的独立文件。
- ZIP 先 list_zip_entries，选中准确成员名再 extract_zip_entry。打包多个任务文件使用 zip_task_files。输出以工具返回的实际文件名、大小、摘要为准。
- 需要建目录或改名时用 `create_folder(folderId, path, name)` 或 `rename_folder_item(folderId, path, name, newName)`，核对返回的名称与相对路径。
- 给指定文件夹交付时使用 export_task_file。需要分享时，share_task_file 打开系统面板，最终接收方由用户选择。用户只要求整理或生成时，保留本地成果即可。
