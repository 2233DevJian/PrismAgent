---
name: prism-slides
description: 在 Prism 手机上按播放顺序读取 PPTX、以可编辑标题和正文创建演示稿、定点改写已有幻灯片中的文字。
---

# 手机 PowerPoint 演示文稿

用 `list_task_files` 取得现有 PPTX 的 `fileId`。调用 `read_presentation` 读取按文稿顺序排列的 `slide`、`shapeId`、`kind` 和段落。默认读取 5 页，可用返回的 `nextSlide` 作为 `startSlide` 继续。遍历至最后一页时核对 `slideCount`；需要逐页校验就把 `maxSlides` 设小，按目标页的实际 `shapeId` 定位。表格以行列内容返回，图片和图形可能只有类型与名称；从这些元数据不能推断图中的文字、图表数值或视觉排版。

新建用 `create_presentation`。按听众和时长拆页，每页给出一个有信息量的标题，将依据或行动写入简短段落。输出为 16:9，每页的标题与正文都可以在 PowerPoint 中编辑。例：

```json
{"name":"课程汇报.pptx","slides":[{"title":"课堂调查覆盖三个班","paragraphs":["共回收 86 份问卷，82 份有效。","下页比较各班反馈。"]},{"title":"下一步补访缺席同学","paragraphs":["周五前由各班联络人完成补访。"]}]}
```

修改现有文稿，先读目标页，再用 `edit_presentation` 指定读到的页码和 `kind:"text"` 的形状 ID。提供该形状修改后的完整段落，包括仍需保留的段落。用真实 fileId 与形状 ID 替换下面的示例：

```json
{"fileId":"原文件ID","name":"课程汇报修订版","changes":[{"slide":1,"shapeId":2,"paragraphs":["课堂调查覆盖四个班"]}]}
```

修改另存副本，保留形状位置和其他幻灯片。替换文字按原段落的首个文本样式写入，原来的局部强调或超链接可能丢失。现有图片、图表、表格、批注及母版不支持直接改写；生成工具提供标题与正文字段。用返回的 `file.fileId` 回读成品页序和文字，再报告输出位置。回读文字不能验证视觉换行、动画或放映效果。
