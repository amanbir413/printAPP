package com.tonerprint

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.min

internal enum class ImportedDocumentKind { Pdf, Docx, Pptx, Image, Unknown }

internal object OfficeDocumentImporter {
    const val EMU_PER_MM = 36000f
    const val EMU_PER_PT = 12700f
    const val TWIPS_PER_PT = 20f
    const val PT_TO_MM = 25.4f / 72f

    fun detectKind(file: File, displayName: String? = null, mimeType: String? = null): ImportedDocumentKind {
        val ext = (displayName ?: file.name).substringAfterLast('.', "").lowercase()
        val mime = mimeType?.lowercase().orEmpty()
        if (mime == "application/pdf" || ext == "pdf") return ImportedDocumentKind.Pdf
        if (mime.contains("wordprocessingml") || mime == "application/msword" || ext == "docx") {
            return ImportedDocumentKind.Docx
        }
        if (mime.contains("presentationml") || mime == "application/vnd.ms-powerpoint" || ext == "pptx") {
            return ImportedDocumentKind.Pptx
        }
        if (mime.startsWith("image/") || ext in setOf("png", "jpg", "jpeg", "webp", "bmp", "heic", "heif", "gif")) {
            return ImportedDocumentKind.Image
        }

        val header = ByteArray(8)
        val read = runCatching { file.inputStream().use { it.read(header) } }.getOrDefault(0)
        if (read >= 4 && header[0] == '%'.code.toByte() && header[1] == 'P'.code.toByte() &&
            header[2] == 'D'.code.toByte() && header[3] == 'F'.code.toByte()
        ) {
            return ImportedDocumentKind.Pdf
        }
        if (read >= 2 && header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte()) {
            runCatching {
                ZipFile(file).use { zip ->
                    if (zip.getEntry("word/document.xml") != null) return ImportedDocumentKind.Docx
                    if (zip.getEntry("ppt/presentation.xml") != null) return ImportedDocumentKind.Pptx
                }
            }
        }
        return ImportedDocumentKind.Unknown
    }

    fun parseDocx(
        file: File,
        mediaDirectory: File,
        imageSizeResolver: (File) -> Pair<Int, Int>? = ::defaultImageSize,
    ): ParsedOfficeDocument.WordDocument = DocxOoxmlParser.parse(file, mediaDirectory, imageSizeResolver)

    fun parsePptx(
        file: File,
        mediaDirectory: File,
        imageSizeResolver: (File) -> Pair<Int, Int>? = ::defaultImageSize,
    ): ParsedOfficeDocument.PowerPointDeck = PptxOoxmlParser.parse(file, mediaDirectory, imageSizeResolver)

