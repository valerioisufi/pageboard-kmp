package io.github.valerioisufi.pageboard.store.room

import io.github.valerioisufi.pageboard.store.testing.checkDocumentPreferencesForgotten
import io.github.valerioisufi.pageboard.ink.InkStrokeEngine
import io.github.valerioisufi.pageboard.ink.InkStrokeModeller
import io.github.valerioisufi.pageboard.model.BrushConfig
import io.github.valerioisufi.pageboard.model.CustomElement
import io.github.valerioisufi.pageboard.model.Document
import io.github.valerioisufi.pageboard.model.ImageElement
import io.github.valerioisufi.pageboard.model.Page
import io.github.valerioisufi.pageboard.model.DocumentResource
import io.github.valerioisufi.pageboard.model.StrokeElement
import io.github.valerioisufi.pageboard.model.TextElement
import io.github.valerioisufi.pageboard.model.TextMarkupElement
import io.github.valerioisufi.pageboard.model.ElementOrder
import io.github.valerioisufi.pageboard.model.FractionalIndex
import io.github.valerioisufi.pageboard.model.InputToolType
import io.github.valerioisufi.pageboard.model.PageBackground
import io.github.valerioisufi.pageboard.model.Stamp
import io.github.valerioisufi.pageboard.model.StrokePoint
import io.github.valerioisufi.pageboard.model.StrokeTool
import io.github.valerioisufi.pageboard.model.TextAlignment
import io.github.valerioisufi.pageboard.model.TextMarkupKind
import io.github.valerioisufi.pageboard.model.Versions
import io.github.valerioisufi.pageboard.model.change.AddElements
import io.github.valerioisufi.pageboard.model.change.AddPage
import io.github.valerioisufi.pageboard.model.change.DocumentSession
import io.github.valerioisufi.pageboard.model.change.Operation
import io.github.valerioisufi.pageboard.model.change.OperationId
import io.github.valerioisufi.pageboard.model.change.RenameDocument
import io.github.valerioisufi.pageboard.model.change.RemoveElements
import io.github.valerioisufi.pageboard.model.change.RemovePage
import io.github.valerioisufi.pageboard.model.change.StrokeData
import io.github.valerioisufi.pageboard.model.change.UpdateTexts
import io.github.valerioisufi.pageboard.model.change.snapshot
import io.github.valerioisufi.pageboard.model.change.toData
import io.github.valerioisufi.pageboard.model.geometry.AffineTransform
import io.github.valerioisufi.pageboard.model.geometry.Rect
import io.github.valerioisufi.pageboard.model.newElementId
import io.github.valerioisufi.pageboard.model.text.wellFormed
import io.github.valerioisufi.pageboard.platform.PlatformFiles
import io.github.valerioisufi.pageboard.platform.newResourcePath
import io.github.valerioisufi.pageboard.store.room.db.*
import io.github.valerioisufi.pageboard.store.space.AddFolder
import io.github.valerioisufi.pageboard.store.space.StoredSpace
import io.github.valerioisufi.pageboard.store.room.repository.DocumentRepository
import io.github.valerioisufi.pageboard.store.room.repository.FileRepository
import io.github.valerioisufi.pageboard.store.testing.checkCatalogOfBefore
import io.github.valerioisufi.pageboard.store.testing.checkFolderOperations
import io.github.valerioisufi.pageboard.store.testing.checkOperationProofs
import io.github.valerioisufi.pageboard.store.testing.checkSharedFolders
import io.github.valerioisufi.pageboard.store.testing.checkSpaceStore
import io.github.valerioisufi.pageboard.store.testing.checkInk
import io.github.valerioisufi.pageboard.store.testing.checkRestyledStrokes
import io.github.valerioisufi.pageboard.store.testing.checkOutline
import io.github.valerioisufi.pageboard.store.testing.checkPageFingerprint
import io.github.valerioisufi.pageboard.store.testing.checkReplicas
import io.github.valerioisufi.pageboard.store.testing.checkTrash
import kotlin.test.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException

class PageboardDatabaseTest {

    private lateinit var database: PageboardDatabase
    private lateinit var repository: DocumentRepository

    @BeforeTest
    fun setup() {
        database = createPageboardDatabase(getInMemoryDatabaseBuilder())
        repository = DocumentRepository(database, InkStrokeModeller)
    }

