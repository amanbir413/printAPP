package com.tonerprint

import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import java.util.zip.ZipFile
import kotlin.math.max

/**
 * Full-featured OOXML Word (.docx) parser preserving styles inheritance, bullet/numbered lists,
 * run formatting, tables with column widths/borders/shading, content controls, headers/footers,
 * section orientation, and embedded images.
 */
internal object DocxOoxmlParser {
    private data class ResolvedRunStyle(
        val fontSizePt: Float = 11f,
        val bold: Boolean = false,
        val italic: Boolean = false,
        val underline: Boolean = false,
        val strike: Boolean = false,
        val monospace: Boolean = false,
        val colorArgb: Int = 0xFF1A1A1A.toInt(),
    )

    private data class ResolvedParaStyle(
        val alignment: OfficeAlign = OfficeAlign.Start,
        val spaceBeforePt: Float = 0f,
        val spaceAfterPt: Float = 4f,
        val lineSpacingMult: Float = 1.15f,
        val leftIndentPt: Float = 0f,
        val firstLineIndentPt: Float = 0f,
        val numId: String? = null,
        val ilvl: Int = 0,
        val backgroundArgb: Int? = null,
        val bottomBorderArgb: Int? = null,
        val runDefaults: ResolvedRunStyle = ResolvedRunStyle(),
    )

    private data class NumLevelDef(
        val format: String,
        val text: String,
        val start: Int,
        val indentPt: Float,
    )

    private class StyleCatalog(
        val defaultRun: ResolvedRunStyle,
        val defaultPara: ResolvedParaStyle,
        private val rawStyles: Map<String, Element>,
        private val styleNames: Map<String, String>,
    ) {
        fun resolveParagraphStyle(styleId: String?): ResolvedParaStyle {
            if (styleId.isNullOrBlank()) return defaultPara
            val chain = collectStyleChain(styleId)
            var current = defaultPara
            var hasExplicitSize = false
            for (styleEl in chain) {
                val pPr = styleEl.firstChildElement("pPr")
                val rPr = styleEl.firstChildElement("rPr")
                current = applyParagraphProps(current, pPr)
                if (rPr?.firstChildElement("sz") != null) hasExplicitSize = true
                current = current.copy(runDefaults = applyRunProps(current.runDefaults, rPr))
            }
            if (!hasExplicitSize) {
                val hint = (styleId + " " + (styleNames[styleId].orEmpty())).lowercase()
                val inferred = when {
                    hint.contains("title") && !hint.contains("sub") -> 24f to true
                    hint.contains("subtitle") -> 14f to false
                    hint.contains("heading 1") || hint.contains("heading1") || hint == "h1" -> 18f to true
                    hint.contains("heading 2") || hint.contains("heading2") || hint == "h2" -> 15f to true
                    hint.contains("heading 3") || hint.contains("heading3") || hint == "h3" -> 13f to true
                    else -> null
                }
                if (inferred != null) {
                    current = current.copy(
                        runDefaults = current.runDefaults.copy(
                            fontSizePt = inferred.first,
                            bold = current.runDefaults.bold || inferred.second,
                        ),
                    )
                }
            }
            return current
        }

        fun resolveRunStyle(styleId: String?, base: ResolvedRunStyle): ResolvedRunStyle {
            if (styleId.isNullOrBlank()) return base
            val chain = collectStyleChain(styleId)
            var current = base
            for (styleEl in chain) {
                current = applyRunProps(current, styleEl.firstChildElement("rPr"))
            }
            return current
        }

        private fun collectStyleChain(styleId: String): List<Element> {
            val list = mutableListOf<Element>()
            val visited = hashSetOf<String>()
            var curId: String? = styleId
            while (curId != null && visited.add(curId) && list.size < 10) {
                val el = rawStyles[curId] ?: break
                list += el
                curId = el.firstChildElement("basedOn")?.attrAny("val")
            }
            return list.asReversed()
        }
    }

