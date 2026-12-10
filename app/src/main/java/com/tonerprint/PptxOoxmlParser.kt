package com.tonerprint

import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import java.util.zip.ZipFile
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * High-fidelity OOXML PowerPoint (.pptx) parser supporting themes, slide masters, slide layouts,
 * placeholder geometry/style inheritance, grouped shapes, tables, bullets, and embedded images.
 */
internal object PptxOoxmlParser {
    private data class XfrmPt(
        val xPt: Float,
        val yPt: Float,
        val wPt: Float,
        val hPt: Float,
        val rotDeg: Float = 0f,
        val flipH: Boolean = false,
        val flipV: Boolean = false,
    )

    private data class LevelStyle(
        val fontSizePt: Float? = null,
        val bold: Boolean? = null,
        val italic: Boolean? = null,
        val colorArgb: Int? = null,
        val alignment: OfficeAlign? = null,
        val marginLeftPt: Float? = null,
        val indentPt: Float? = null,
        val spaceBeforePt: Float? = null,
        val spaceAfterPt: Float? = null,
        val bulletNone: Boolean? = null,
        val bulletChar: String? = null,
        val autoNumType: String? = null,
    )

    private data class PlaceholderTemplate(
        val type: String?,
        val idx: String?,
        val xfrm: XfrmPt?,
        val spPr: Element?,
        val levelStyles: Map<Int, LevelStyle>,
    )

    private data class ParsedContainerTemplates(
        val bgColorArgb: Int?,
        val bgImageFile: File?,
        val showMasterSp: Boolean,
        val placeholders: List<PlaceholderTemplate>,
        val backgroundElements: List<SlideElement>,
        val titleStyles: Map<Int, LevelStyle> = emptyMap(),
        val bodyStyles: Map<Int, LevelStyle> = emptyMap(),
        val otherStyles: Map<Int, LevelStyle> = emptyMap(),
        val clrMap: Map<String, String> = DEFAULT_CLR_MAP,
    )

    private val DEFAULT_THEME_COLORS = mapOf(
        "dk1" to 0xFF000000.toInt(),
        "lt1" to 0xFFFFFFFF.toInt(),
        "dk2" to 0xFF1F497D.toInt(),
        "lt2" to 0xFFEEECE1.toInt(),
        "accent1" to 0xFF4F81BD.toInt(),
        "accent2" to 0xFFC0504D.toInt(),
        "accent3" to 0xFF9BBB59.toInt(),
        "accent4" to 0xFF8064A2.toInt(),
        "accent5" to 0xFF4BACC6.toInt(),
        "accent6" to 0xFFF79646.toInt(),
        "hlink" to 0xFF0000FF.toInt(),
        "folhlink" to 0xFF800080.toInt(),
    )

    private val DEFAULT_CLR_MAP = mapOf(
        "bg1" to "lt1",
        "tx1" to "dk1",
        "bg2" to "lt2",
        "tx2" to "dk2",
        "accent1" to "accent1",
        "accent2" to "accent2",
        "accent3" to "accent3",
        "accent4" to "accent4",
        "accent5" to "accent5",
        "accent6" to "accent6",
        "hlink" to "hlink",
        "folhlink" to "folhlink",
    )