    @AfterTest
    fun tearDown() {
        database.close()
    }

    @Test
    fun testStrokeInputCodecRoundTrip() {
        val originalPoints = listOf(
            StrokePoint(10.5f, 20.25f, 0.6f, 1000L),
            StrokePoint(15.0f, 30.0f, 0.8f, 1016L),
            StrokePoint(25.75f, 45.5f, 0.95f, 1032L)
        )

        val encoded = StrokeInputCodec.encode(originalPoints)
        assertTrue(encoded.isNotEmpty())
        assertEquals(6 + 3 * 20, encoded.size)

        val decoded = StrokeInputCodec.decode(encoded)
        assertEquals(originalPoints.size, decoded.size)

        for (i in originalPoints.indices) {
            assertEquals(originalPoints[i].x, decoded[i].x)
            assertEquals(originalPoints[i].y, decoded[i].y)
            assertEquals(originalPoints[i].pressure, decoded[i].pressure)
            assertEquals(originalPoints[i].timestampMs, decoded[i].timestampMs)
        }
    }

    @Test
    fun testFolderAndDocumentCreation() = runTest {
        val folderDao = database.folderDao()
        val documentDao = database.documentDao()

        val folderId = newElementId()
        folderDao.insert(FolderEntity(id = folderId, name = "Math Notes"))

        val docId = newElementId()
        documentDao.insert(
            DocumentEntity(
                id = docId,
                folderId = folderId,
                name = "Calculus Lecture 1",
                defaultWidth = 210f,
                defaultHeight = 297f,
                defaultBackground = PageBackground.Grid(spacingMm = 5f)
            )
        )

        val doc = documentDao.getDocumentById(docId)
        assertNotNull(doc)
        assertEquals("Calculus Lecture 1", doc.name)
        assertEquals(folderId, doc.folderId)
        assertTrue(doc.defaultBackground is PageBackground.Grid)
        // Timestamps are wall-clock epoch milliseconds (they used to be always ~0)
        assertTrue(doc.createdAt > 1_600_000_000_000L)
    }

    @Test
    fun testDocumentWithPagesAndStrokesPersistence() = runTest {
        val createdDoc = repository.createDocument("Physics Notes", 210f, 297f, PageBackground.Solid())
        val docId = createdDoc.id

        val loadedInitial = repository.loadDocument(docId)
        assertNotNull(loadedInitial)
        assertEquals("Physics Notes", loadedInitial.title)
        assertEquals(1, loadedInitial.pages.size)

        val points = listOf(
            StrokePoint(50f, 50f, 0.5f, 100L),
            StrokePoint(55f, 60f, 0.7f, 116L),
            StrokePoint(70f, 80f, 0.9f, 132L),
            StrokePoint(90f, 100f, 0.4f, 148L)
        )

        // The page row has the identifier of the page of the model
        val pagesFromDb = database.pageDao().getPagesForDocument(docId)
        assertEquals(listOf(createdDoc.pages.single().id), pagesFromDb.map { it.id })

        val strokeEntity = StrokeEntity(
            id = newElementId(),
            pageId = pagesFromDb.single().id,
            orderKey = ElementOrder.UNASSIGNED,
            color = 0xFFFF0000.toInt(),
            size = 3.5f,
            toolType = StrokeTool.PRESSURE_PEN.name,
            brushFamily = StrokeTool.PRESSURE_PEN.name,
            inputs = StrokeInputCodec.encode(points),
            transform = AffineTransform.IDENTITY,
            added = Stamp.ZERO,
            removed = null,
            placed = Stamp.ZERO,
            ordered = Stamp.ZERO,
            updated = Stamp.ZERO
        )

        database.strokeDao().upsertAll(listOf(strokeEntity))

        // Load document through repository and verify stroke reconstruction
        val loadedDoc = repository.loadDocument(docId)
        assertNotNull(loadedDoc)
        assertEquals(1, loadedDoc.pages.size)
        val loadedPage = loadedDoc.pages[0]
        assertEquals(1, loadedPage.strokes.size)

        val loadedStroke = loadedPage.strokes[0]
        assertEquals(strokeEntity.id, loadedStroke.id)
        assertEquals(StrokeTool.PRESSURE_PEN, loadedStroke.brushConfig.tool)
        assertEquals(3.5f, loadedStroke.brushConfig.size)
        assertEquals(points.size, loadedStroke.mesh.points.size)
        assertFalse(loadedStroke.mesh.isEmpty, "the mesh is rebuilt from the stored inputs")

        for (i in points.indices) {
            assertEquals(points[i].x, loadedStroke.mesh.points[i].x)
            assertEquals(points[i].y, loadedStroke.mesh.points[i].y)
            assertEquals(points[i].pressure, loadedStroke.mesh.points[i].pressure)
            assertEquals(points[i].timestampMs, loadedStroke.mesh.points[i].timestampMs)
        }
    }