    private class NumberingState(
        private val numToAbstract: Map<String, String>,
        private val abstractLevels: Map<String, Map<Int, NumLevelDef>>,
        private val overrides: Map<Pair<String, Int>, Int>,
    ) {
        private val counters = hashMapOf<Pair<String, Int>, Int>()

        fun nextMarker(numId: String?, ilvl: Int): Pair<String, Float>? {
            if (numId.isNullOrBlank() || numId == "0") return null
            val absId = numToAbstract[numId] ?: return "•" to (18f * (ilvl + 1))
            val lvlDef = abstractLevels[absId]?.get(ilvl) ?: NumLevelDef("bullet", "•", 1, 18f * (ilvl + 1))
            // Reset deeper sub-levels when advancing a level.
            counters.keys.removeAll { it.first == numId && it.second > ilvl }
            val key = numId to ilvl
            val next = if (key in counters) {
                counters.getValue(key) + 1
            } else {
                overrides[key] ?: lvlDef.start
            }
            counters[key] = next

            val marker = if (lvlDef.format.equals("bullet", ignoreCase = true) || lvlDef.format.equals("none", ignoreCase = true)) {
                OoxmlXml.normalizeBulletGlyph(lvlDef.text, ilvl)
            } else {
                val formatted = OoxmlXml.formatCounter(next, lvlDef.format)
                val template = lvlDef.text
                if (template.contains('%')) {
                    var out = template
                    for (l in 0..8) {
                        val valAtLevel = if (l == ilvl) next else (counters[numId to l] ?: 1)
                        val fmt = abstractLevels[absId]?.get(l)?.format ?: "decimal"
                        out = out.replace("%${l + 1}", OoxmlXml.formatCounter(valAtLevel, fmt))
                    }
                    out
                } else {
                    "$formatted."
                }
            }
            return marker to lvlDef.indentPt
        }
    }

    private data class SectionGeometry(
        val pageWidthPt: Float = 595.28f,
        val pageHeightPt: Float = 841.89f,
        val marginLeftPt: Float = 54f,
        val marginTopPt: Float = 54f,
        val marginRightPt: Float = 54f,
        val marginBottomPt: Float = 54f,
        val headerRelId: String? = null,
        val footerRelId: String? = null,
    )

    fun parse(
        file: File,
        mediaDirectory: File,
        imageSizeResolver: (File) -> Pair<Int, Int>?,
    ): ParsedOfficeDocument.WordDocument {
        ZipFile(file).use { zip ->
            val docXml = OoxmlXml.parseZipXml(zip, "word/document.xml")
                ?: throw IllegalArgumentException("Invalid DOCX: missing word/document.xml")
            val rels = OoxmlXml.parseRelationships(zip, "word/_rels/document.xml.rels", baseDir = "word")
            val styles = parseStyleCatalog(OoxmlXml.parseZipXml(zip, "word/styles.xml"))
            val numbering = parseNumbering(OoxmlXml.parseZipXml(zip, "word/numbering.xml"))
            val extractedMedia = linkedMapOf<String, File>()

            val body = docXml.documentElement.firstChildElement("body") ?: docXml.documentElement
            val bodySectPr = body.firstChildElement("sectPr")
            val defaultGeom = bodySectPr?.let(::parseSectionGeometry) ?: SectionGeometry()

            val sections = mutableListOf<OfficeSection>()
            var currentBlocks = mutableListOf<OfficeBlock>()
            var sectionEndGeom = defaultGeom

            fun flushSection(geom: SectionGeometry) {
                if (currentBlocks.isEmpty()) return
                val header = geom.headerRelId?.let { rels[it] }?.let { extractHeaderFooterText(zip, it) }.orEmpty()
                val footer = geom.footerRelId?.let { rels[it] }?.let { extractHeaderFooterText(zip, it) }.orEmpty()
                sections += OfficeSection(
                    pageWidthPt = geom.pageWidthPt,
                    pageHeightPt = geom.pageHeightPt,
                    marginLeftPt = geom.marginLeftPt,
                    marginTopPt = geom.marginTopPt,
                    marginRightPt = geom.marginRightPt,
                    marginBottomPt = geom.marginBottomPt,
                    headerText = header,
                    footerText = footer,
                    blocks = currentBlocks.toList(),
                )
                currentBlocks = mutableListOf()
            }

            fun extractImageFile(relId: String): File? {
                val entry = rels[relId] ?: return null
                return OoxmlXml.extractZipMedia(zip, entry, mediaDirectory, extractedMedia)
            }

            val topLevelNodes = collectFlowElements(body)
            for (node in topLevelNodes) {
                when (node.localOrTagName()) {
                    "p" -> {
                        val parsed = parseParagraph(
                            p = node,
                            styles = styles,
                            numbering = numbering,
                            imageExtractor = ::extractImageFile,
                            imageSizeResolver = imageSizeResolver,
                            defaultContentWidthPt = defaultGeom.pageWidthPt - defaultGeom.marginLeftPt - defaultGeom.marginRightPt,
                        )
                        if (parsed.pageBreakBefore && currentBlocks.isNotEmpty()) {
                            currentBlocks += OfficePageBreakBlock
                        }
                        currentBlocks.addAll(parsed.blocks)
                        if (parsed.pageBreakAfter) {
                            currentBlocks += OfficePageBreakBlock
                        }
                        if (parsed.sectPr != null) {
                            val secGeom = parseSectionGeometry(parsed.sectPr)
                            flushSection(secGeom)
                        }
                    }
                    "tbl" -> {
                        val table = parseTable(
                            tbl = node,
                            styles = styles,
                            numbering = numbering,
                            imageExtractor = ::extractImageFile,
                            imageSizeResolver = imageSizeResolver,
                            defaultContentWidthPt = defaultGeom.pageWidthPt - defaultGeom.marginLeftPt - defaultGeom.marginRightPt,
                        )
                        if (table != null) currentBlocks += table
                    }
                }
            }
            flushSection(sectionEndGeom)

            if (sections.isEmpty()) {
                sections += OfficeSection(
                    pageWidthPt = defaultGeom.pageWidthPt,
                    pageHeightPt = defaultGeom.pageHeightPt,
                    marginLeftPt = defaultGeom.marginLeftPt,
                    marginTopPt = defaultGeom.marginTopPt,
                    marginRightPt = defaultGeom.marginRightPt,
                    marginBottomPt = defaultGeom.marginBottomPt,
                    blocks = listOf(OfficeParagraphBlock(emptyList())),
                )
            }
            return ParsedOfficeDocument.WordDocument(sections, extractedMedia.values.toList())
        }
    }