    fun parse(
        file: File,
        mediaDirectory: File,
        imageSizeResolver: (File) -> Pair<Int, Int>?,
    ): ParsedOfficeDocument.PowerPointDeck {
        ZipFile(file).use { zip ->
            val presentationXml = OoxmlXml.parseZipXml(zip, "ppt/presentation.xml")
                ?: throw IllegalArgumentException("Invalid PPTX: missing ppt/presentation.xml")
            val presRels = OoxmlXml.parseRelationships(zip, "ppt/_rels/presentation.xml.rels", baseDir = "ppt")
            val sldSz = presentationXml.documentElement.firstChildElement("sldSz")
            val slideW = ((sldSz?.attrAny("cx")?.toFloatOrNull() ?: 12192000f) / OfficeDocumentImporter.EMU_PER_PT).coerceIn(200f, 1600f)
            val slideH = ((sldSz?.attrAny("cy")?.toFloatOrNull() ?: 6858000f) / OfficeDocumentImporter.EMU_PER_PT).coerceIn(150f, 1600f)

            val defaultTheme = loadDefaultThemeColors(zip)
            val extractedMedia = linkedMapOf<String, File>()
            val slidePaths = resolveSlidePaths(zip, presentationXml, presRels)
            require(slidePaths.isNotEmpty()) { "This presentation has no slides." }

            val masterCache = hashMapOf<String, ParsedContainerTemplates>()
            val layoutCache = hashMapOf<String, Pair<ParsedContainerTemplates, String?>>()

            fun loadMaster(masterPath: String): ParsedContainerTemplates = masterCache.getOrPut(masterPath) {
                val masterXml = OoxmlXml.parseZipXml(zip, masterPath)
                val masterDir = masterPath.substringBeforeLast('/')
                val masterName = masterPath.substringAfterLast('/')
                val masterRels = OoxmlXml.parseRelationships(zip, "$masterDir/_rels/$masterName.rels", baseDir = masterDir)
                val masterRelTypes = OoxmlXml.parseRelationshipTargetsByType(zip, "$masterDir/_rels/$masterName.rels", baseDir = masterDir)
                val themePath = masterRelTypes.entries.firstOrNull { it.key.endsWith("/theme") }?.value?.firstOrNull()
                val themePalette = themePath?.let { parseThemeColors(OoxmlXml.parseZipXml(zip, it)) } ?: defaultTheme
                val clrMap = parseClrMap(masterXml)
                parseContainerTemplate(
                    doc = masterXml,
                    zip = zip,
                    rels = masterRels,
                    mediaDirectory = mediaDirectory,
                    extractedMedia = extractedMedia,
                    themeColors = themePalette,
                    clrMap = clrMap,
                    includeTxStyles = true,
                    layoutTemplate = null,
                    masterTemplate = null,
                )
            }

            fun loadLayout(layoutPath: String): Pair<ParsedContainerTemplates, ParsedContainerTemplates?> =
                layoutCache.getOrPut(layoutPath) {
                    val layoutXml = OoxmlXml.parseZipXml(zip, layoutPath)
                    val layoutDir = layoutPath.substringBeforeLast('/')
                    val layoutName = layoutPath.substringAfterLast('/')
                    val layoutRels = OoxmlXml.parseRelationships(zip, "$layoutDir/_rels/$layoutName.rels", baseDir = layoutDir)
                    val layoutRelTypes = OoxmlXml.parseRelationshipTargetsByType(zip, "$layoutDir/_rels/$layoutName.rels", baseDir = layoutDir)
                    val masterPath = layoutRelTypes.entries.firstOrNull { it.key.endsWith("/slideMaster") }?.value?.firstOrNull()
                    val master = masterPath?.let { loadMaster(it) }
                    val themePalette = masterPath?.let { mp ->
                        val mDir = mp.substringBeforeLast('/')
                        val mName = mp.substringAfterLast('/')
                        val mTypes = OoxmlXml.parseRelationshipTargetsByType(zip, "$mDir/_rels/$mName.rels", baseDir = mDir)
                        mTypes.entries.firstOrNull { it.key.endsWith("/theme") }?.value?.firstOrNull()
                            ?.let { parseThemeColors(OoxmlXml.parseZipXml(zip, it)) }
                    } ?: defaultTheme
                    val parsed = parseContainerTemplate(
                        doc = layoutXml,
                        zip = zip,
                        rels = layoutRels,
                        mediaDirectory = mediaDirectory,
                        extractedMedia = extractedMedia,
                        themeColors = themePalette,
                        clrMap = master?.clrMap ?: DEFAULT_CLR_MAP,
                        includeTxStyles = false,
                        layoutTemplate = null,
                        masterTemplate = master,
                    )
                    parsed to masterPath
                }.let { (layoutParsed, masterPath) -> layoutParsed to masterPath?.let(::loadMaster) }

            val slides = slidePaths.mapIndexedNotNull { slideIdx, slidePath ->
                val slideXml = OoxmlXml.parseZipXml(zip, slidePath) ?: return@mapIndexedNotNull null
                val slideDir = slidePath.substringBeforeLast('/')
                val slideName = slidePath.substringAfterLast('/')
                val slideRels = OoxmlXml.parseRelationships(zip, "$slideDir/_rels/$slideName.rels", baseDir = slideDir)
                val slideRelTypes = OoxmlXml.parseRelationshipTargetsByType(zip, "$slideDir/_rels/$slideName.rels", baseDir = slideDir)
                val layoutPath = slideRelTypes.entries.firstOrNull { it.key.endsWith("/slideLayout") }?.value?.firstOrNull()
                val (layoutTemplate, masterTemplate) = layoutPath?.let(::loadLayout) ?: (null to null)

                val clrMap = masterTemplate?.clrMap ?: DEFAULT_CLR_MAP
                val slideTheme = defaultTheme
                val root = slideXml.documentElement
                val cSld = root.firstChildElement("cSld")
                val slideShowMaster = root.attrAny("showMasterSp") != "0"

                val (slideBgColor, slideBgImg) = parseBackground(
                    cSld = cSld,
                    zip = zip,
                    rels = slideRels,
                    mediaDirectory = mediaDirectory,
                    extractedMedia = extractedMedia,
                    themeColors = slideTheme,
                    clrMap = clrMap,
                )
                val bgColor = slideBgColor ?: layoutTemplate?.bgColorArgb ?: masterTemplate?.bgColorArgb ?: 0xFFFFFFFF.toInt()
                val bgImage = slideBgImg ?: layoutTemplate?.bgImageFile ?: masterTemplate?.bgImageFile

                val elements = mutableListOf<SlideElement>()
                if (slideShowMaster) {
                    if (layoutTemplate?.showMasterSp != false) {
                        masterTemplate?.backgroundElements?.let(elements::addAll)
                    }
                    layoutTemplate?.backgroundElements?.let(elements::addAll)
                }

                val spTree = cSld?.firstChildElement("spTree")
                if (spTree != null) {
                    collectElements(
                        container = spTree,
                        zip = zip,
                        rels = slideRels,
                        mediaDirectory = mediaDirectory,
                        extractedMedia = extractedMedia,
                        themeColors = slideTheme,
                        clrMap = clrMap,
                        layout = layoutTemplate,
                        master = masterTemplate,
                        slideNumber1Based = slideIdx + 1,
                        offsetXPt = 0f,
                        offsetYPt = 0f,
                        scaleX = 1f,
                        scaleY = 1f,
                        skipPlaceholders = false,
                        out = elements,
                    )
                }

                OfficeSlide(
                    slideWidthPt = slideW,
                    slideHeightPt = slideH,
                    backgroundArgb = bgColor,
                    backgroundImage = bgImage,
                    elements = elements,
                )
            }

            return ParsedOfficeDocument.PowerPointDeck(slides, extractedMedia.values.toList())
        }
    }

    private fun resolveSlidePaths(zip: ZipFile, presentationXml: Document, presRels: Map<String, String>): List<String> {
        val ordered = mutableListOf<String>()
        val sldIdLst = presentationXml.documentElement.firstChildElement("sldIdLst")
        if (sldIdLst != null) {
            sldIdLst.childElements().filter { it.localOrTagName() == "sldId" }.forEach { sldId ->
                val rid = sldId.attrAny("id")
                val target = rid?.let { presRels[it] }
                if (!target.isNullOrBlank() && zip.getEntry(target) != null) {
                    ordered += target
                }
            }
        }
        if (ordered.isNotEmpty()) return ordered

        val regex = Regex("""^ppt/slides/slide(\d+)\.xml$""")
        return zip.entries().asSequence()
            .map { it.name }
            .mapNotNull { name -> regex.matchEntire(name)?.let { name to it.groupValues[1].toInt() } }
            .sortedBy { it.second }
            .map { it.first }
            .toList()
    }