    @Test
    fun testEditorPersistenceRoundTrip() = runTest {
        val doc = repository.createDocument("Editor", 148f, 210f, PageBackground.Ruled())
        val page = doc.pages[0]

        // Stroke saved through the editor port (page millimeters)
        val points = (0..10).map { StrokePoint(10f + it * 3f, 20f + it, 0.5f, 1000L + it * 16L) }
        val brush = BrushConfig(tool = StrokeTool.HIGHLIGHTER, size = 4f, color = 0x40FFFF00, epsilon = 0.02f)
        val mesh = assertNotNull(InkStrokeEngine.buildMesh(points, brush, InputToolType.STYLUS))
        // Placed by a transformation (moved and scaled with the lasso)
        val transform = AffineTransform(a = 2f, d = 2f, tx = 5f, ty = -3f)
        val stroke = StrokeElement(mesh = mesh, brushConfig = brush, transform = transform)
        repository.saveStrokes(page, listOf(stroke))

        // Text
        val text = TextElement().apply {
            this.text = "**Hello** $\\frac{a}{b}$"
            x = 12f; y = 30f; width = 80f; height = 14f
            alignment = TextAlignment.CENTER
            autoWidth = true
            color = 0xFF112233.toInt()
            fontSize = 20f
            background = 0xFFD7E8FA.toInt()
        }
        repository.saveText(page, text)

        // Image referencing a document resource
        val resourceId = newElementId()
        repository.saveResource(doc, DocumentResource(resourceId, DocumentResource.ResourceType.IMAGE, "/tmp/image.png"))
        val image = ImageElement().apply {
            this.resourceId = resourceId
            x = 5f; y = 6f; width = 50f; height = 40f; rotation = 15f
        }
        repository.saveImage(page, image)

        // A second page with a custom background, then soft-deleted
        val second = Page(index = 1, widthMm = 148f, heightMm = 210f, background = PageBackground.Grid()).apply {
            hasCustomBackground = true
        }
        second.orderKey = doc.orderKeyAt(1)
        repository.savePage(doc, second)

        val loaded = assertNotNull(repository.loadDocument(doc.id))
        assertEquals(2, loaded.pages.size)
        // What the library tells of the content: the pages, no PDF
        val summary = FileRepository(database).getAllDocumentsWithContentFlow().first().single { it.document.id == doc.id }
        assertEquals(2, summary.pageCount)
        assertFalse(summary.hasPdf)
        assertFalse(loaded.pages[0].hasCustomBackground)
        assertTrue(loaded.pages[0].background is PageBackground.Ruled)
        assertTrue(loaded.pages[1].hasCustomBackground)
        assertTrue(loaded.pages[1].background is PageBackground.Grid)

        val loadedStroke = loaded.pages[0].strokes.single()
        assertEquals(StrokeTool.HIGHLIGHTER, loadedStroke.brushConfig.tool)
        // The stroke as it was drawn and its placement
        assertEquals(transform, loadedStroke.transform)
        assertEquals(stroke.mesh.points, loadedStroke.mesh.points)
        assertEquals(8f, loadedStroke.brushConfig.size)
        assertEquals(4f, loadedStroke.baseBrush.size)
        assertEquals(InputToolType.STYLUS, loadedStroke.mesh.inputToolType)
        assertEquals(0x40FFFF00, loadedStroke.brushConfig.color)

        val loadedText = loaded.pages[0].texts.single()
        assertEquals(text.text, loadedText.text)
        assertEquals(TextAlignment.CENTER, loadedText.alignment)
        assertTrue(loadedText.autoWidth)
        assertEquals(20f, loadedText.fontSize)
        assertEquals(0xFFD7E8FA.toInt(), loadedText.background)

        val loadedImage = loaded.pages[0].images.single()
        assertEquals(15f, loadedImage.rotation)
        assertEquals("/tmp/image.png", loaded.findResource(loadedImage.resourceId)?.path)

        // The identifiers on every device are stored
        assertEquals(doc.id, loaded.id)
        assertEquals(listOf(page.id, second.id), loaded.pages.map { it.id })
        assertEquals(stroke.id, loadedStroke.id)
        assertEquals(text.id, loadedText.id)
        assertEquals(image.id, loadedImage.id)
        assertEquals(resourceId, loadedImage.resourceId)

        // A removed page is kept, hidden, with its content; then put back (undo)
        val removedPage = loaded.pages[1]
        removedPage.removed = Stamp(1L, 0, "device")
        repository.savePage(loaded, removedPage)
        val withoutPage = assertNotNull(repository.loadDocument(doc.id))
        assertEquals(1, withoutPage.pages.size)
        assertEquals(removedPage.removed, withoutPage.removedPages[removedPage.id]?.removed)
        removedPage.removed = null
        removedPage.orderKey = FractionalIndex.between(null, loaded.pages[0].orderKey)
        repository.savePage(loaded, removedPage)
        assertEquals(listOf(second.id, page.id), assertNotNull(repository.loadDocument(doc.id)).pages.map { it.id })

        // A removed stroke is kept, hidden, and shown again (redo) with the same identifier
        loadedStroke.removed = Stamp(2L, 0, "device")
        repository.saveStrokes(page, listOf(loadedStroke))
        val withoutStroke = assertNotNull(repository.loadDocument(doc.id)).pages.single { it.id == page.id }
        assertTrue(withoutStroke.strokes.isEmpty())
        assertEquals(listOf(stroke.id), withoutStroke.removedElements.map { it.id })
        loadedStroke.removed = null
        repository.saveStrokes(page, listOf(loadedStroke))
        assertEquals(stroke.id, assertNotNull(repository.loadDocument(doc.id)).pages.single { it.id == page.id }.strokes.single().id)
    }