    private data class ParsedParagraphResult(
        val blocks: List<OfficeBlock>,
        val pageBreakBefore: Boolean,
        val pageBreakAfter: Boolean,
        val sectPr: Element?,
    )

    private fun collectFlowElements(container: Element): List<Element> {
        val out = mutableListOf<Element>()
        for (child in container.childElements()) {
            when (child.localOrTagName()) {
                "p", "tbl" -> out += child
                "sdt" -> child.firstChildElement("sdtContent")?.let { out += collectFlowElements(it) }
                "ins", "smartTag", "customXml" -> out += collectFlowElements(child)
                "AlternateContent" -> {
                    val branch = child.firstChildElement("Choice") ?: child.firstChildElement("Fallback")
                    if (branch != null) out += collectFlowElements(branch)
                }
            }
        }
        return out
    }

    private fun parseParagraph(
        p: Element,
        styles: StyleCatalog,
        numbering: NumberingState,
        imageExtractor: (String) -> File?,
        imageSizeResolver: (File) -> Pair<Int, Int>?,
        defaultContentWidthPt: Float,
    ): ParsedParagraphResult {
        val pPr = p.firstChildElement("pPr")
        val styleId = pPr?.firstChildElement("pStyle")?.attrAny("val")
        var paraStyle = applyParagraphProps(styles.resolveParagraphStyle(styleId), pPr)
        paraStyle = paraStyle.copy(runDefaults = applyRunProps(paraStyle.runDefaults, pPr?.firstChildElement("rPr")))

        val numMarker = numbering.nextMarker(paraStyle.numId, paraStyle.ilvl)
        val effectiveLeftIndent = if (numMarker != null) {
            max(paraStyle.leftIndentPt, numMarker.second)
        } else {
            paraStyle.leftIndentPt
        }

        val pageBreakBefore = pPr?.ooXmlToggle("pageBreakBefore") == true
        val sectPr = pPr?.firstChildElement("sectPr")
        val keepWithNext = pPr?.ooXmlToggle("keepNext") == true

        val runs = mutableListOf<OfficeTextRun>()
        val extraBlocks = mutableListOf<OfficeBlock>()
        var pageBreakAfter = false
        var insideFieldCode = false

        fun handleAlternateContent(ac: Element, onChild: (Element) -> Unit) {
            val branch = ac.firstChildElement("Choice") ?: ac.firstChildElement("Fallback") ?: return
            onChild(branch)
        }

        fun walkInline(el: Element) {
            when (el.localOrTagName()) {
                "pPr", "del", "moveFrom", "rPrChange", "pPrChange", "instrText", "delText" -> Unit
                "AlternateContent" -> handleAlternateContent(el, ::walkInline)
                "Choice", "Fallback", "hyperlink", "ins", "smartTag", "customXml", "fldSimple", "sdt", "sdtContent" -> {
                    el.childElements().forEach(::walkInline)
                }
                "r" -> {
                    val rStyleId = el.firstChildElement("rPr")?.firstChildElement("rStyle")?.attrAny("val")
                    val runStyleBase = styles.resolveRunStyle(rStyleId, paraStyle.runDefaults)
                    val runStyle = applyRunProps(runStyleBase, el.firstChildElement("rPr"))
                    var sup = false
                    var sub = false
                    val vert = el.firstChildElement("rPr")?.firstChildElement("vertAlign")?.attrAny("val")?.lowercase()
                    if (vert == "superscript") sup = true
                    if (vert == "subscript") sub = true
                    val highlight = parseHighlightColor(el.firstChildElement("rPr")?.firstChildElement("highlight")?.attrAny("val"))

                    fun walkRunChild(rChild: Element) {
                        when (rChild.localOrTagName()) {
                            "fldChar" -> {
                                when (rChild.attrAny("fldCharType")?.lowercase()) {
                                    "begin" -> insideFieldCode = true
                                    "separate" -> insideFieldCode = false
                                    "end" -> insideFieldCode = false
                                }
                            }
                            "t" -> if (!insideFieldCode) {
                                val text = rChild.textContent.orEmpty()
                                if (text.isNotEmpty()) {
                                    appendMergedRun(
                                        runs,
                                        OfficeTextRun(
                                            text = text,
                                            fontSizePt = runStyle.fontSizePt,
                                            bold = runStyle.bold,
                                            italic = runStyle.italic,
                                            underline = runStyle.underline,
                                            strike = runStyle.strike,
                                            superscript = sup,
                                            subscript = sub,
                                            monospace = runStyle.monospace,
                                            colorArgb = runStyle.colorArgb,
                                            highlightArgb = highlight,
                                        ),
                                    )
                                }
                            }
                            "tab" -> if (!insideFieldCode) {
                                appendMergedRun(runs, OfficeTextRun("    ", fontSizePt = runStyle.fontSizePt))
                            }
                            "br", "cr" -> {
                                val brType = rChild.attrAny("type")?.lowercase()
                                if (brType == "page") {
                                    pageBreakAfter = true
                                } else {
                                    appendMergedRun(runs, OfficeTextRun("\n", fontSizePt = runStyle.fontSizePt))
                                }
                            }
                            "sym" -> if (!insideFieldCode) {
                                val charHex = rChild.attrAny("char")
                                val glyph = charHex?.toIntOrNull(16)?.let { code ->
                                    if (code in 0xF000..0xF8FF) "•" else code.toChar().toString()
                                } ?: "•"
                                appendMergedRun(runs, OfficeTextRun(glyph, fontSizePt = runStyle.fontSizePt))
                            }
                            "drawing", "pict" -> {
                                extractDrawingContents(
                                    container = rChild,
                                    styles = styles,
                                    numbering = numbering,
                                    imageExtractor = imageExtractor,
                                    imageSizeResolver = imageSizeResolver,
                                    defaultContentWidthPt = defaultContentWidthPt,
                                    alignment = paraStyle.alignment,
                                    out = extraBlocks,
                                )
                            }
                            "AlternateContent" -> handleAlternateContent(rChild) { branch ->
                                branch.childElements().forEach(::walkRunChild)
                            }
                        }
                    }

                    el.childElements().forEach(::walkRunChild)
                }
            }
        }

        p.childElements().forEach(::walkInline)

        val blocks = mutableListOf<OfficeBlock>()
        val hasText = runs.any { it.text.isNotEmpty() }
        if (hasText || extraBlocks.isEmpty() || numMarker != null || paraStyle.bottomBorderArgb != null) {
            blocks += OfficeParagraphBlock(
                runs = runs,
                alignment = paraStyle.alignment,
                spaceBeforePt = paraStyle.spaceBeforePt,
                spaceAfterPt = paraStyle.spaceAfterPt,
                lineSpacingMult = paraStyle.lineSpacingMult,
                leftIndentPt = effectiveLeftIndent,
                firstLineIndentPt = if (numMarker != null) -14f else paraStyle.firstLineIndentPt,
                listMarker = numMarker?.first,
                backgroundArgb = paraStyle.backgroundArgb,
                bottomBorderArgb = paraStyle.bottomBorderArgb,
                keepWithNext = keepWithNext,
            )
        }
        blocks.addAll(extraBlocks)

        return ParsedParagraphResult(
            blocks = blocks,
            pageBreakBefore = pageBreakBefore,
            pageBreakAfter = pageBreakAfter,
            sectPr = sectPr,
        )
    }