    private fun parseContainerTemplate(
        doc: Document?,
        zip: ZipFile,
        rels: Map<String, String>,
        mediaDirectory: File,
        extractedMedia: MutableMap<String, File>,
        themeColors: Map<String, Int>,
        clrMap: Map<String, String>,
        includeTxStyles: Boolean,
        layoutTemplate: ParsedContainerTemplates?,
        masterTemplate: ParsedContainerTemplates?,
    ): ParsedContainerTemplates {
        if (doc == null) {
            return ParsedContainerTemplates(null, null, true, emptyList(), emptyList(), clrMap = clrMap)
        }
        val root = doc.documentElement
        val cSld = root.firstChildElement("cSld")
        val showMaster = root.attrAny("showMasterSp") != "0"
        val (bgColor, bgImg) = parseBackground(cSld, zip, rels, mediaDirectory, extractedMedia, themeColors, clrMap)

        val placeholders = mutableListOf<PlaceholderTemplate>()
        val decorative = mutableListOf<SlideElement>()
        val spTree = cSld?.firstChildElement("spTree")
        if (spTree != null) {
            for (child in spTree.childElements()) {
                val ph = placeholderInfo(child)
                if (ph != null) {
                    val xfrm = parseXfrmPt(child.firstChildElement("spPr")?.firstChildElement("xfrm"))
                    val lvlStyles = parseLstStyle(child.firstChildElement("txBody")?.firstChildElement("lstStyle"), themeColors, clrMap)
                    placeholders += PlaceholderTemplate(
                        type = ph.first,
                        idx = ph.second,
                        xfrm = xfrm,
                        spPr = child.firstChildElement("spPr"),
                        levelStyles = lvlStyles,
                    )
                }
            }
            collectElements(
                container = spTree,
                zip = zip,
                rels = rels,
                mediaDirectory = mediaDirectory,
                extractedMedia = extractedMedia,
                themeColors = themeColors,
                clrMap = clrMap,
                layout = layoutTemplate,
                master = masterTemplate,
                slideNumber1Based = 0,
                offsetXPt = 0f,
                offsetYPt = 0f,
                scaleX = 1f,
                scaleY = 1f,
                skipPlaceholders = true,
                out = decorative,
            )
        }

        val txStyles = if (includeTxStyles) root.firstChildElement("txStyles") else null
        return ParsedContainerTemplates(
            bgColorArgb = bgColor,
            bgImageFile = bgImg,
            showMasterSp = showMaster,
            placeholders = placeholders,
            backgroundElements = decorative,
            titleStyles = parseLstStyle(txStyles?.firstChildElement("titleStyle"), themeColors, clrMap),
            bodyStyles = parseLstStyle(txStyles?.firstChildElement("bodyStyle"), themeColors, clrMap),
            otherStyles = parseLstStyle(txStyles?.firstChildElement("otherStyle"), themeColors, clrMap),
            clrMap = clrMap,
        )
    }

    private fun collectElements(
        container: Element,
        zip: ZipFile,
        rels: Map<String, String>,
        mediaDirectory: File,
        extractedMedia: MutableMap<String, File>,
        themeColors: Map<String, Int>,
        clrMap: Map<String, String>,
        layout: ParsedContainerTemplates?,
        master: ParsedContainerTemplates?,
        slideNumber1Based: Int,
        offsetXPt: Float,
        offsetYPt: Float,
        scaleX: Float,
        scaleY: Float,
        skipPlaceholders: Boolean,
        out: MutableList<SlideElement>,
    ) {
        for (child in container.childElements()) {
            when (child.localOrTagName()) {
                "AlternateContent" -> {
                    val branch = child.firstChildElement("Choice") ?: child.firstChildElement("Fallback")
                    if (branch != null) {
                        collectElements(
                            branch, zip, rels, mediaDirectory, extractedMedia,
                            themeColors, clrMap, layout, master, slideNumber1Based,
                            offsetXPt, offsetYPt, scaleX, scaleY, skipPlaceholders, out,
                        )
                    }
                }
                "sp", "cxnSp" -> {
                    val ph = placeholderInfo(child)
                    if (skipPlaceholders && ph != null) continue
                    val element = parseShapeElement(
                        sp = child,
                        isConnector = child.localOrTagName() == "cxnSp",
                        ph = ph,
                        themeColors = themeColors,
                        clrMap = clrMap,
                        layout = layout,
                        master = master,
                        slideNumber1Based = slideNumber1Based,
                        offsetXPt = offsetXPt,
                        offsetYPt = offsetYPt,
                        scaleX = scaleX,
                        scaleY = scaleY,
                    )
                    if (element != null) out += element
                }
                "pic" -> {
                    val ph = placeholderInfo(child)
                    if (skipPlaceholders && ph != null) continue
                    val layoutPh = ph?.let { findPlaceholder(layout, it.first, it.second) }
                    val masterPh = ph?.let { findPlaceholder(master, it.first, it.second) }
                    val localXfrm = parseXfrmPt(child.firstChildElement("spPr")?.firstChildElement("xfrm"))
                        ?: layoutPh?.xfrm ?: masterPh?.xfrm ?: continue
                    val mapped = mapXfrm(localXfrm, offsetXPt, offsetYPt, scaleX, scaleY)
                    if (mapped.wPt < 2f || mapped.hPt < 2f) continue

                    val blipFill = child.firstChildElement("blipFill")
                    val blip = blipFill?.firstChildElement("blip")
                    val rid = blip?.attrAny("embed") ?: blip?.attrAny("link") ?: continue
                    val entryPath = rels[rid] ?: continue
                    val extracted = OoxmlXml.extractZipMedia(zip, entryPath, mediaDirectory, extractedMedia) ?: continue
                    val srcRect = blipFill?.firstChildElement("srcRect")
                    val cropL = (srcRect?.attrAny("l")?.toFloatOrNull()?.div(100000f) ?: 0f).coerceIn(0f, 0.9f)
                    val cropT = (srcRect?.attrAny("t")?.toFloatOrNull()?.div(100000f) ?: 0f).coerceIn(0f, 0.9f)
                    val cropR = 1f - (srcRect?.attrAny("r")?.toFloatOrNull()?.div(100000f) ?: 0f).coerceIn(0f, 0.9f)
                    val cropB = 1f - (srcRect?.attrAny("b")?.toFloatOrNull()?.div(100000f) ?: 0f).coerceIn(0f, 0.9f)

                    out += SlideImageElement(
                        xPt = mapped.xPt,
                        yPt = mapped.yPt,
                        widthPt = mapped.wPt,
                        heightPt = mapped.hPt,
                        rotationDeg = mapped.rotDeg,
                        imageFile = extracted,
                        cropLeft = cropL,
                        cropTop = cropT,
                        cropRight = cropR.coerceAtLeast(cropL + 0.01f),
                        cropBottom = cropB.coerceAtLeast(cropT + 0.01f),
                    )
                }
                "graphicFrame" -> {
                    val xfrm = parseXfrmPt(child.firstChildElement("xfrm")) ?: continue
                    val mapped = mapXfrm(xfrm, offsetXPt, offsetYPt, scaleX, scaleY)
                    val tbl = findDescendantElement(child, "tbl") ?: continue
                    val tableBlock = parseSlideTable(tbl, mapped.wPt, themeColors, clrMap) ?: continue
                    out += SlideTableElement(
                        xPt = mapped.xPt,
                        yPt = mapped.yPt,
                        widthPt = mapped.wPt,
                        heightPt = mapped.hPt,
                        rotationDeg = mapped.rotDeg,
                        table = tableBlock,
                    )
                }
                "grpSp" -> {
                    val xfrmEl = child.firstChildElement("grpSpPr")?.firstChildElement("xfrm")
                    val grpBounds = parseXfrmPt(xfrmEl)
                    val chOff = xfrmEl?.firstChildElement("chOff")
                    val chExt = xfrmEl?.firstChildElement("chExt")
                    val chX = (chOff?.attrAny("x")?.toFloatOrNull() ?: 0f) / OfficeDocumentImporter.EMU_PER_PT
                    val chY = (chOff?.attrAny("y")?.toFloatOrNull() ?: 0f) / OfficeDocumentImporter.EMU_PER_PT
                    val chW = ((chExt?.attrAny("cx")?.toFloatOrNull() ?: 0f) / OfficeDocumentImporter.EMU_PER_PT)
                    val chH = ((chExt?.attrAny("cy")?.toFloatOrNull() ?: 0f) / OfficeDocumentImporter.EMU_PER_PT)

                    val childScaleX = if (grpBounds != null && chW > 1e-4f) scaleX * (grpBounds.wPt / chW) else scaleX
                    val childScaleY = if (grpBounds != null && chH > 1e-4f) scaleY * (grpBounds.hPt / chH) else scaleY
                    val nextOffX = if (grpBounds != null) offsetXPt + grpBounds.xPt * scaleX - chX * childScaleX else offsetXPt
                    val nextOffY = if (grpBounds != null) offsetYPt + grpBounds.yPt * scaleY - chY * childScaleY else offsetYPt

                    collectElements(
                        container = child,
                        zip = zip,
                        rels = rels,
                        mediaDirectory = mediaDirectory,
                        extractedMedia = extractedMedia,
                        themeColors = themeColors,
                        clrMap = clrMap,
                        layout = layout,
                        master = master,
                        slideNumber1Based = slideNumber1Based,
                        offsetXPt = nextOffX,
                        offsetYPt = nextOffY,
                        scaleX = childScaleX,
                        scaleY = childScaleY,
                        skipPlaceholders = skipPlaceholders,
                        out = out,
                    )
                }
            }
        }
    }