    /**
     * Produces structured fallback [PageModel] pages without Android PDF Canvas APIs (used by pure-JVM tests
     * or fallback paths). Production Android runtime converts via [parseDocx] + [OfficePdfRenderer].
     */
    fun importDocx(
        file: File,
        mediaDirectory: File,
        imageSizeResolver: (File) -> Pair<Int, Int>? = ::defaultImageSize,
    ): List<PageModel> {
        val parsed = parseDocx(file, mediaDirectory, imageSizeResolver)
        val pages = mutableListOf<PageModel>()
        for (section in parsed.sections) {
            val logicalW = (section.pageWidthPt * PT_TO_MM).coerceAtLeast(100f)
            val logicalH = (section.pageHeightPt * PT_TO_MM).coerceAtLeast(100f)
            val isLandscape = logicalW > logicalH
            val marginX = section.marginLeftPt.coerceIn(20f, 90f) * PT_TO_MM
            val marginTop = section.marginTopPt.coerceIn(20f, 90f) * PT_TO_MM
            val marginBottom = section.marginBottomPt.coerceIn(20f, 90f) * PT_TO_MM
            val contentW = (logicalW - marginX * 2f).coerceAtLeast(40f)
            val groups = mutableListOf<MutableList<EditableObject>>(mutableListOf())
            var cursorY = marginTop

            fun newPage() {
                if (groups.last().isNotEmpty()) groups.add(mutableListOf())
                cursorY = marginTop
            }

            for (block in section.blocks) {
                when (block) {
                    OfficePageBreakBlock -> newPage()
                    is OfficeParagraphBlock -> {
                        val prefix = block.listMarker?.let { "$it " }.orEmpty()
                        val text = (prefix + block.runs.joinToString("") { it.text }).trimEnd()
                        val sp = (block.runs.firstOrNull()?.fontSizePt ?: 11f).coerceIn(8f, 34f)
                        if (text.isEmpty()) {
                            cursorY += 4f
                            if (cursorY > logicalH - marginBottom) newPage()
                        } else {
                            val lineH = (sp * 0.50f).coerceAtLeast(5f)
                            val approxChars = (contentW / (sp * 0.24f)).toInt().coerceAtLeast(16)
                            val lines = text.split('\n').sumOf { line ->
                                kotlin.math.max(1, kotlin.math.ceil(line.length / approxChars.toDouble()).toInt())
                            }
                            val h = (lines * lineH + 4f).coerceAtMost(logicalH - marginTop - marginBottom)
                            if (cursorY + h > logicalH - marginBottom && groups.last().isNotEmpty()) newPage()
                            groups.last().add(
                                TextObject(
                                    text = text,
                                    xMm = marginX + block.leftIndentPt * PT_TO_MM,
                                    yMm = cursorY,
                                    widthMm = (contentW - block.leftIndentPt * PT_TO_MM).coerceAtLeast(24f),
                                    heightMm = h,
                                    fontSizeSp = sp,
                                    alignment = block.alignment.toTextAlignment(),
                                ),
                            )
                            cursorY += h + (block.spaceAfterPt * PT_TO_MM).coerceAtLeast(2f)
                        }
                    }
                    is OfficeImageBlock -> {
                        val wMm = (block.widthPt * PT_TO_MM).coerceIn(14f, contentW)
                        val hMm = (block.heightPt * PT_TO_MM).coerceIn(10f, (logicalH - marginTop - marginBottom) * 0.75f)
                        val dims = imageSizeResolver(block.imageFile) ?: (800 to 600)
                        if (cursorY + hMm > logicalH - marginBottom && groups.last().isNotEmpty()) newPage()
                        groups.last().add(
                            ImageObject(
                                assetPath = block.imageFile.absolutePath,
                                sourceWidth = dims.first.coerceAtLeast(1),
                                sourceHeight = dims.second.coerceAtLeast(1),
                                xMm = marginX + (contentW - wMm) / 2f,
                                yMm = cursorY,
                                widthMm = wMm,
                                heightMm = hMm,
                            ),
                        )
                        cursorY += hMm + 4f
                    }
                    is OfficeTableBlock -> {
                        val tableText = block.rows.joinToString("\n") { row ->
                            row.cells.joinToString(" | ") { cell ->
                                cell.blocks.filterIsInstance<OfficeParagraphBlock>()
                                    .joinToString(" ") { p -> p.runs.joinToString("") { it.text } }
                                    .trim()
                            }.trim()
                        }.trim()
                        if (tableText.isNotEmpty()) {
                            val lines = tableText.lines().size
                            val h = (lines * 6f + 4f).coerceAtMost(logicalH - marginTop - marginBottom)
                            if (cursorY + h > logicalH - marginBottom && groups.last().isNotEmpty()) newPage()
                            groups.last().add(
                                TextObject(
                                    text = tableText,
                                    xMm = marginX,
                                    yMm = cursorY,
                                    widthMm = contentW,
                                    heightMm = h,
                                    fontSizeSp = 11f,
                                ),
                            )
                            cursorY += h + 4f
                        }
                    }
                }
            }
            groups.forEach { rawList ->
                val objs = if (isLandscape) rotatePageObjectsToPortraitA4(rawList, logicalW, logicalH) else rawList.toList()
                pages += PageModel(
                    objects = objs,
                    headerText = section.headerText,
                    footerText = section.footerText,
                )
            }
        }
        return pages.ifEmpty { listOf(PageModel()) }
    }