    private fun extractDrawingContents(
        container: Element,
        styles: StyleCatalog,
        numbering: NumberingState,
        imageExtractor: (String) -> File?,
        imageSizeResolver: (File) -> Pair<Int, Int>?,
        defaultContentWidthPt: Float,
        alignment: OfficeAlign,
        out: MutableList<OfficeBlock>,
    ) {
        var extentWidthPt: Float? = null
        var extentHeightPt: Float? = null
        val collectedTextBoxes = mutableListOf<Element>()
        val collectedRelIds = mutableListOf<String>()

        fun scan(el: Element) {
            when (el.localOrTagName()) {
                "Fallback" -> return
                "extent" -> {
                    val cx = el.attrAny("cx")?.toFloatOrNull()
                    val cy = el.attrAny("cy")?.toFloatOrNull()
                    if (cx != null && cx > 0f && extentWidthPt == null) {
                        extentWidthPt = cx / OfficeDocumentImporter.EMU_PER_PT
                    }
                    if (cy != null && cy > 0f && extentHeightPt == null) {
                        extentHeightPt = cy / OfficeDocumentImporter.EMU_PER_PT
                    }
                }
                "blip" -> {
                    val rid = el.attrAny("embed") ?: el.attrAny("link")
                    if (!rid.isNullOrBlank()) collectedRelIds += rid
                }
                "imagedata" -> {
                    val rid = el.attrAny("id")
                    if (!rid.isNullOrBlank()) collectedRelIds += rid
                }
                "txbxContent" -> {
                    collectedTextBoxes += el
                    return // Inner paragraphs will be processed directly.
                }
            }
            el.childElements().forEach(::scan)
        }
        scan(container)

        if (collectedTextBoxes.isNotEmpty()) {
            collectedTextBoxes.forEach { txbx ->
                for (child in collectFlowElements(txbx)) {
                    if (child.localOrTagName() == "p") {
                        out += parseParagraph(child, styles, numbering, imageExtractor, imageSizeResolver, defaultContentWidthPt).blocks
                    } else if (child.localOrTagName() == "tbl") {
                        parseTable(child, styles, numbering, imageExtractor, imageSizeResolver, defaultContentWidthPt)?.let(out::add)
                    }
                }
            }
        } else {
            collectedRelIds.distinct().forEach { rid ->
                val imgFile = imageExtractor(rid) ?: return@forEach
                val dims = imageSizeResolver(imgFile) ?: (800 to 600)
                val aspect = dims.first.coerceAtLeast(1).toFloat() / dims.second.coerceAtLeast(1)
                val targetW = (extentWidthPt ?: defaultContentWidthPt * 0.8f).coerceIn(24f, defaultContentWidthPt)
                val targetH = (extentHeightPt ?: (targetW / aspect)).coerceAtLeast(18f)
                out += OfficeImageBlock(
                    imageFile = imgFile,
                    widthPt = targetW,
                    heightPt = targetH,
                    alignment = alignment,
                )
            }
        }
    }