    private fun parseShapeElement(
        sp: Element,
        isConnector: Boolean,
        ph: Pair<String?, String?>?,
        themeColors: Map<String, Int>,
        clrMap: Map<String, String>,
        layout: ParsedContainerTemplates?,
        master: ParsedContainerTemplates?,
        slideNumber1Based: Int,
        offsetXPt: Float,
        offsetYPt: Float,
        scaleX: Float,
        scaleY: Float,
    ): SlideShapeElement? {
        val spPr = sp.firstChildElement("spPr")
        val layoutPh = ph?.let { findPlaceholder(layout, it.first, it.second) }
        val masterPh = ph?.let { findPlaceholder(master, it.first, it.second) }

        val localXfrm = parseXfrmPt(spPr?.firstChildElement("xfrm"))
            ?: layoutPh?.xfrm ?: masterPh?.xfrm ?: return null
        val bounds = mapXfrm(localXfrm, offsetXPt, offsetYPt, scaleX, scaleY)
        if (bounds.wPt < 2f && bounds.hPt < 2f) return null

        val geomName = (spPr?.firstChildElement("prstGeom")
            ?: layoutPh?.spPr?.firstChildElement("prstGeom")
            ?: masterPh?.spPr?.firstChildElement("prstGeom"))?.attrAny("prst")?.lowercase()
        val kind = when {
            isConnector || geomName == "line" -> SlideShapeKind.Line
            geomName == "ellipse" -> SlideShapeKind.Ellipse
            geomName == "roundrect" -> SlideShapeKind.RoundRect
            else -> SlideShapeKind.Rect
        }

        val fillArgb = resolveShapeFill(spPr, themeColors, clrMap)
            ?: resolveShapeFill(layoutPh?.spPr, themeColors, clrMap)
            ?: resolveShapeFill(masterPh?.spPr, themeColors, clrMap)
            ?: sp.firstChildElement("style")?.firstChildElement("fillRef")?.let { fillRef ->
                val idx = fillRef.attrAny("idx")?.toIntOrNull() ?: 0
                if (idx > 0) resolveDrawingColor(fillRef, themeColors, clrMap) else null
            }

        val (strokeArgb, strokeW) = resolveShapeStroke(spPr, themeColors, clrMap)
            ?: resolveShapeStroke(layoutPh?.spPr, themeColors, clrMap)
            ?: resolveShapeStroke(masterPh?.spPr, themeColors, clrMap)
            ?: (null to 0.75f)

        val txBody = sp.firstChildElement("txBody")
        val bodyPr = txBody?.firstChildElement("bodyPr")
        val vAlign = when (bodyPr?.attrAny("anchor")?.lowercase()) {
            "ctr" -> OfficeVAlign.Center
            "b" -> OfficeVAlign.Bottom
            else -> OfficeVAlign.Top
        }
        val insetL = (bodyPr?.attrAny("lIns")?.toFloatOrNull()?.div(OfficeDocumentImporter.EMU_PER_PT) ?: 6f).coerceIn(0f, 30f)
        val insetT = (bodyPr?.attrAny("tIns")?.toFloatOrNull()?.div(OfficeDocumentImporter.EMU_PER_PT) ?: 3.5f).coerceIn(0f, 30f)
        val insetR = (bodyPr?.attrAny("rIns")?.toFloatOrNull()?.div(OfficeDocumentImporter.EMU_PER_PT) ?: 6f).coerceIn(0f, 30f)
        val insetB = (bodyPr?.attrAny("bIns")?.toFloatOrNull()?.div(OfficeDocumentImporter.EMU_PER_PT) ?: 3.5f).coerceIn(0f, 30f)
        val fontScale = (bodyPr?.firstChildElement("normAutofit")?.attrAny("fontScale")?.toFloatOrNull()?.div(1000f) ?: 100f)
            .coerceIn(35f, 100f)

        val paragraphs = if (txBody != null) {
            parseDrawingParagraphs(
                txBody = txBody,
                phType = ph?.first,
                layoutPh = layoutPh,
                masterPh = masterPh,
                master = master,
                themeColors = themeColors,
                clrMap = clrMap,
                slideNumber1Based = slideNumber1Based,
                isPlaceholder = ph != null,
                shapeFillArgb = fillArgb,
            )
        } else {
            emptyList()
        }

        val hasVisibleText = paragraphs.any { p -> p.runs.any { it.text.isNotBlank() } }
        if (!hasVisibleText && fillArgb == null && strokeArgb == null) {
            return null
        }

        return SlideShapeElement(
            xPt = bounds.xPt,
            yPt = bounds.yPt,
            widthPt = bounds.wPt,
            heightPt = bounds.hPt,
            rotationDeg = bounds.rotDeg,
            kind = kind,
            fillArgb = fillArgb,
            strokeArgb = strokeArgb,
            strokeWidthPt = strokeW,
            paragraphs = paragraphs,
            vAlign = vAlign,
            insetLeftPt = insetL,
            insetTopPt = insetT,
            insetRightPt = insetR,
            insetBottomPt = insetB,
            fontScalePercent = fontScale,
        )
    }