    @Test
    fun aDocumentReceivedIsStoredWhole() = runTest {
        // Changed by a session: stamps, removed elements and a removed page
        val document = Document(title = "Received")
        val session = DocumentSession(document, "other-device")
        val strokes = List(3) { i ->
            val points = (0 until 6).map { StrokePoint(10f + i * 20f + it, 20f + it, 0.5f, it * 8L) }
            val brush = BrushConfig(tool = StrokeTool.PRESSURE_PEN, size = 0.5f, color = 0xFF000000.toInt())
            StrokeElement(mesh = assertNotNull(InkStrokeEngine.buildMesh(points, brush, InputToolType.STYLUS)), brushConfig = brush)
        }
        val page = document.pages[0]
        session.submit(AddElements.of(page, strokes))
        session.submit(RemoveElements.of(page, listOf(strokes[1])))
        val second = Page(orderKey = document.orderKeyAt(1))
        session.submit(AddPage.of(second))
        session.submit(RemovePage(second.id))
        // A text changed, on a page removed by a device that had not seen it: the page stays
        val third = Page(orderKey = document.orderKeyAt(1))
        session.submit(AddPage.of(third))
        val text = TextElement().apply { this.text = "written"; x = 10f; y = 10f; width = 40f; height = 8f }
        session.submit(AddElements.of(third, listOf(text)))
        session.submit(UpdateTexts(third.id, listOf(text.toData().copy(text = "changed"))))
        val removal = Stamp(session.clock.next().time + 1, 0, "another-device")
        session.receive(Operation(OperationId("another-device", 1), removal, RemovePage(third.id, Versions.NONE)))

        repository.insertDocument(document, folderId = null)
        val loaded = assertNotNull(repository.loadDocument(document.id))
        assertEquals(document.snapshot(), loaded.snapshot())
        assertEquals(listOf(strokes[1].id), loaded.pages[0].removedElements.map { it.id })
        assertEquals(setOf(second.id), loaded.removedPages.keys)
        assertEquals(listOf(document.pages[0].id, third.id), loaded.pages.map { it.id })
        assertEquals(removal, loaded.pages[1].removed)
    }