    private fun parseTable(
        tbl: Element,
        styles: StyleCatalog,
        numbering: NumberingState,
        imageExtractor: (String) -> File?,
        imageSizeResolver: (File) -> Pair<Int, Int>?,
        defaultContentWidthPt: Float,
    ): OfficeTableBlock? {
        val gridCols = tbl.firstChildElement("tblGrid")
            ?.childElements()
            ?.filter { it.localOrTagName() == "gridCol" }
            ?.mapNotNull { it.attrAny("w")?.toFloatOrNull() }
            .orEmpty()

        val tblPr = tbl.firstChildElement("tblPr")
        val tblBorders = tblPr?.firstChildElement("tblBorders")
        val defaultBorderColor = tblBorders?.let { borders ->
            listOf("insideH", "insideV", "top", "left")
                .firstNotNullOfOrNull { name -> borders.firstChildElement(name)?.attrAny("color")?.let(OoxmlXml::parseHexColor) }
        } ?: 0xFFB8BFC9.toInt()
        val hasBorders = tblBorders == null || tblBorders.childElements().any {
            it.attrAny("val")?.lowercase() !in setOf("none", "nil")
        }

        val rows = collectTableRows(tbl)
        if (rows.isEmpty()) return null

        val maxCols = max(
            gridCols.size,
            rows.maxOfOrNull { tr ->
                tr.childElements().filter { it.localOrTagName() == "tc" }.sumOf { tc ->
                    tc.firstChildElement("tcPr")?.firstChildElement("gridSpan")?.attrAny("val")?.toIntOrNull()?.coerceAtLeast(1) ?: 1
                }
            } ?: 1,
        ).coerceAtLeast(1)

        val columnWeights = if (gridCols.size == maxCols && gridCols.sum() > 0f) {
            gridCols.map { it.coerceAtLeast(240f) }
        } else {
            List(maxCols) { 1f }
        }
        val totalWeight = columnWeights.sum().coerceAtLeast(1f)

        val parsedRows = rows.mapNotNull { tr ->
            val trPr = tr.firstChildElement("trPr")
            val isHeader = trPr?.firstChildElement("tblHeader") != null
            val tcList = tr.childElements().filter { it.localOrTagName() == "tc" }
            if (tcList.isEmpty()) return@mapNotNull null

            var colCursor = 0
            val cells = tcList.map { tc ->
                val tcPr = tc.firstChildElement("tcPr")
                val span = tcPr?.firstChildElement("gridSpan")?.attrAny("val")?.toIntOrNull()?.coerceIn(1, maxCols - colCursor) ?: 1
                val cellWeight = columnWeights.subList(colCursor, (colCursor + span).coerceAtMost(maxCols)).sum()
                colCursor += span
                val cellContentWidthPt = (defaultContentWidthPt * (cellWeight / totalWeight) - 10f).coerceAtLeast(28f)

                val vMerge = tcPr?.firstChildElement("vMerge")
                val isMergedContinuation = vMerge != null && (vMerge.attrAny("val")?.lowercase() != "restart")

                val cellBg = tcPr?.firstChildElement("shd")?.attrAny("fill")?.let(OoxmlXml::parseHexColor)
                val vAlign = when (tcPr?.firstChildElement("vAlign")?.attrAny("val")?.lowercase()) {
                    "center" -> OfficeVAlign.Center
                    "bottom" -> OfficeVAlign.Bottom
                    else -> OfficeVAlign.Top
                }

                val cellBlocks = if (isMergedContinuation) {
                    emptyList()
                } else {
                    collectFlowElements(tc).flatMap { blockEl ->
                        when (blockEl.localOrTagName()) {
                            "p" -> parseParagraph(blockEl, styles, numbering, imageExtractor, imageSizeResolver, cellContentWidthPt).blocks
                            "tbl" -> listOfNotNull(parseTable(blockEl, styles, numbering, imageExtractor, imageSizeResolver, cellContentWidthPt))
                            else -> emptyList()
                        }
                    }
                }
                OfficeTableCell(
                    blocks = cellBlocks,
                    colSpan = span,
                    widthWeight = cellWeight,
                    backgroundArgb = cellBg,
                    borderColorArgb = defaultBorderColor,
                    borderWidthPt = if (hasBorders) 0.6f else 0f,
                    vAlign = vAlign,
                )
            }
            OfficeTableRow(cells = cells, isHeader = isHeader)
        }
        if (parsedRows.isEmpty()) return null
        return OfficeTableBlock(columnWeights = columnWeights, rows = parsedRows)
    }