    private fun parseDrawingParagraphs(
        txBody: Element,
        phType: String?,
        layoutPh: PlaceholderTemplate?,
        masterPh: PlaceholderTemplate?,
        master: ParsedContainerTemplates?,
        themeColors: Map<String, Int>,
        clrMap: Map<String, String>,
        slideNumber1Based: Int,
        isPlaceholder: Boolean,
        shapeFillArgb: Int?,
    ): List<OfficeParagraphBlock> {
        val shapeLst = parseLstStyle(txBody.firstChildElement("lstStyle"), themeColors, clrMap)
        val masterTxStyles = when (phType?.lowercase()) {
            "title", "ctrtitle" -> master?.titleStyles.orEmpty()
            "body", "subtitle", "obj" -> master?.bodyStyles.orEmpty()
            else -> if (phType != null) master?.otherStyles.orEmpty() else emptyMap()
        }

        val paragraphs = txBody.childElements().filter { it.localOrTagName() == "p" }
        val autoNumCounters = IntArray(10)
        val result = mutableListOf<OfficeParagraphBlock>()

        val baseRoleFontPt = when (phType?.lowercase()) {
            "title", "ctrtitle" -> 32f
            "subtitle" -> 20f
            "ftr", "sldnum", "dt" -> 11f
            else -> 18f
        }
        val baseRoleAlign = if (phType?.lowercase() in setOf("ctrtitle", "subtitle")) OfficeAlign.Center else OfficeAlign.Start
        val defaultTextColor = if (shapeFillArgb != null && luminance(shapeFillArgb) < 110) {
            0xFFFFFFFF.toInt()
        } else {
            0xFF1A1A1A.toInt()
        }

        for (p in paragraphs) {
            val pPr = p.firstChildElement("pPr")
            val lvl = (pPr?.attrAny("lvl")?.toIntOrNull() ?: 0).coerceIn(0, 8)
            val pStyle = parseParagraphLevelStyle(pPr, themeColors, clrMap)

            val merged = mergeLevelStyles(
                listOfNotNull(
                    LevelStyle(fontSizePt = baseRoleFontPt, bold = phType?.lowercase() in setOf("title", "ctrtitle"), alignment = baseRoleAlign),
                    masterTxStyles[lvl],
                    masterPh?.levelStyles?.get(lvl),
                    layoutPh?.levelStyles?.get(lvl),
                    shapeLst[lvl],
                    pStyle,
                ),
            )

            val bulletMarker = when {
                merged.bulletNone == true -> null
                merged.autoNumType != null -> {
                    for (k in lvl + 1 until autoNumCounters.size) autoNumCounters[k] = 0
                    autoNumCounters[lvl] += 1
                    OoxmlXml.formatCounter(autoNumCounters[lvl], merged.autoNumType) + "."
                }
                merged.bulletChar != null -> merged.bulletChar
                else -> null
            }

            val defFontPt = (merged.fontSizePt ?: baseRoleFontPt).coerceIn(6f, 96f)
            val defBold = merged.bold == true
            val defItalic = merged.italic == true
            val defColor = merged.colorArgb ?: defaultTextColor
            val leftIndent = (merged.marginLeftPt ?: (if (bulletMarker != null) (lvl + 1) * 14f else 0f)).coerceIn(0f, 180f)
            val firstIndent = merged.indentPt ?: if (bulletMarker != null) -12f else 0f

            val runs = mutableListOf<OfficeTextRun>()
            for (el in p.childElements()) {
                when (el.localOrTagName()) {
                    "r", "fld" -> {
                        val isSlideNumField = el.localOrTagName() == "fld" && el.attrAny("type")?.lowercase() == "slidenum"
                        val rPr = el.firstChildElement("rPr")
                        val rFontPt = (rPr?.attrAny("sz")?.toFloatOrNull()?.div(100f) ?: defFontPt).coerceIn(6f, 96f)
                        val rBold = parseAttrBool(rPr?.attrAny("b")) ?: defBold
                        val rItalic = parseAttrBool(rPr?.attrAny("i")) ?: defItalic
                        val rStrike = rPr?.attrAny("strike")?.let { !it.equals("noStrike", true) } ?: false
                        val rUnderline = rPr?.attrAny("u")?.let { !it.equals("none", true) } ?: false
                        val rColor = resolveDrawingColor(rPr?.firstChildElement("solidFill"), themeColors, clrMap) ?: defColor
                        val rawTxt = el.firstChildElement("t")?.textContent.orEmpty()
                        val txt = if (isSlideNumField && slideNumber1Based > 0 && rawTxt.isBlank()) {
                            slideNumber1Based.toString()
                        } else {
                            rawTxt
                        }
                        if (txt.isNotEmpty()) {
                            runs += OfficeTextRun(
                                text = txt,
                                fontSizePt = rFontPt,
                                bold = rBold,
                                italic = rItalic,
                                underline = rUnderline,
                                strike = rStrike,
                                colorArgb = rColor,
                            )
                        }
                    }
                    "br" -> runs += OfficeTextRun("\n", fontSizePt = defFontPt)
                }
            }

            // Skip placeholder prompt-only blank paragraphs
            val totalText = runs.joinToString("") { it.text }
            if (isPlaceholder && totalText.isBlank()) continue

            result += OfficeParagraphBlock(
                runs = runs,
                alignment = merged.alignment ?: OfficeAlign.Start,
                spaceBeforePt = merged.spaceBeforePt ?: 0f,
                spaceAfterPt = merged.spaceAfterPt ?: 4f,
                lineSpacingMult = 1.15f,
                leftIndentPt = leftIndent,
                firstLineIndentPt = firstIndent,
                listMarker = bulletMarker,
            )
        }
        return result
    }