    @Test
    fun testTextMarkupPersistence() = runTest {
        val doc = repository.createDocument("Slides", 210f, 297f, PageBackground.Solid())
        val page = doc.pages[0]
        val markup = TextMarkupElement(
            resourceId = "7",
            pdfPageIndex = 2,
            pdfWidthPt = 595f,
            pdfHeightPt = 842f,
            startIndex = 10,
            endIndex = 25,
            text = "hash\nfunctions",
            rects = listOf(Rect(72f, 100f, 198.5f, 124f), Rect(72f, 130f, 144f, 154f)),
            kind = TextMarkupKind.HIGHLIGHT,
            color = 0xFFFFF176.toInt()
        )
        repository.saveTextMarkup(page, markup)

        // A change of style updates the row
        markup.kind = TextMarkupKind.UNDERLINE
        markup.color = 0xFFE53935.toInt()
        repository.saveTextMarkup(page, markup)

        val loaded = assertNotNull(repository.loadDocument(doc.id)).pages[0].markups.single()
        assertEquals(markup.id, loaded.id)
        assertEquals("7", loaded.resourceId)
        assertEquals(2, loaded.pdfPageIndex)
        assertEquals(595f, loaded.pdfWidthPt)
        assertEquals(842f, loaded.pdfHeightPt)
        assertEquals(10, loaded.startIndex)
        assertEquals(25, loaded.endIndex)
        assertEquals(markup.text, loaded.text)
        assertEquals(markup.rects, loaded.rects)
        assertEquals(TextMarkupKind.UNDERLINE, loaded.kind)
        assertEquals(0xFFE53935.toInt(), loaded.color)

        // A removed mark is kept, hidden, and shown again (undo) with the same identifier
        loaded.removed = Stamp(1L, 0, "device")
        repository.saveTextMarkup(page, loaded)
        assertTrue(assertNotNull(repository.loadDocument(doc.id)).pages[0].markups.isEmpty())
        loaded.removed = null
        repository.saveTextMarkup(page, loaded)
        assertEquals(markup.id, assertNotNull(repository.loadDocument(doc.id)).pages[0].markups.single().id)
    }

    @Test
    fun thePreferencesAreKeptAsTextByKey() = runTest {
        val store = RoomDocumentStore(database, InkStrokeModeller)
        assertNull(store.preference("pageboard.editor"))
        store.setPreference("pageboard.editor", "{\"isStylusOnlyMode\":true}")
        store.setPreference("other", "1")
        assertEquals("{\"isStylusOnlyMode\":true}", store.preference("pageboard.editor"))
        store.setPreference("pageboard.editor", "{}")
        assertEquals("{}", store.preference("pageboard.editor"))
        store.setPreference("pageboard.editor", null)
        assertNull(store.preference("pageboard.editor"))
        assertEquals("1", store.preference("other"))
    }

    @Test
    fun testDocumentsFlowAndDeletion() = runTest {
        val files = FileRepository(database)
        val a = repository.createDocument("A", 210f, 297f, PageBackground.Solid())
        repository.createDocument("B", 210f, 297f, PageBackground.Solid())
        assertEquals(2, files.getAllDocumentsFlow().first().size)
        assertTrue(files.isDocumentNameAvailable(a.id, "A renamed"))
        assertFalse(files.isDocumentNameAvailable(a.id, "B"))
        assertTrue(files.deleteDocument(a.id))
        val remaining = files.getAllDocumentsFlow().first()
        assertEquals(listOf("B"), remaining.map { it.name })
        assertNull(repository.loadDocument(a.id))
    }

    @Test
    fun testFolderOperations() = runTest {
        checkFolderOperations(RoomDocumentStore(database, InkStrokeModeller))
    }

    @Test
    fun theTrashIsKept() = runTest {
        checkTrash(RoomDocumentStore(database, InkStrokeModeller))
    }

    @Test
    fun thePlaceOfADocumentGoesWithIt() = runTest {
        checkDocumentPreferencesForgotten(RoomDocumentStore(database, InkStrokeModeller))
    }

    @Test
    fun theOutlineIsTheDocumentWithoutItsStrokes() = runTest {
        checkOutline(RoomDocumentStore(database, InkStrokeModeller))
    }

    @Test
    fun theInkIsReadWithoutModelingTheStrokes() = runTest {
        checkInk(RoomDocumentStore(database, InkStrokeModeller))
    }

    @Test
    fun aStrokeRestyledIsKeptInPlace() = runTest {
        checkRestyledStrokes(RoomDocumentStore(database, InkStrokeModeller))
    }