    fun importPptx(
        file: File,
        mediaDirectory: File,
        imageSizeResolver: (File) -> Pair<Int, Int>? = ::defaultImageSize,
    ): List<PageModel> {
        val deck = parsePptx(file, mediaDirectory, imageSizeResolver)
        return deck.slides.map { slide ->
            val slideW = slide.slideWidthPt * PT_TO_MM
            val slideH = slide.slideHeightPt * PT_TO_MM
            val raw = mutableListOf<EditableObject>()
            slide.elements.forEach { elem ->
                val x = elem.xPt * PT_TO_MM
                val y = elem.yPt * PT_TO_MM
                val w = elem.widthPt * PT_TO_MM
                val h = elem.heightPt * PT_TO_MM
                when (elem) {
                    is SlideShapeElement -> {
                        val txt = elem.paragraphs.joinToString("\n") { p ->
                            val marker = p.listMarker?.let { "$it " }.orEmpty()
                            marker + p.runs.joinToString("") { it.text }
                        }.trim()
                        if (txt.isNotEmpty() && w >= 4f && h >= 4f) {
                            val sp = (elem.paragraphs.firstOrNull()?.runs?.firstOrNull()?.fontSizePt ?: 14f).coerceIn(9f, 34f)
                            raw += TextObject(
                                text = txt,
                                xMm = x,
                                yMm = y,
                                widthMm = w,
                                heightMm = h,
                                fontSizeSp = sp,
                                alignment = elem.paragraphs.firstOrNull()?.alignment?.toTextAlignment() ?: TextAlignment.Start,
                            )
                        }
                    }
                    is SlideImageElement -> {
                        val dims = imageSizeResolver(elem.imageFile) ?: (800 to 600)
                        if (w >= 2f && h >= 2f) {
                            raw += ImageObject(
                                assetPath = elem.imageFile.absolutePath,
                                sourceWidth = dims.first.coerceAtLeast(1),
                                sourceHeight = dims.second.coerceAtLeast(1),
                                xMm = x,
                                yMm = y,
                                widthMm = w,
                                heightMm = h,
                            )
                        }
                    }
                    is SlideTableElement -> {
                        val txt = elem.table.rows.joinToString("\n") { row ->
                            row.cells.joinToString(" | ") { cell ->
                                cell.blocks.filterIsInstance<OfficeParagraphBlock>()
                                    .joinToString(" ") { p -> p.runs.joinToString("") { it.text } }
                                    .trim()
                            }
                        }.trim()
                        if (txt.isNotEmpty() && w >= 4f && h >= 4f) {
                            raw += TextObject(text = txt, xMm = x, yMm = y, widthMm = w, heightMm = h, fontSizeSp = 11f)
                        }
                    }
                }
            }
            val fitted = if (slideW > slideH) {
                rotatePageObjectsToPortraitA4(raw, slideW, slideH)
            } else {
                scalePageObjectsToPortraitA4(raw, slideW, slideH)
            }
            PageModel(objects = fitted)
        }.ifEmpty { listOf(PageModel()) }
    }

    private fun defaultImageSize(file: File): Pair<Int, Int>? =
        runCatching { ImageAssetStore.dimensions(file) }.getOrNull()?.let { it.width to it.height }

    private fun OfficeAlign.toTextAlignment(): TextAlignment = when (this) {
        OfficeAlign.Center -> TextAlignment.Center
        OfficeAlign.End -> TextAlignment.End
        OfficeAlign.Start, OfficeAlign.Justify -> TextAlignment.Start
    }

    private fun scalePageObjectsToPortraitA4(
        objects: List<EditableObject>,
        sourceW: Float,
        sourceH: Float,
    ): List<EditableObject> {
        val scale = min(A4_WIDTH_MM / sourceW.coerceAtLeast(1f), A4_HEIGHT_MM / sourceH.coerceAtLeast(1f))
        val offX = (A4_WIDTH_MM - sourceW * scale) / 2f
        val offY = (A4_HEIGHT_MM - sourceH * scale) / 2f
        return objects.map { obj ->
            when (obj) {
                is ImageObject -> obj.copy(
                    xMm = offX + obj.xMm * scale,
                    yMm = offY + obj.yMm * scale,
                    widthMm = (obj.widthMm * scale).coerceAtLeast(4f),
                    heightMm = (obj.heightMm * scale).coerceAtLeast(4f),
                )
                is TextObject -> obj.copy(
                    xMm = offX + obj.xMm * scale,
                    yMm = offY + obj.yMm * scale,
                    widthMm = (obj.widthMm * scale).coerceAtLeast(8f),
                    heightMm = (obj.heightMm * scale).coerceAtLeast(6f),
                    fontSizeSp = (obj.fontSizeSp * scale).coerceIn(8f, 36f),
                )
                is HideAreaObject -> obj.copy(
                    xMm = offX + obj.xMm * scale,
                    yMm = offY + obj.yMm * scale,
                    widthMm = (obj.widthMm * scale).coerceAtLeast(6f),
                    heightMm = (obj.heightMm * scale).coerceAtLeast(6f),
                )
            }
        }
    }