    private fun parseSlideTable(
        tbl: Element,
        tableWidthPt: Float,
        themeColors: Map<String, Int>,
        clrMap: Map<String, String>,
    ): OfficeTableBlock? {
        val gridCols = tbl.firstChildElement("tblGrid")
            ?.childElements()
            ?.filter { it.localOrTagName() == "gridCol" }
            ?.mapNotNull { it.attrAny("w")?.toFloatOrNull()?.div(OfficeDocumentImporter.EMU_PER_PT) }
            .orEmpty()
        val trs = tbl.childElements().filter { it.localOrTagName() == "tr" }
        if (trs.isEmpty()) return null

        val colCount = max(gridCols.size, trs.maxOfOrNull { it.childElements().count { c -> c.localOrTagName() == "tc" } } ?: 1).coerceAtLeast(1)
        val weights = if (gridCols.size == colCount && gridCols.sum() > 0f) gridCols else List(colCount) { tableWidthPt / colCount }

        val rows = trs.mapIndexedNotNull { rowIdx, tr ->
            val minH = (tr.attrAny("h")?.toFloatOrNull()?.div(OfficeDocumentImporter.EMU_PER_PT) ?: 0f).coerceIn(0f, 300f)
            val tcs = tr.childElements().filter { it.localOrTagName() == "tc" }
            if (tcs.isEmpty()) return@mapIndexedNotNull null
            var colIdx = 0
            val cells = tcs.mapNotNull { tc ->
                val hMerge = tc.attrAny("hMerge") == "1" || tc.attrAny("hMerge")?.equals("true", true) == true
                if (hMerge) return@mapNotNull null
                val span = (tc.attrAny("gridSpan")?.toIntOrNull() ?: 1).coerceIn(1, colCount - colIdx)
                val w = weights.subList(colIdx, (colIdx + span).coerceAtMost(colCount)).sum()
                colIdx += span

                val tcPr = tc.firstChildElement("tcPr")
                val fill = resolveDrawingColor(tcPr?.firstChildElement("solidFill"), themeColors, clrMap)
                    ?: if (rowIdx == 0) 0xFFE5EAF2.toInt() else null
                val vAlign = when (tcPr?.attrAny("anchor")?.lowercase()) {
                    "ctr" -> OfficeVAlign.Center
                    "b" -> OfficeVAlign.Bottom
                    else -> OfficeVAlign.Top
                }
                val paras = tc.firstChildElement("txBody")?.let {
                    parseDrawingParagraphs(
                        txBody = it,
                        phType = null,
                        layoutPh = null,
                        masterPh = null,
                        master = null,
                        themeColors = themeColors,
                        clrMap = clrMap,
                        slideNumber1Based = 0,
                        isPlaceholder = false,
                        shapeFillArgb = fill,
                    ).map { p ->
                        p.copy(
                            runs = p.runs.map { r -> r.copy(fontSizePt = min(r.fontSizePt, 12f), bold = r.bold || rowIdx == 0) },
                            spaceAfterPt = 2f,
                        )
                    }
                }.orEmpty()

                OfficeTableCell(
                    blocks = paras,
                    colSpan = span,
                    widthWeight = w,
                    backgroundArgb = fill,
                    borderColorArgb = 0xFFCBD5E1.toInt(),
                    borderWidthPt = 0.6f,
                    vAlign = vAlign,
                )
            }
            OfficeTableRow(cells = cells, isHeader = rowIdx == 0, minHeightPt = minH)
        }
        return if (rows.isEmpty()) null else OfficeTableBlock(weights, rows)
    }

    private fun parseBackground(
        cSld: Element?,
        zip: ZipFile,
        rels: Map<String, String>,
        mediaDirectory: File,
        extractedMedia: MutableMap<String, File>,
        themeColors: Map<String, Int>,
        clrMap: Map<String, String>,
    ): Pair<Int?, File?> {
        val bg = cSld?.firstChildElement("bg") ?: return null to null
        val bgPr = bg.firstChildElement("bgPr")
        val color = bgPr?.let { pr -> resolveDrawingColor(pr.firstChildElement("solidFill"), themeColors, clrMap) }
            ?: bg.firstChildElement("bgRef")?.let { resolveDrawingColor(it, themeColors, clrMap) }
        val blip = bgPr?.firstChildElement("blipFill")?.firstChildElement("blip")
        val rid = blip?.attrAny("embed") ?: blip?.attrAny("link")
        val img = rid?.let { rels[it] }?.let { OoxmlXml.extractZipMedia(zip, it, mediaDirectory, extractedMedia) }
        return color to img
    }

    private fun loadDefaultThemeColors(zip: ZipFile): Map<String, Int> {
        val doc = OoxmlXml.parseZipXml(zip, "ppt/theme/theme1.xml") ?: return DEFAULT_THEME_COLORS
        return parseThemeColors(doc)
    }

    private fun parseThemeColors(doc: Document?): Map<String, Int> {
        if (doc == null) return DEFAULT_THEME_COLORS
        val out = DEFAULT_THEME_COLORS.toMutableMap()
        val clrScheme = findDescendantElement(doc.documentElement, "clrScheme") ?: return out
        clrScheme.childElements().forEach { entry ->
            val key = entry.localOrTagName().lowercase()
            val rgb = entry.firstChildElement("srgbClr")?.attrAny("val")?.let(OoxmlXml::parseHexColor)
                ?: entry.firstChildElement("sysClr")?.attrAny("lastClr")?.let(OoxmlXml::parseHexColor)
            if (rgb != null) out[key] = rgb
        }
        return out
    }

    private fun parseClrMap(masterDoc: Document?): Map<String, String> {
        val mapEl = masterDoc?.documentElement?.firstChildElement("clrMap") ?: return DEFAULT_CLR_MAP
        val out = DEFAULT_CLR_MAP.toMutableMap()
        val attrs = mapEl.attributes
        for (i in 0 until attrs.length) {
            val attr = attrs.item(i)
            val key = (attr.localName ?: attr.nodeName.substringAfter(':')).lowercase()
            val v = attr.nodeValue?.lowercase()
            if (key in out && !v.isNullOrBlank()) out[key] = v
        }
        return out
    }