    @Test
    fun theFingerprintOfAPageChangesWithIt() = runTest {
        checkPageFingerprint(RoomDocumentStore(database, InkStrokeModeller))
    }

    @Test
    fun anOperationFailingLeavesNoneOfItsRows() = runTest {
        val store = RoomDocumentStore(database, InkStrokeModeller)
        val document = store.createDocument("All or none")
        val page = document.pages.single()
        val modifiedAt = store.documents.first().single().modifiedAt
        val stroke = StrokeData(
            id = newElementId(),
            points = listOf(StrokePoint(10f, 10f, 0.5f, 1L), StrokePoint(20f, 12f, 0.5f, 9L)),
            tool = StrokeTool.PRESSURE_PEN,
            size = 0.5f,
            color = 0xFF000000.toInt()
        ).toElement()

        assertFailsWith<IllegalStateException> {
            store.persistence.transaction {
                saveStrokes(page, listOf(stroke))
                touchDocument(document, modifiedAt + 1_000L)
                error("the operation fails before its end")
            }
        }
        assertTrue(assertNotNull(store.loadDocument(document.id)).pages.single().strokes.isEmpty(), "the stroke is not stored")
        assertEquals(modifiedAt, store.documents.first().single().modifiedAt, "nor the time of the change")

        store.persistence.transaction {
            saveStrokes(page, listOf(stroke))
            touchDocument(document, modifiedAt + 1_000L)
        }
        assertEquals(listOf(stroke.id), assertNotNull(store.loadDocument(document.id)).pages.single().strokes.map { it.id })
        assertEquals(modifiedAt + 1_000L, store.documents.first().single().modifiedAt)
    }

    @Test
    fun aTextCutInTheMiddleOfACharacterIsReadBack() = runTest {
        val document = repository.createDocument("Pubkey", 210f, 297f, PageBackground.Solid())
        // The text of a PDF cut between the two halves of a mathematical letter (𝐢 is 𝐢)
        val cut = "the period of 𝑚𝑥 mod 𝐢\uD835"
        repository.appendOperation(document, Operation(OperationId("bob", 1), Stamp(1, 0, "bob"), RenameDocument(cut)))
        // The half alone is stored as U+FFFD, the quote after it kept
        val read = repository.operationsAfter(document.id, emptyMap()).single().change
        assertEquals(RenameDocument(cut.dropLast(1) + "�"), read)
    }

    @Test
    fun aHalfOfALetterAloneIsStoredWithoutTheCharacterAfterIt() = runTest {
        val files = FileRepository(database)
        val names = mapOf(
            "end \uD835" to "end �",
            "\uDC22 start" to "� start",
            "mid \uD835x mid" to "mid �x mid",
            "pair 𝐢 kept" to "pair 𝐢 kept"
        )
        val ids = names.keys.associateWith { repository.createDocument(it, 210f, 297f, PageBackground.Solid()).id }
        val stored = files.getAllDocumentsFlow().first().associate { it.id to it.name }
        for ((name, expected) in names) assertEquals(expected, stored[ids[name]])
    }

    @Test
    fun aMarkWithAWellFormedTextIsReadBackAsItWas() = runTest {
        // The operation signed again after a restart is the one signed before
        val document = repository.createDocument("Pubkey", 210f, 297f, PageBackground.Solid())
        val mark = TextMarkupElement(
            resourceId = "pdf", pdfPageIndex = 0, pdfWidthPt = 595f, pdfHeightPt = 842f, startIndex = 0, endIndex = 5,
            text = wellFormed("mod \uD835"), rects = listOf(Rect(0f, 0f, 1f, 1f)), kind = TextMarkupKind.HIGHLIGHT, color = 0
        )
        val operation = Operation(OperationId("bob", 1), Stamp(1, 0, "bob"), AddElements("page", listOf(mark.toData())))
        repository.appendOperation(document, operation)
        assertEquals(operation, repository.operationsAfter(document.id, emptyMap()).single())
    }

