---
name: prism-sheets
description: 在 Prism 手机上读取、制作或修改用户的 Excel 工作簿，适用于 XLSX 表格、清单、汇总和单元格公式。
---

# 手机 Excel 工作簿

已有文件先调用 `list_task_files` 找到本任务的 `fileId`。用 `read_spreadsheet` 读取表名和单元格地址。默认返回第一张数据表的前 25 个实际行、64 列。可以用 `maxRows`、`maxColumns` 调整每页大小（分别最多 100 行、256 列）。可指定 `sheet`。结果有 `nextRow` 时用它作为 `startRow`，有 `nextColumn` 时保持起始行并用它作为 `startColumn` 继续读该页。读完该行块的所有列后，在下一行块将 `startColumn` 恢复到原始起始列，避免漏列。

新建用 `create_spreadsheet`，保持数值和布尔值的 JSON 类型。普通字符串按原文保存，即使以等号开头也当作文字。公式单独使用对象。例：

```json
{"name":"材料预算.xlsx","sheets":[{"name":"明细","rows":[["材料","数量","单价","金额"],["纸张",3,12.5,{"formula":"B2*C2"}],["合计",null,null,{"formula":"SUM(D2:D2)"}]]}]}
```

只调整个别单元格时用 `edit_spreadsheet` 另存。保留表名、单元格样式及其余工作表。请求中用实际 fileId 替换示意值：

```json
{"fileId":"原文件ID","name":"材料预算修订版","changes":[{"sheet":"明细","cell":"B2","value":4}]}
```

`value:null` 清除该格内容。合并区只改左上格，共享公式、数组公式和数据表区域不能拆开改单格。日期格式化数值可能以 Excel 原始序列值返回。工具仅提取或写入公式，已有 `cachedValue` 是原文件中保存的值，可能过时。新公式由 Excel 等表格软件打开后计算。

保存后用返回的 `file.fileId` 读取关键行和公式，向用户提供返回的成品名称、位置和核对结果。只把实际读取的表和范围用于结论。旧版 XLS、宏工作簿和加密文件需由用户先转换为 XLSX。