    private fun collectTableRows(tbl: Element): List<Element> {
        val out = mutableListOf<Element>()
        for (child in tbl.childElements()) {
            when (child.localOrTagName()) {
                "tr" -> out += child
                "sdt" -> child.firstChildElement("sdtContent")?.let { sc -> out += sc.childElements().filter { it.localOrTagName() == "tr" } }
                "ins" -> out += child.childElements().filter { it.localOrTagName() == "tr" }
            }
        }
        return out
    }

    private fun appendMergedRun(target: MutableList<OfficeTextRun>, run: OfficeTextRun) {
        val prev = target.lastOrNull()
        if (prev != null &&
            prev.fontSizePt == run.fontSizePt &&
            prev.bold == run.bold &&
            prev.italic == run.italic &&
            prev.underline == run.underline &&
            prev.strike == run.strike &&
            prev.superscript == run.superscript &&
            prev.subscript == run.subscript &&
            prev.monospace == run.monospace &&
            prev.colorArgb == run.colorArgb &&
            prev.highlightArgb == run.highlightArgb
        ) {
            target[target.lastIndex] = prev.copy(text = prev.text + run.text)
        } else {
            target += run
        }
    }

    private fun parseStyleCatalog(doc: Document?): StyleCatalog {
        if (doc == null) return StyleCatalog(ResolvedRunStyle(), ResolvedParaStyle(), emptyMap(), emptyMap())
        val root = doc.documentElement
        val defaults = root.firstChildElement("docDefaults")
        val defRPr = defaults?.firstChildElement("rPrDefault")?.firstChildElement("rPr")
        val defPPr = defaults?.firstChildElement("pPrDefault")?.firstChildElement("pPr")
        val defaultRun = applyRunProps(ResolvedRunStyle(), defRPr)
        val defaultPara = applyParagraphProps(ResolvedParaStyle(runDefaults = defaultRun), defPPr)

        val styles = linkedMapOf<String, Element>()
        val names = linkedMapOf<String, String>()
        root.childElements().filter { it.localOrTagName() == "style" }.forEach { styleEl ->
            val id = styleEl.attrAny("styleId")
            if (!id.isNullOrBlank()) {
                styles[id] = styleEl
                styleEl.firstChildElement("name")?.attrAny("val")?.let { names[id] = it }
            }
        }
        return StyleCatalog(defaultRun, defaultPara, styles, names)
    }