    internal fun rotatePageObjectsToPortraitA4(
        objects: List<EditableObject>,
        sourceW: Float,
        sourceH: Float,
    ): List<EditableObject> {
        val scale = min(A4_HEIGHT_MM / sourceW.coerceAtLeast(1f), A4_WIDTH_MM / sourceH.coerceAtLeast(1f))
        val srcCenterX = sourceW / 2f
        val srcCenterY = sourceH / 2f
        val dstCenterX = A4_WIDTH_MM / 2f
        val dstCenterY = A4_HEIGHT_MM / 2f

        return objects.map { obj ->
            val objCenterX = obj.xMm + obj.widthMm / 2f
            val objCenterY = obj.yMm + obj.heightMm / 2f
            val dx = (objCenterX - srcCenterX) * scale
            val dy = (objCenterY - srcCenterY) * scale
            val newCenterX = dstCenterX - dy
            val newCenterY = dstCenterY + dx
            val w = (obj.widthMm * scale).coerceAtLeast(4f)
            val h = (obj.heightMm * scale).coerceAtLeast(4f)
            val x = newCenterX - w / 2f
            val y = newCenterY - h / 2f
            when (obj) {
                is ImageObject -> obj.copy(
                    xMm = x, yMm = y, widthMm = w, heightMm = h,
                    rotationDegrees = obj.rotationDegrees + 90f,
                )
                is TextObject -> obj.copy(
                    xMm = x, yMm = y, widthMm = w, heightMm = h,
                    rotationDegrees = obj.rotationDegrees + 90f,
                    fontSizeSp = (obj.fontSizeSp * scale).coerceIn(8f, 36f),
                )
                is HideAreaObject -> obj.copy(
                    xMm = x, yMm = y, widthMm = w, heightMm = h,
                    rotationDegrees = obj.rotationDegrees + 90f,
                )
            }
        }
    }
}