    private fun placeholderInfo(shapeEl: Element): Pair<String?, String?>? {
        val nv = shapeEl.firstChildElement("nvSpPr")
            ?: shapeEl.firstChildElement("nvPicPr")
            ?: shapeEl.firstChildElement("nvCxnSpPr")
            ?: return null
        val ph = nv.firstChildElement("nvPr")?.firstChildElement("ph") ?: return null
        return ph.attrAny("type")?.lowercase() to ph.attrAny("idx")
    }

    private fun findPlaceholder(
        template: ParsedContainerTemplates?,
        type: String?,
        idx: String?,
    ): PlaceholderTemplate? {
        if (template == null) return null
        if (!idx.isNullOrBlank()) {
            template.placeholders.firstOrNull { it.idx == idx && (type == null || it.type == type) }?.let { return it }
        }
        if (!type.isNullOrBlank()) {
            template.placeholders.firstOrNull { it.type == type }?.let { return it }
            if (type == "ctrtitle") template.placeholders.firstOrNull { it.type == "title" }?.let { return it }
            if (type == "subtitle") template.placeholders.firstOrNull { it.type == "body" }?.let { return it }
        }
        if (!idx.isNullOrBlank()) {
            template.placeholders.firstOrNull { it.idx == idx }?.let { return it }
        }
        return null
    }

    private fun parseLstStyle(
        lstStyle: Element?,
        themeColors: Map<String, Int>,
        clrMap: Map<String, String>,
    ): Map<Int, LevelStyle> {
        if (lstStyle == null) return emptyMap()
        val out = hashMapOf<Int, LevelStyle>()
        lstStyle.firstChildElement("defPPr")?.let { out[0] = parseParagraphLevelStyle(it, themeColors, clrMap) }
        for (lvl in 1..9) {
            lstStyle.firstChildElement("lvl${lvl}pPr")?.let {
                out[lvl - 1] = parseParagraphLevelStyle(it, themeColors, clrMap)
            }
        }
        return out
    }

    private fun parseParagraphLevelStyle(
        pPr: Element?,
        themeColors: Map<String, Int>,
        clrMap: Map<String, String>,
    ): LevelStyle {
        if (pPr == null) return LevelStyle()
        val algn = when (pPr.attrAny("algn")?.lowercase()) {
            "ctr" -> OfficeAlign.Center
            "r" -> OfficeAlign.End
            "just" -> OfficeAlign.Justify
            "l" -> OfficeAlign.Start
            else -> null
        }
        val marL = pPr.attrAny("marL")?.toFloatOrNull()?.div(OfficeDocumentImporter.EMU_PER_PT)
        val indent = pPr.attrAny("indent")?.toFloatOrNull()?.div(OfficeDocumentImporter.EMU_PER_PT)
        val defRPr = pPr.firstChildElement("defRPr")
        val fontSizePt = defRPr?.attrAny("sz")?.toFloatOrNull()?.div(100f)
        val bold = parseAttrBool(defRPr?.attrAny("b"))
        val italic = parseAttrBool(defRPr?.attrAny("i"))
        val color = resolveDrawingColor(defRPr?.firstChildElement("solidFill"), themeColors, clrMap)

        val buNone = pPr.firstChildElement("buNone") != null
        val buChar = pPr.firstChildElement("buChar")?.attrAny("char")?.let { OoxmlXml.normalizeBulletGlyph(it, 0) }
        val buAutoNum = pPr.firstChildElement("buAutoNum")?.attrAny("type")?.let { type ->
            when {
                type.contains("alphaLc", ignoreCase = true) -> "lowerletter"
                type.contains("alphaUc", ignoreCase = true) -> "upperletter"
                type.contains("romanLc", ignoreCase = true) -> "lowerroman"
                type.contains("romanUc", ignoreCase = true) -> "upperroman"
                else -> "decimal"
            }
        }
        val spcBef = pPr.firstChildElement("spcBef")?.firstChildElement("spcPts")?.attrAny("val")?.toFloatOrNull()?.div(100f)
        val spcAft = pPr.firstChildElement("spcAft")?.firstChildElement("spcPts")?.attrAny("val")?.toFloatOrNull()?.div(100f)

        return LevelStyle(
            fontSizePt = fontSizePt,
            bold = bold,
            italic = italic,
            colorArgb = color,
            alignment = algn,
            marginLeftPt = marL,
            indentPt = indent,
            spaceBeforePt = spcBef,
            spaceAfterPt = spcAft,
            bulletNone = if (buNone) true else null,
            bulletChar = buChar,
            autoNumType = buAutoNum,
        )
    }

    private fun mergeLevelStyles(layers: List<LevelStyle>): LevelStyle {
        var fontSizePt: Float? = null
        var bold: Boolean? = null
        var italic: Boolean? = null
        var colorArgb: Int? = null
        var alignment: OfficeAlign? = null
        var marginLeftPt: Float? = null
        var indentPt: Float? = null
        var spaceBeforePt: Float? = null
        var spaceAfterPt: Float? = null
        var bulletNone: Boolean? = null
        var bulletChar: String? = null
        var autoNumType: String? = null
        for (layer in layers) {
            layer.fontSizePt?.let { fontSizePt = it }
            layer.bold?.let { bold = it }
            layer.italic?.let { italic = it }
            layer.colorArgb?.let { colorArgb = it }
            layer.alignment?.let { alignment = it }
            layer.marginLeftPt?.let { marginLeftPt = it }
            layer.indentPt?.let { indentPt = it }
            layer.spaceBeforePt?.let { spaceBeforePt = it }
            layer.spaceAfterPt?.let { spaceAfterPt = it }
            if (layer.bulletNone == true) {
                bulletNone = true; bulletChar = null; autoNumType = null
            }
            layer.bulletChar?.let { bulletChar = it; autoNumType = null; bulletNone = false }
            layer.autoNumType?.let { autoNumType = it; bulletChar = null; bulletNone = false }
        }
        return LevelStyle(
            fontSizePt, bold, italic, colorArgb, alignment,
            marginLeftPt, indentPt, spaceBeforePt, spaceAfterPt,
            bulletNone, bulletChar, autoNumType,
        )
    }