    @Test
    fun aChangeDamagedByTheDriverBeforeIsReadBack() = runTest {
        val document = repository.createDocument("Pubkey", 210f, 297f, PageBackground.Solid())
        // What the driver stored for a title ending with \uD835: the half and the closing quote made
        // one letter, the same as the whole one before it, and the quote lost
        val damaged = "{\"type\":\"renameDocument\",\"title\":\"mod $LETTER$LETTER}"
        database.operationDao().insert(OperationEntity(document.id, "bob", 1, Stamp(1, 0, "bob"), damaged))
        assertEquals(RenameDocument("mod $LETTER\uFFFD"), repository.operationsAfter(document.id, emptyMap()).single().change)
        // Repaired as it is read only
        assertEquals(damaged, database.operationDao().getAfter(document.id, "bob", 0).single().change)
    }

    @Test
    fun aChangeBeyondRepairFailsAsItIs() = runTest {
        // No such letter, letters that do not mend it, too many of them
        for (title in listOf("cut", "mod $LETTER cut", LETTER.repeat(11))) {
            val document = repository.createDocument("Pubkey", 210f, 297f, PageBackground.Solid())
            val damaged = "{\"type\":\"renameDocument\",\"title\":\"$title}"
            database.operationDao().insert(OperationEntity(document.id, "bob", 1, Stamp(1, 0, "bob"), damaged))
            assertFailsWith<SerializationException>(title) { repository.operationsAfter(document.id, emptyMap()) }
            assertEquals(damaged, database.operationDao().getAfter(document.id, "bob", 0).single().change)
        }
    }

    @Test
    fun theDamagedRowsOfASharedFolderAreReadBack() = runTest {
        val store = RoomDocumentStore(database, InkStrokeModeller)
        store.saveSpace(StoredSpace("space", null, "", false))
        val item = "{\"id\":\"a\",\"name\":\"mod $LETTER}"
        val change = "{\"type\":\"addFolder\",\"id\":\"a\",\"name\":\"mod $LETTER,\"parent\":null}"
        database.spaceDao().upsertItems(listOf(CatalogItemEntity("space", "a", item)))
        database.spaceDao().insertOperation(CatalogOperationEntity("space", "bob", 1, Stamp(1, 0, "bob"), change))
        assertEquals("mod \uFFFD", store.catalogItems("space").single().name)
        assertEquals(AddFolder("a", "mod \uFFFD", null), store.catalogOperationsAfter("space", emptyMap()).single().change)
        assertEquals(item, database.spaceDao().items("space").single().item)
    }

    @Test
    fun theVersionVectorsOfManyDocumentsAreTheOnesOfEachOne() = runTest {
        val store = RoomDocumentStore(database, InkStrokeModeller)
        val logged = store.createDocument("Logged")
        val compacted = store.createDocument("Compacted")
        val empty = store.createDocument("Empty")
        fun operation(replica: String, sequence: Long) = Operation(OperationId(replica, sequence), Stamp(sequence, 0, replica), RenameDocument("Title $sequence"))
        for (sequence in 1L..3L) store.persistence.appendOperation(logged, operation("bob", sequence))
        store.persistence.appendOperation(logged, operation("cy", 1L))
        for (sequence in 1L..4L) store.persistence.appendOperation(compacted, operation("bob", sequence))
        store.persistence.appendOperation(compacted, operation("cy", 2L))
        // Some of its operations no longer in the log, still counted
        store.compactOperations(compacted.id, mapOf("bob" to 3L, "cy" to 2L))
        store.flush()

        val ids = listOf(logged.id, compacted.id, empty.id, "missing")
        val vectors = store.versionVectors(ids)
        assertEquals(ids.associateWith { store.versionVector(it) }, vectors)
        assertEquals(mapOf("bob" to 3L, "cy" to 1L), vectors[logged.id])
        assertEquals(mapOf("bob" to 4L, "cy" to 2L), vectors[compacted.id])
        assertEquals(emptyMap(), vectors[empty.id])
    }

    @Test
    fun theProofsOfTheOperationsAreKept() = runTest {
        checkOperationProofs(RoomDocumentStore(database, InkStrokeModeller)) { RoomDocumentStore(database, InkStrokeModeller) }
    }

    @Test
    fun theReplicasAreBoundAndKept() = runTest {
        checkReplicas(RoomDocumentStore(database, InkStrokeModeller)) { RoomDocumentStore(database, InkStrokeModeller) }
    }

    @Test
    fun theSpacesAreKept() = runTest {
        checkSpaceStore(RoomDocumentStore(database, InkStrokeModeller)) { RoomDocumentStore(database, InkStrokeModeller) }
    }