internal object OoxmlXml {
    fun parseZipXml(zip: ZipFile, path: String): Document? {
        val normalized = path.trimStart('/')
        val entry = zip.getEntry(normalized) ?: return null
        return zip.getInputStream(entry).use { input ->
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            }
            factory.newDocumentBuilder().parse(input)
        }
    }

    fun parseRelationships(zip: ZipFile, relsPath: String, baseDir: String): Map<String, String> {
        val doc = parseZipXml(zip, relsPath) ?: return emptyMap()
        val map = linkedMapOf<String, String>()
        doc.documentElement.childElements().filter { it.localOrTagName() == "Relationship" }.forEach { el ->
            val id = el.getAttribute("Id")
            val target = el.getAttribute("Target")
            val targetMode = el.getAttribute("TargetMode")
            if (id.isNotBlank() && target.isNotBlank() &&
                !targetMode.equals("External", ignoreCase = true) &&
                !target.startsWith("http", ignoreCase = true)
            ) {
                map[id] = resolveZipRelativePath(baseDir, target)
            }
        }
        return map
    }

    fun parseRelationshipTargetsByType(zip: ZipFile, relsPath: String, baseDir: String): Map<String, List<String>> {
        val doc = parseZipXml(zip, relsPath) ?: return emptyMap()
        val map = linkedMapOf<String, MutableList<String>>()
        doc.documentElement.childElements().filter { it.localOrTagName() == "Relationship" }.forEach { el ->
            val type = el.getAttribute("Type")
            val target = el.getAttribute("Target")
            val targetMode = el.getAttribute("TargetMode")
            if (type.isNotBlank() && target.isNotBlank() &&
                !targetMode.equals("External", ignoreCase = true) &&
                !target.startsWith("http", ignoreCase = true)
            ) {
                val resolved = resolveZipRelativePath(baseDir, target)
                map.getOrPut(type) { mutableListOf() }.add(resolved)
            }
        }
        return map
    }

    fun resolveZipRelativePath(baseDir: String, target: String): String {
        if (target.startsWith("/")) return target.trimStart('/')
        val parts = baseDir.split('/').filter { it.isNotEmpty() } + target.split('/').filter { it.isNotEmpty() }
        val normalized = mutableListOf<String>()
        for (p in parts) {
            when (p) {
                "." -> Unit
                ".." -> if (normalized.isNotEmpty()) normalized.removeAt(normalized.lastIndex)
                else -> normalized += p
            }
        }
        return normalized.joinToString("/")
    }

    fun extractZipMedia(
        zip: ZipFile,
        entryPath: String,
        mediaDirectory: File,
        cache: MutableMap<String, File>,
    ): File? {
        cache[entryPath]?.let { if (it.isFile) return it }
        val entry = zip.getEntry(entryPath.trimStart('/')) ?: return null
        val ext = entryPath.substringAfterLast('.', "").lowercase()
        // Android BitmapFactory natively supports png/jpg/webp/gif/bmp; skip unsupported wmf/emf gracefully.
        if (ext in setOf("wmf", "emf")) return null
        if (!mediaDirectory.exists() && !mediaDirectory.mkdirs()) return null
        val out = File(mediaDirectory, "${UUID.randomUUID()}.image")
        return try {
            zip.getInputStream(entry).use { input ->
                FileOutputStream(out).use { fos -> input.copyTo(fos) }
            }
            cache[entryPath] = out
            out
        } catch (_: Exception) {
            out.delete()
            null
        }
    }

    fun parseHexColor(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val clean = raw.trim().removePrefix("#")
        if (clean.equals("auto", ignoreCase = true) || clean.equals("none", ignoreCase = true)) return null
        val parsed = clean.toLongOrNull(16) ?: return null
        return when (clean.length) {
            6 -> (0xFF000000L or parsed).toInt()
            8 -> parsed.toInt()
            else -> null
        }
    }

    fun formatCounter(value: Int, format: String): String {
        val n = value.coerceAtLeast(1)
        return when (format.lowercase()) {
            "lowerletter" -> (('a'.code + (n - 1) % 26).toChar()).toString()
            "upperletter" -> (('A'.code + (n - 1) % 26).toChar()).toString()
            "lowerroman" -> toRoman(n).lowercase()
            "upperroman" -> toRoman(n)
            else -> n.toString()
        }
    }

    fun normalizeBulletGlyph(raw: String?, level: Int): String {
        val fallback = when (level % 3) {
            0 -> "•"
            1 -> "◦"
            else -> "▪"
        }
        if (raw.isNullOrBlank()) return fallback
        val trimmed = raw.trim()
        val first = trimmed.firstOrNull() ?: return fallback
        // Map Wingdings/Symbol private-use glyphs to standard Unicode bullets.
        return if (first.code in 0xF000..0xF8FF) fallback else trimmed
    }

    private fun toRoman(num: Int): String {
        val values = intArrayOf(1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1)
        val symbols = arrayOf("M", "CM", "D", "CD", "C", "XC", "L", "XL", "X", "IX", "V", "IV", "I")
        var rem = num.coerceAtMost(3999)
        val sb = StringBuilder()
        for (i in values.indices) {
            while (rem >= values[i]) {
                rem -= values[i]
                sb.append(symbols[i])
            }
        }
        return sb.toString()
    }
}

internal fun Element.localOrTagName(): String =
    localName ?: tagName.substringAfter(':')

internal fun Element.childElements(): List<Element> {
    val list = mutableListOf<Element>()
    var cur: Node? = firstChild
    while (cur != null) {
        if (cur is Element) list += cur
        cur = cur.nextSibling
    }
    return list
}

internal fun Element.firstChildElement(local: String): Element? =
    childElements().firstOrNull { it.localOrTagName() == local }

internal fun Element.attrAny(name: String): String? {
    val exact = getAttribute(name)
    if (exact.isNotBlank()) return exact
    val attrs = attributes
    for (i in 0 until attrs.length) {
        val item = attrs.item(i)
        val attrLocal = item.localName ?: item.nodeName.substringAfter(':')
        if (attrLocal == name) return item.nodeValue
    }
    return null
}

internal fun Element.ooXmlToggle(name: String): Boolean? {
    val el = firstChildElement(name) ?: return null
    val valAttr = el.attrAny("val")?.lowercase() ?: return true
    return valAttr != "0" && valAttr != "false" && valAttr != "off"
}
