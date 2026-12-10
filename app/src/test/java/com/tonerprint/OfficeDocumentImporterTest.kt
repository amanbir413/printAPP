package com.tonerprint

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class OfficeDocumentImporterTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun writeZipFile(name: String, entries: Map<String, String>): File {
        val file = tempFolder.newFile(name)
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            entries.forEach { (entryName, content) ->
                zip.putNextEntry(ZipEntry(entryName))
                zip.write(content.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }
        return file
    }

    @Test fun detectKindIdentifiesDocxAndPptxEvenWithoutExtensionOrSpecificMime() {
        val docx = writeZipFile(
            "shared.bin",
            mapOf("word/document.xml" to "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body/></w:document>"),
        )
        val pptx = writeZipFile(
            "slide.bin",
            mapOf("ppt/presentation.xml" to "<p:presentation xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\"/>"),
        )
        assertEquals(ImportedDocumentKind.Docx, OfficeDocumentImporter.detectKind(docx, null, "application/octet-stream"))
        assertEquals(ImportedDocumentKind.Pptx, OfficeDocumentImporter.detectKind(pptx, null, "application/octet-stream"))
        assertEquals(ImportedDocumentKind.Pdf, OfficeDocumentImporter.detectKind(docx, "doc.pdf", null))
        assertEquals(ImportedDocumentKind.Image, OfficeDocumentImporter.detectKind(docx, "scan.jpg", "image/jpeg"))
    }

    @Test fun importDocxParsesParagraphsAndTablesAndAutoRotatesLandscapeSections() {
        val docxXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:body>
                <w:p>
                  <w:pPr><w:pStyle w:val="Heading1"/></w:pPr>
                  <w:r><w:t>Unit 1 Notes</w:t></w:r>
                </w:p>
                <w:tbl>
                  <w:tr>
                    <w:tc><w:p><w:r><w:t>Topic</w:t></w:r></w:p></w:tc>
                    <w:tc><w:p><w:r><w:t>Pages</w:t></w:r></w:p></w:tc>
                  </w:tr>
                </w:tbl>
                <w:sectPr>
                  <w:pgSz w:w="16838" w:h="11906" w:orient="landscape"/>
                </w:sectPr>
              </w:body>
            </w:document>
        """.trimIndent()
        val docx = writeZipFile("notes.docx", mapOf("word/document.xml" to docxXml))
        val mediaDir = tempFolder.newFolder("docx-media")
        val pages = OfficeDocumentImporter.importDocx(docx, mediaDir)
        assertEquals(1, pages.size)
        val page = pages.single()
        assertEquals(A4_WIDTH_MM, page.widthMm)
        assertEquals(A4_HEIGHT_MM, page.heightMm)
        val texts = page.objects.filterIsInstance<TextObject>()
        assertTrue(texts.any { it.text.contains("Unit 1 Notes") })
        assertTrue(texts.any { it.text.contains("Topic") && it.text.contains("Pages") })
        assertTrue(texts.all { it.rotationDegrees == 90f })
    }

    @Test fun importPptxParsesSlidesAndAutoRotatesWidePresentationOntoPortraitA4() {
        val presXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
              <p:sldIdLst>
                <p:sldId id="256" r:id="rId1"/>
              </p:sldIdLst>
              <p:sldSz cx="12192000" cy="6858000"/>
            </p:presentation>
        """.trimIndent()
        val presRels = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide1.xml"/>
            </Relationships>
        """.trimIndent()
        val slide1Xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                   xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
              <p:cSld>
                <p:spTree>
                  <p:sp>
                    <p:spPr>
                      <a:xfrm>
                        <a:off x="457200" y="457200"/>
                        <a:ext cx="8229600" cy="1143000"/>
                      </a:xfrm>
                    </p:spPr>
                    <p:txBody>
                      <a:p><a:r><a:t>Lecture Slide Title</a:t></a:r></a:p>
                    </p:txBody>
                  </p:sp>
                </p:spTree>
              </p:cSld>
            </p:sld>
        """.trimIndent()
        val pptx = writeZipFile(
            "deck.pptx",
            mapOf(
                "ppt/presentation.xml" to presXml,
                "ppt/_rels/presentation.xml.rels" to presRels,
                "ppt/slides/slide1.xml" to slide1Xml,
            ),
        )
        val mediaDir = tempFolder.newFolder("pptx-media")
        val pages = OfficeDocumentImporter.importPptx(pptx, mediaDir)
        assertEquals(1, pages.size)
        val page = pages.single()
        assertEquals(A4_WIDTH_MM, page.widthMm)
        assertEquals(A4_HEIGHT_MM, page.heightMm)
        val titleObj = page.objects.filterIsInstance<TextObject>().single()
        assertTrue(titleObj.text.contains("Lecture Slide Title"))
        assertEquals(90f, titleObj.rotationDegrees)
    }

    @Test fun parseDocxResolvesStylesNumberingContentControlsTablesAndDeduplicatesAlternateContent() {
        val stylesXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:docDefaults><w:rPrDefault><w:rPr><w:sz w:val="22"/></w:rPr></w:rPrDefault></w:docDefaults>
              <w:style w:type="paragraph" w:styleId="Normal"><w:name w:val="Normal"/></w:style>
              <w:style w:type="paragraph" w:styleId="Heading1">
                <w:basedOn w:val="Normal"/>
                <w:rPr><w:b/><w:sz w:val="36"/><w:color w:val="1E3A8A"/></w:rPr>
              </w:style>
            </w:styles>
        """.trimIndent()
        val numberingXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <w:numbering xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:abstractNum w:abstractNumId="1">
                <w:lvl w:ilvl="0"><w:numFmt w:val="decimal"/><w:lvlText w:val="%1."/></w:lvl>
              </w:abstractNum>
              <w:num w:numId="5"><w:abstractNumId w:val="1"/></w:num>
            </w:numbering>
        """.trimIndent()
        val docXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                        xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006"
                        xmlns:wps="http://schemas.microsoft.com/office/word/2010/wordprocessingShape">
              <w:body>
                <w:p>
                  <w:pPr><w:pStyle w:val="Heading1"/></w:pPr>
                  <w:r><w:t>Chapter Title</w:t></w:r>
                </w:p>
                <w:sdt><w:sdtContent>
                  <w:p><w:pPr><w:numPr><w:ilvl w:val="0"/><w:numId w:val="5"/></w:numPr></w:pPr><w:r><w:t>First Item</w:t></w:r></w:p>
                  <w:p><w:pPr><w:numPr><w:ilvl w:val="0"/><w:numId w:val="5"/></w:numPr></w:pPr><w:r><w:t>Second Item</w:t></w:r></w:p>
                </w:sdtContent></w:sdt>
                <w:p>
                  <w:r>
                    <mc:AlternateContent>
                      <mc:Choice Requires="wps"><w:t>Modern Choice Only</w:t></mc:Choice>
                      <mc:Fallback><w:t>Legacy Duplicate</w:t></mc:Fallback>
                    </mc:AlternateContent>
                  </w:r>
                </w:p>
                <w:tbl>
                  <w:tblGrid><w:gridCol w:w="2400"/><w:gridCol w:w="4800"/></w:tblGrid>
                  <w:tr>
                    <w:trPr><w:tblHeader/></w:trPr>
                    <w:tc><w:tcPr><w:shd w:fill="EEF2FF"/></w:tcPr><w:p><w:r><w:t>Col A</w:t></w:r></w:p></w:tc>
                    <w:tc><w:p><w:r><w:t>Col B</w:t></w:r></w:p></w:tc>
                  </w:tr>
                </w:tbl>
              </w:body>
            </w:document>
        """.trimIndent()
        val docx = writeZipFile(
            "rich.docx",
            mapOf("word/styles.xml" to stylesXml, "word/numbering.xml" to numberingXml, "word/document.xml" to docXml),
        )
        val parsed = OfficeDocumentImporter.parseDocx(docx, tempFolder.newFolder("rich-docx-media"))
        val blocks = parsed.sections.single().blocks
        val heading = blocks[0] as OfficeParagraphBlock
        assertEquals(18f, heading.runs.single().fontSizePt, 0.1f)
        assertTrue(heading.runs.single().bold)

        val item1 = blocks[1] as OfficeParagraphBlock
        val item2 = blocks[2] as OfficeParagraphBlock
        assertEquals("1.", item1.listMarker)
        assertEquals("2.", item2.listMarker)

        val choicePara = blocks[3] as OfficeParagraphBlock
        val combinedChoice = choicePara.runs.joinToString("") { it.text }
        assertTrue(combinedChoice.contains("Modern Choice Only"))
        assertTrue(!combinedChoice.contains("Legacy Duplicate"))

        val table = blocks[4] as OfficeTableBlock
        assertEquals(1, table.rows.size)
        assertTrue(table.rows[0].isHeader)
        assertEquals(2400f, table.columnWeights[0], 0.1f)
        assertEquals(4800f, table.columnWeights[1], 0.1f)
    }

    @Test fun parsePptxInheritsPlaceholderBoundsFromLayoutAndMasterAndScalesGroups() {
        val presXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <p:presentation xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
              <p:sldIdLst><p:sldId id="256" r:id="rId1"/></p:sldIdLst>
              <p:sldMasterIdLst><p:sldMasterId id="2147483648" r:id="rId2"/></p:sldMasterIdLst>
              <p:sldSz cx="12192000" cy="6858000"/>
            </p:presentation>
        """.trimIndent()
        val presRels = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide1.xml"/>
              <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster" Target="slideMasters/slideMaster1.xml"/>
            </Relationships>
        """.trimIndent()
        val masterXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <p:sldMaster xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                         xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
              <p:cSld>
                <p:spTree>
                  <p:sp>
                    <p:nvSpPr><p:nvPr><p:ph type="title"/></p:nvPr></p:nvSpPr>
                    <p:spPr><a:xfrm><a:off x="635000" y="381000"/><a:ext cx="10160000" cy="1270000"/></a:xfrm></p:spPr>
                  </p:sp>
                </p:spTree>
              </p:cSld>
              <p:txStyles>
                <p:titleStyle><a:lvl1pPr><a:defRPr sz="4000" b="1"/></a:lvl1pPr></p:titleStyle>
              </p:txStyles>
            </p:sldMaster>
        """.trimIndent()
        val masterRels = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/theme" Target="../theme/theme1.xml"/>
            </Relationships>
        """.trimIndent()
        val themeXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <a:theme xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
              <a:themeElements>
                <a:clrScheme name="Office">
                  <a:dk1><a:srgbClr val="112233"/></a:dk1>
                  <a:accent1><a:srgbClr val="2563EB"/></a:accent1>
                </a:clrScheme>
              </a:themeElements>
            </a:theme>
        """.trimIndent()
        val layoutXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <p:sldLayout xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                         xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
              <p:cSld>
                <p:spTree>
                  <p:sp>
                    <p:nvSpPr><p:nvPr><p:ph type="body" idx="1"/></p:nvPr></p:nvSpPr>
                    <p:spPr><a:xfrm><a:off x="635000" y="1905000"/><a:ext cx="10160000" cy="3810000"/></a:xfrm></p:spPr>
                  </p:sp>
                </p:spTree>
              </p:cSld>
            </p:sldLayout>
        """.trimIndent()
        val layoutRels = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster" Target="../slideMasters/slideMaster1.xml"/>
            </Relationships>
        """.trimIndent()
        val slide1Xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main"
                   xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main">
              <p:cSld>
                <p:spTree>
                  <p:sp>
                    <p:nvSpPr><p:nvPr><p:ph type="title"/></p:nvPr></p:nvSpPr>
                    <p:txBody><a:p><a:r><a:t>Inherited Title Bounds</a:t></a:r></a:p></p:txBody>
                  </p:sp>
                  <p:sp>
                    <p:nvSpPr><p:nvPr><p:ph type="body" idx="1"/></p:nvPr></p:nvSpPr>
                    <p:txBody><a:p><a:r><a:rPr><a:solidFill><a:schemeClr val="accent1"/></a:solidFill></a:rPr><a:t>Body Point</a:t></a:r></a:p></p:txBody>
                  </p:sp>
                  <p:grpSp>
                    <p:grpSpPr>
                      <a:xfrm>
                        <a:off x="1270000" y="5080000"/><a:ext cx="2540000" cy="1270000"/>
                        <a:chOff x="0" y="0"/><a:chExt cx="2000" cy="1000"/>
                      </a:xfrm>
                    </p:grpSpPr>
                    <p:sp>
                      <p:spPr><a:xfrm><a:off x="500" y="250"/><a:ext cx="1000" cy="500"/></a:xfrm></p:spPr>
                      <p:txBody><a:p><a:r><a:t>Grouped Box</a:t></a:r></a:p></p:txBody>
                    </p:sp>
                  </p:grpSp>
                </p:spTree>
              </p:cSld>
            </p:sld>
        """.trimIndent()
        val slide1Rels = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" Target="../slideLayouts/slideLayout1.xml"/>
            </Relationships>
        """.trimIndent()
        val pptx = writeZipFile(
            "inherited.pptx",
            mapOf(
                "ppt/presentation.xml" to presXml,
                "ppt/_rels/presentation.xml.rels" to presRels,
                "ppt/slideMasters/slideMaster1.xml" to masterXml,
                "ppt/slideMasters/_rels/slideMaster1.xml.rels" to masterRels,
                "ppt/theme/theme1.xml" to themeXml,
                "ppt/slideLayouts/slideLayout1.xml" to layoutXml,
                "ppt/slideLayouts/_rels/slideLayout1.xml.rels" to layoutRels,
                "ppt/slides/slide1.xml" to slide1Xml,
                "ppt/slides/_rels/slide1.xml.rels" to slide1Rels,
            ),
        )
        val deck = OfficeDocumentImporter.parsePptx(pptx, tempFolder.newFolder("inherited-pptx-media"))
        val slide = deck.slides.single()
        val shapes = slide.elements.filterIsInstance<SlideShapeElement>()
        assertEquals(3, shapes.size)

        // Title inherited (50pt, 30pt) and master titleStyle 40pt bold without explicit xfrm on slide
        val title = shapes[0]
        assertEquals(50f, title.xPt, 0.5f)
        assertEquals(30f, title.yPt, 0.5f)
        assertEquals(40f, title.paragraphs.single().runs.single().fontSizePt, 0.1f)
        assertTrue(title.paragraphs.single().runs.single().bold)

        // Body inherited (50pt, 150pt) from slideLayout and resolved theme accent1 color
        val body = shapes[1]
        assertEquals(150f, body.yPt, 0.5f)
        assertTrue(body.yPt > title.yPt + title.heightPt)
        assertEquals(0xFF2563EB.toInt(), body.paragraphs.single().runs.single().colorArgb)

        // Grouped box mapped from child space (0..2000 x 0..1000) into group space (100..300pt x 400..500pt)
        val grouped = shapes[2]
        assertEquals(150f, grouped.xPt, 0.5f)
        assertEquals(425f, grouped.yPt, 0.5f)
        assertEquals(100f, grouped.widthPt, 0.5f)
        assertEquals(50f, grouped.heightPt, 0.5f)
    }
}