    private fun parseNumbering(doc: Document?): NumberingState {
        if (doc == null) return NumberingState(emptyMap(), emptyMap(), emptyMap())
        val root = doc.documentElement
        val abstractLevels = linkedMapOf<String, Map<Int, NumLevelDef>>()
        val numToAbstract = linkedMapOf<String, String>()
        val overrides = linkedMapOf<Pair<String, Int>, Int>()

        root.childElements().filter { it.localOrTagName() == "abstractNum" }.forEach { absEl ->
            val absId = absEl.attrAny("abstractNumId") ?: return@forEach
            val lvls = linkedMapOf<Int, NumLevelDef>()
            absEl.childElements().filter { it.localOrTagName() == "lvl" }.forEach { lvlEl ->
                val ilvl = lvlEl.attrAny("ilvl")?.toIntOrNull() ?: return@forEach
                val fmt = lvlEl.firstChildElement("numFmt")?.attrAny("val") ?: "bullet"
                val txt = lvlEl.firstChildElement("lvlText")?.attrAny("val") ?: "•"
                val start = lvlEl.firstChildElement("start")?.attrAny("val")?.toIntOrNull() ?: 1
                val leftTwips = lvlEl.firstChildElement("pPr")?.firstChildElement("ind")?.attrAny("left")?.toFloatOrNull()
                    ?: lvlEl.firstChildElement("pPr")?.firstChildElement("ind")?.attrAny("start")?.toFloatOrNull()
                    ?: (720f * (ilvl + 1))
                lvls[ilvl] = NumLevelDef(fmt, txt, start, (leftTwips / OfficeDocumentImporter.TWIPS_PER_PT).coerceIn(14f, 180f))
            }
            abstractLevels[absId] = lvls
        }

        root.childElements().filter { it.localOrTagName() == "num" }.forEach { numEl ->
            val numId = numEl.attrAny("numId") ?: return@forEach
            val absId = numEl.firstChildElement("abstractNumId")?.attrAny("val") ?: return@forEach
            numToAbstract[numId] = absId
            numEl.childElements().filter { it.localOrTagName() == "lvlOverride" }.forEach { ov ->
                val ilvl = ov.attrAny("ilvl")?.toIntOrNull() ?: return@forEach
                ov.firstChildElement("startOverride")?.attrAny("val")?.toIntOrNull()?.let { start ->
                    overrides[numId to ilvl] = start
                }
            }
        }
        return NumberingState(numToAbstract, abstractLevels, overrides)
    }

    private fun parseSectionGeometry(sectPr: Element): SectionGeometry {
        val pgSz = sectPr.firstChildElement("pgSz")
        val rawW = (pgSz?.attrAny("w")?.toFloatOrNull() ?: 11906f) / OfficeDocumentImporter.TWIPS_PER_PT
        val rawH = (pgSz?.attrAny("h")?.toFloatOrNull() ?: 16838f) / OfficeDocumentImporter.TWIPS_PER_PT
        val landscape = pgSz?.attrAny("orient")?.equals("landscape", ignoreCase = true) == true || rawW > rawH
        val width = if (landscape) max(rawW, rawH) else minOf(rawW, rawH).takeIf { rawW <= rawH } ?: rawW
        val height = if (landscape) minOf(rawW, rawH) else rawH

        val pgMar = sectPr.firstChildElement("pgMar")
        val left = ((pgMar?.attrAny("left")?.toFloatOrNull() ?: 1134f) / OfficeDocumentImporter.TWIPS_PER_PT).coerceIn(18f, 110f)
        val right = ((pgMar?.attrAny("right")?.toFloatOrNull() ?: 1134f) / OfficeDocumentImporter.TWIPS_PER_PT).coerceIn(18f, 110f)
        val top = ((pgMar?.attrAny("top")?.toFloatOrNull() ?: 1134f) / OfficeDocumentImporter.TWIPS_PER_PT).coerceIn(18f, 110f)
        val bottom = ((pgMar?.attrAny("bottom")?.toFloatOrNull() ?: 1134f) / OfficeDocumentImporter.TWIPS_PER_PT).coerceIn(18f, 110f)

        val headerRef = sectPr.childElements().firstOrNull {
            it.localOrTagName() == "headerReference" && (it.attrAny("type") == "default" || it.attrAny("type").isNullOrBlank())
        } ?: sectPr.firstChildElement("headerReference")
        val footerRef = sectPr.childElements().firstOrNull {
            it.localOrTagName() == "footerReference" && (it.attrAny("type") == "default" || it.attrAny("type").isNullOrBlank())
        } ?: sectPr.firstChildElement("footerReference")

        return SectionGeometry(
            pageWidthPt = width.coerceIn(200f, 1600f),
            pageHeightPt = height.coerceIn(200f, 1600f),
            marginLeftPt = left,
            marginTopPt = top,
            marginRightPt = right,
            marginBottomPt = bottom,
            headerRelId = headerRef?.attrAny("id"),
            footerRelId = footerRef?.attrAny("id"),
        )
    }

    private fun extractHeaderFooterText(zip: ZipFile, path: String): String {
        val doc = OoxmlXml.parseZipXml(zip, path) ?: return ""
        val lines = collectFlowElements(doc.documentElement)
            .filter { it.localOrTagName() == "p" }
            .mapNotNull { p ->
                val sb = StringBuilder()
                for (r in p.childElements().filter { it.localOrTagName() == "r" }) {
                    r.childElements().filter { it.localOrTagName() == "t" }.forEach { sb.append(it.textContent.orEmpty()) }
                }
                sb.toString().trim().takeIf { it.isNotEmpty() }
            }
        return lines.joinToString(" · ").take(120)
    }