    @Test
    fun aCatalogOfBeforeIsCompletedFromItsLog() = runTest {
        checkCatalogOfBefore(RoomDocumentStore(database, InkStrokeModeller), backgroundScope) { RoomDocumentStore(database, InkStrokeModeller) }
    }

    @Test
    fun aFolderIsSharedBetweenTwoDevices() = runTest {
        val other = createPageboardDatabase(getInMemoryDatabaseBuilder())
        try {
            checkSharedFolders(RoomDocumentStore(database, InkStrokeModeller), RoomDocumentStore(other, InkStrokeModeller), backgroundScope)
        } finally {
            other.close()
        }
    }

    @Test
    fun anElementOfAnApplicationIsStoredWithItsBytes() = runTest {
        val doc = repository.createDocument("Shapes", 210f, 297f, PageBackground.Solid())
        val page = doc.pages[0]
        val element = CustomElement("com.example.shape").apply {
            version = 2
            payload = byteArrayOf(9, 8, 7)
            x = 10f
            y = 20f
            width = 30f
            height = 40f
            rotation = 15f
        }
        page.add(element)
        repository.saveCustomElement(page, element)

        // Stored as it is: the store never reads the value
        val loaded = assertNotNull(repository.loadDocument(doc.id)).pages[0].customElements.single()
        assertEquals("com.example.shape", loaded.type)
        assertEquals(2, loaded.version)
        assertContentEquals(byteArrayOf(9, 8, 7), loaded.payload)
        assertEquals(Rect(10f, 20f, 40f, 60f), Rect(loaded.x, loaded.y, loaded.x + loaded.width, loaded.y + loaded.height))
        assertEquals(15f, loaded.rotation)
        assertEquals(element.order, loaded.order)
    }

    @Test
    fun resourcesInsideResourcesDirectoryAreStoredRelativeAndRefCounted() = runTest {
        val pdfPath = newResourcePath("test_rel", "pdf")
        assertTrue(PlatformFiles.writeBytes(pdfPath, byteArrayOf(1, 2, 3, 4)))
        val relativeName = PlatformFiles.name(pdfPath)
        val hash = "shared-pdf-hash"
        try {
            val store = RoomDocumentStore(database, InkStrokeModeller)
            val first = store.createDocument("First")
            val second = store.createDocument("Second")
            val resource1 = DocumentResource(newElementId(), DocumentResource.ResourceType.PDF, pdfPath, hash)
            val resource2 = DocumentResource(newElementId(), DocumentResource.ResourceType.PDF, pdfPath, hash)
            val color = DocumentResource(newElementId(), DocumentResource.ResourceType.COLOR, "#FF00FF")
            val external = DocumentResource(newElementId(), DocumentResource.ResourceType.PDF, "/tmp/external.pdf", "ext-hash")

            repository.saveResource(first, resource1)
            repository.saveResource(first, color)
            repository.saveResource(first, external)
            repository.saveResource(second, resource2)

            val storedFirst = database.resourceDao().getResourcesForDocument(first.id).associateBy { it.id }
            assertEquals(relativeName, storedFirst.getValue(resource1.id).uri)
            assertEquals("#FF00FF", storedFirst.getValue(color.id).uri)
            assertEquals("/tmp/external.pdf", storedFirst.getValue(external.id).uri)

            val loaded = assertNotNull(store.loadDocument(first.id))
            assertEquals(pdfPath, loaded.findResource(resource1.id)?.path)
            assertEquals("#FF00FF", loaded.findResource(color.id)?.path)
            assertEquals("/tmp/external.pdf", loaded.findResource(external.id)?.path)
            assertEquals(pdfPath, assertNotNull(store.loadOutline(first.id)).findResource(resource1.id)?.path)
            assertEquals(pdfPath, assertNotNull(store.loadPage(first.id, 0)).resources.first { it.id == resource1.id }.path)
            assertEquals(pdfPath, repository.fileWithContent(hash))

            assertTrue(store.deleteDocument(first.id))
            assertTrue(PlatformFiles.exists(pdfPath), "second document still references the stored relative URI")
            assertTrue(store.deleteDocument(second.id))
            assertFalse(PlatformFiles.exists(pdfPath), "last referencing document deleted")
        } finally {
            PlatformFiles.delete(pdfPath)
        }
    }
}

/** A mathematical letter whose second half is what the driver made of a quote. */
private const val LETTER = "\uD835\uDC22"