    private fun resolveShapeFill(spPr: Element?, themeColors: Map<String, Int>, clrMap: Map<String, String>): Int? {
        if (spPr == null || spPr.firstChildElement("noFill") != null) return null
        val solidFill = spPr.firstChildElement("solidFill") ?: return null
        return resolveDrawingColor(solidFill, themeColors, clrMap)
    }

    private fun resolveShapeStroke(
        spPr: Element?,
        themeColors: Map<String, Int>,
        clrMap: Map<String, String>,
    ): Pair<Int?, Float>? {
        val ln = spPr?.firstChildElement("ln") ?: return null
        if (ln.firstChildElement("noFill") != null) return null
        val color = resolveDrawingColor(ln.firstChildElement("solidFill"), themeColors, clrMap) ?: 0xFF475569.toInt()
        val widthPt = (ln.attrAny("w")?.toFloatOrNull()?.div(OfficeDocumentImporter.EMU_PER_PT) ?: 0.75f).coerceIn(0.4f, 6f)
        return color to widthPt
    }

    private fun resolveDrawingColor(
        container: Element?,
        themeColors: Map<String, Int>,
        clrMap: Map<String, String>,
    ): Int? {
        if (container == null) return null
        val colorNode = container.firstChildElement("srgbClr")
            ?: container.firstChildElement("schemeClr")
            ?: container.firstChildElement("sysClr")
            ?: container.firstChildElement("prstClr")
            ?: return null

        var argb = when (colorNode.localOrTagName()) {
            "srgbClr" -> OoxmlXml.parseHexColor(colorNode.attrAny("val"))
            "sysClr" -> OoxmlXml.parseHexColor(colorNode.attrAny("lastClr")) ?: 0xFF1A1A1A.toInt()
            "schemeClr" -> {
                val rawKey = colorNode.attrAny("val")?.lowercase().orEmpty()
                val mappedKey = clrMap[rawKey] ?: rawKey
                themeColors[mappedKey] ?: themeColors[rawKey]
            }
            "prstClr" -> when (colorNode.attrAny("val")?.lowercase()) {
                "white" -> 0xFFFFFFFF.toInt()
                "black" -> 0xFF000000.toInt()
                "red" -> 0xFFDC2626.toInt()
                "blue" -> 0xFF2563EB.toInt()
                "green" -> 0xFF16A34A.toInt()
                "gray", "grey" -> 0xFF6B7280.toInt()
                else -> null
            }
            else -> null
        } ?: return null

        var r = (argb ushr 16) and 0xFF
        var g = (argb ushr 8) and 0xFF
        var b = argb and 0xFF
        var a = (argb ushr 24) and 0xFF

        colorNode.firstChildElement("lumMod")?.attrAny("val")?.toFloatOrNull()?.let { mod ->
            val factor = (mod / 100000f).coerceIn(0f, 2f)
            r = (r * factor).roundToInt().coerceIn(0, 255)
            g = (g * factor).roundToInt().coerceIn(0, 255)
            b = (b * factor).roundToInt().coerceIn(0, 255)
        }
        colorNode.firstChildElement("lumOff")?.attrAny("val")?.toFloatOrNull()?.let { off ->
            val delta = (off / 100000f * 255f).roundToInt()
            r = (r + delta).coerceIn(0, 255)
            g = (g + delta).coerceIn(0, 255)
            b = (b + delta).coerceIn(0, 255)
        }
        colorNode.firstChildElement("tint")?.attrAny("val")?.toFloatOrNull()?.let { t ->
            val factor = (t / 100000f).coerceIn(0f, 1f)
            r = (r + (255 - r) * (1f - factor)).roundToInt().coerceIn(0, 255)
            g = (g + (255 - g) * (1f - factor)).roundToInt().coerceIn(0, 255)
            b = (b + (255 - b) * (1f - factor)).roundToInt().coerceIn(0, 255)
        }
        colorNode.firstChildElement("shade")?.attrAny("val")?.toFloatOrNull()?.let { s ->
            val factor = (s / 100000f).coerceIn(0f, 1f)
            r = (r * factor).roundToInt().coerceIn(0, 255)
            g = (g * factor).roundToInt().coerceIn(0, 255)
            b = (b * factor).roundToInt().coerceIn(0, 255)
        }
        colorNode.firstChildElement("alpha")?.attrAny("val")?.toFloatOrNull()?.let { al ->
            a = ((al / 100000f) * 255f).roundToInt().coerceIn(0, 255)
        }
        argb = (a shl 24) or (r shl 16) or (g shl 8) or b
        return argb
    }

    private fun parseXfrmPt(xfrm: Element?): XfrmPt? {
        if (xfrm == null) return null
        val off = xfrm.firstChildElement("off") ?: return null
        val ext = xfrm.firstChildElement("ext") ?: return null
        val x = (off.attrAny("x")?.toFloatOrNull() ?: 0f) / OfficeDocumentImporter.EMU_PER_PT
        val y = (off.attrAny("y")?.toFloatOrNull() ?: 0f) / OfficeDocumentImporter.EMU_PER_PT
        val w = (ext.attrAny("cx")?.toFloatOrNull() ?: 0f) / OfficeDocumentImporter.EMU_PER_PT
        val h = (ext.attrAny("cy")?.toFloatOrNull() ?: 0f) / OfficeDocumentImporter.EMU_PER_PT
        val rot = (xfrm.attrAny("rot")?.toFloatOrNull() ?: 0f) / 60000f
        return XfrmPt(x, y, w, h, rot)
    }

    private fun mapXfrm(xfrm: XfrmPt, offsetX: Float, offsetY: Float, scaleX: Float, scaleY: Float): XfrmPt =
        XfrmPt(
            xPt = offsetX + xfrm.xPt * scaleX,
            yPt = offsetY + xfrm.yPt * scaleY,
            wPt = xfrm.wPt * scaleX,
            hPt = xfrm.hPt * scaleY,
            rotDeg = xfrm.rotDeg,
            flipH = xfrm.flipH,
            flipV = xfrm.flipV,
        )

    private fun parseAttrBool(raw: String?): Boolean? = when (raw?.lowercase()) {
        "1", "true" -> true
        "0", "false" -> false
        else -> null
    }

    private fun luminance(argb: Int): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return (0.299 * r + 0.587 * g + 0.114 * b).roundToInt()
    }

    private fun findDescendantElement(root: Element, localName: String): Element? {
        for (child in root.childElements()) {
            if (child.localOrTagName() == localName) return child
            findDescendantElement(child, localName)?.let { return it }
        }
        return null
    }
}