    private fun applyParagraphProps(base: ResolvedParaStyle, pPr: Element?): ResolvedParaStyle {
        if (pPr == null) return base
        var next = base
        pPr.firstChildElement("jc")?.attrAny("val")?.lowercase()?.let { jc ->
            val align = when (jc) {
                "center" -> OfficeAlign.Center
                "right", "end" -> OfficeAlign.End
                "both", "distribute" -> OfficeAlign.Justify
                else -> OfficeAlign.Start
            }
            next = next.copy(alignment = align)
        }
        pPr.firstChildElement("spacing")?.let { sp ->
            val before = sp.attrAny("before")?.toFloatOrNull()?.let { it / OfficeDocumentImporter.TWIPS_PER_PT }
            val after = sp.attrAny("after")?.toFloatOrNull()?.let { it / OfficeDocumentImporter.TWIPS_PER_PT }
            val line = sp.attrAny("line")?.toFloatOrNull()
            val rule = sp.attrAny("lineRule")?.lowercase()
            val mult = if (line != null && (rule == null || rule == "auto")) {
                (line / 240f).coerceIn(0.95f, 2.2f)
            } else {
                next.lineSpacingMult
            }
            next = next.copy(
                spaceBeforePt = before ?: next.spaceBeforePt,
                spaceAfterPt = after ?: next.spaceAfterPt,
                lineSpacingMult = mult,
            )
        }
        pPr.firstChildElement("ind")?.let { ind ->
            val left = (ind.attrAny("left") ?: ind.attrAny("start"))?.toFloatOrNull()?.div(OfficeDocumentImporter.TWIPS_PER_PT)
            val firstLine = ind.attrAny("firstLine")?.toFloatOrNull()?.div(OfficeDocumentImporter.TWIPS_PER_PT)
            val hanging = ind.attrAny("hanging")?.toFloatOrNull()?.div(OfficeDocumentImporter.TWIPS_PER_PT)
            next = next.copy(
                leftIndentPt = left ?: next.leftIndentPt,
                firstLineIndentPt = when {
                    hanging != null -> -hanging
                    firstLine != null -> firstLine
                    else -> next.firstLineIndentPt
                },
            )
        }
        pPr.firstChildElement("numPr")?.let { numPr ->
            val numId = numPr.firstChildElement("numId")?.attrAny("val")
            val ilvl = numPr.firstChildElement("ilvl")?.attrAny("val")?.toIntOrNull() ?: next.ilvl
            if (!numId.isNullOrBlank()) {
                next = next.copy(numId = numId, ilvl = ilvl)
            }
        }
        pPr.firstChildElement("shd")?.attrAny("fill")?.let(OoxmlXml::parseHexColor)?.let { bg ->
            next = next.copy(backgroundArgb = bg)
        }
        pPr.firstChildElement("pBdr")?.firstChildElement("bottom")?.let { bottom ->
            val valStr = bottom.attrAny("val")?.lowercase()
            if (valStr != "none" && valStr != "nil") {
                val color = OoxmlXml.parseHexColor(bottom.attrAny("color")) ?: 0xFF94A3B8.toInt()
                next = next.copy(bottomBorderArgb = color)
            }
        }
        return next
    }

    private fun applyRunProps(base: ResolvedRunStyle, rPr: Element?): ResolvedRunStyle {
        if (rPr == null) return base
        var next = base
        (rPr.firstChildElement("sz") ?: rPr.firstChildElement("szCs"))?.attrAny("val")?.toFloatOrNull()?.let { hp ->
            if (hp > 0f) next = next.copy(fontSizePt = (hp / 2f).coerceIn(6f, 72f))
        }
        rPr.ooXmlToggle("b")?.let { next = next.copy(bold = it) }
        rPr.ooXmlToggle("i")?.let { next = next.copy(italic = it) }
        rPr.ooXmlToggle("strike")?.let { next = next.copy(strike = it) }
        rPr.firstChildElement("u")?.attrAny("val")?.let { u ->
            next = next.copy(underline = !u.equals("none", ignoreCase = true))
        }
        rPr.firstChildElement("color")?.attrAny("val")?.let(OoxmlXml::parseHexColor)?.let { c ->
            next = next.copy(colorArgb = c)
        }
        rPr.firstChildElement("rFonts")?.let { fonts ->
            val name = (fonts.attrAny("ascii") ?: fonts.attrAny("hAnsi") ?: "").lowercase()
            if (name.contains("courier") || name.contains("consolas") || name.contains("mono") || name.contains("menlo")) {
                next = next.copy(monospace = true)
            }
        }
        return next
    }

    private fun parseHighlightColor(name: String?): Int? = when (name?.lowercase()) {
        "yellow" -> 0xFFFFF59D.toInt()
        "green" -> 0xFFC8E6C9.toInt()
        "cyan" -> 0xFFB2EBF2.toInt()
        "magenta", "pink" -> 0xFFF8BBD0.toInt()
        "lightgray", "darkyellow" -> 0xFFE5E7EB.toInt()
        else -> null
    }
}
