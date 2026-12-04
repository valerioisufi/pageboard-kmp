package io.github.valerioisufi.pageboard.store.room

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import io.github.valerioisufi.pageboard.ink.InkStrokeModeller
import io.github.valerioisufi.pageboard.model.PageLayerData
import io.github.valerioisufi.pageboard.model.Stamp
import io.github.valerioisufi.pageboard.model.change.AddElements
import io.github.valerioisufi.pageboard.model.change.AssignElementsLayer
import io.github.valerioisufi.pageboard.model.change.BoxPlacement
import io.github.valerioisufi.pageboard.model.change.LockElements
import io.github.valerioisufi.pageboard.model.change.OperationId
import io.github.valerioisufi.pageboard.model.change.PlaceElements
import io.github.valerioisufi.pageboard.model.change.TextData
import io.github.valerioisufi.pageboard.model.change.TextPlacement
import io.github.valerioisufi.pageboard.model.change.UpdateTexts
import io.github.valerioisufi.pageboard.model.change.UpsertPageLayer
import io.github.valerioisufi.pageboard.platform.PlatformFiles
import io.github.valerioisufi.pageboard.platform.ResourcePaths
import io.github.valerioisufi.pageboard.store.OpenDocuments
import io.github.valerioisufi.pageboard.store.room.db.PAGEBOARD_DATABASE_MIGRATIONS
import io.github.valerioisufi.pageboard.store.room.db.PageboardDatabase
import io.github.valerioisufi.pageboard.store.room.db.Migration18To19
import io.github.valerioisufi.pageboard.store.room.db.Migration19To20
import io.github.valerioisufi.pageboard.store.room.db.Migration20To21
import io.github.valerioisufi.pageboard.store.room.db.Migration21To22
import io.github.valerioisufi.pageboard.store.room.db.Migration22To23
import io.github.valerioisufi.pageboard.store.room.db.Migration23To24
import io.github.valerioisufi.pageboard.store.room.db.Migration24To25
import io.github.valerioisufi.pageboard.store.room.db.Migration25To26
import io.github.valerioisufi.pageboard.store.room.db.Migration26To27
import io.github.valerioisufi.pageboard.store.room.db.Migration27To28
import io.github.valerioisufi.pageboard.store.room.db.Migration28To29
import io.github.valerioisufi.pageboard.store.room.db.Migration29To30
import io.github.valerioisufi.pageboard.model.change.ChangeAuthor
import io.github.valerioisufi.pageboard.model.change.Operation
import io.github.valerioisufi.pageboard.model.change.RenameDocument
import io.github.valerioisufi.pageboard.store.space.SpaceLibrary
import io.github.valerioisufi.pageboard.store.room.db.createPageboardDatabase
import io.github.valerioisufi.pageboard.store.room.repository.DocumentRepository
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json

/**
 * The migrations of the database: a database of every version from 16 keeps its documents and its
 * preferences (its pages their look), a database without a migration is not opened (and not
 * dropped).
 */
class PageboardDatabaseMigrationTest {

    private val directory: Path = Files.createTempDirectory("pageboard-migration")
    private val databaseFile: Path = directory.resolve("database.db")

    private val helper = MigrationTestHelper(
        schemaDirectoryPath = Path.of("schemas"),
        databasePath = databaseFile,
        driver = BundledSQLiteDriver(),
        databaseClass = PageboardDatabase::class
    )

    @AfterTest
    fun tearDown() {
        directory.toFile().deleteRecursively()
    }

    @Test
    fun theDocumentsAndThePreferencesOfVersion16AreKept() = runTest {
        helper.createDatabase(16).use { connection ->
            connection.execSQL(
                "INSERT INTO documents (id, name, folderId, createdAt, modifiedAt, lastOpenedAt, defaultBackground, " +
                    "defaultWidth, defaultHeight, defaultsVersion, titleVersion) VALUES ('$DOCUMENT', 'Lectures', NULL, " +
                    "1, 2, NULL, '{\"type\":\"Solid\"}', 210.0, 297.0, '$STAMP', '$STAMP')"
            )
            connection.execSQL(
                "INSERT INTO pages (id, documentId, orderKey, width, height, background, added, removed, orderVersion, " +
                    "formatVersion, contentVersions, removalSaw) VALUES ('$PAGE', '$DOCUMENT', 'k', 297.0, 210.0, NULL, " +
                    "'$STAMP', NULL, '$STAMP', '$STAMP', '', NULL)"
            )
            connection.execSQL(
                "INSERT INTO user_preferences VALUES (1, 1, 'TEXT_MARKUP', 11.0, -14722394, 'CENTER', 0, " +
                    "'[{\"sizeMm\":0.5,\"color\":-15066088,\"family\":\"PRESSURE_PEN\"}]', '[]', '[]', '[]', " +
                    "'[{\"sizeMm\":0.0,\"color\":-2999493,\"family\":\"UNDERLINE\"}]')"
            )
        }

        helper.runMigrationsAndValidate(26, PAGEBOARD_DATABASE_MIGRATIONS.toList()).close()

        val database = createPageboardDatabase(Room.databaseBuilder<PageboardDatabase>(databaseFile.toString()))
        try {
            val store = RoomDocumentStore(database, InkStrokeModeller)
            val document = assertNotNull(store.loadDocument(DOCUMENT))
            assertEquals("Lectures", document.title)
            assertEquals(listOf(PAGE), document.pages.map { it.id })
            assertEquals(
                Json.parseToJsonElement(
                    """
                    {"isStylusOnlyMode":true,"lastSelectedTool":"TEXT_MARKUP",
                     "textDefaults":{"fontSize":11.0,"color":-14722394,"alignment":"CENTER"},"isSnapEnabled":false,
                     "presets":{"INK_PEN":[{"sizeMm":0.5,"color":-15066088,"family":"PRESSURE_PEN"}],
                                "TEXT_MARKUP":[{"sizeMm":0.0,"color":-2999493,"family":"HIGHLIGHTER","markup":"UNDERLINE"}]}}
                    """
                ),
                Json.parseToJsonElement(assertNotNull(store.preference("pageboard.editor")))
            )
        } finally {
            database.close()
        }
    }

    @Test
    fun theOperationsOfVersion18AreKeptAndTheirProofsCanBe() = runTest {
        helper.createDatabase(18).use { connection ->
            connection.execSQL(
                "INSERT INTO documents (id, name, folderId, createdAt, modifiedAt, lastOpenedAt, defaultBackground, " +
                    "defaultWidth, defaultHeight, defaultsVersion, titleVersion) VALUES ('$DOCUMENT', 'Lectures', NULL, " +
                    "1, 2, NULL, '{\"type\":\"Solid\"}', 210.0, 297.0, '$STAMP', '$STAMP')"
            )
            connection.execSQL(
                "INSERT INTO operations (documentId, replica, sequence, stamp, change) VALUES ('$DOCUMENT', 'bob', 1, " +
                    "'$STAMP', '{\"type\":\"renameDocument\",\"title\":\"Physics\"}')"
            )
        }

        helper.runMigrationsAndValidate(19, listOf(Migration18To19)).close()

        val database = createPageboardDatabase(Room.databaseBuilder<PageboardDatabase>(databaseFile.toString()))
        try {
            val store = RoomDocumentStore(database, InkStrokeModeller)
            assertEquals(mapOf("bob" to 1L), store.versionVector(DOCUMENT))
            val operation = store.operationsAfter(DOCUMENT, emptyMap()).single()
            assertEquals(OperationId("bob", 1), operation.id)
            assertTrue(store.proofs(DOCUMENT, listOf(operation.id)).isEmpty())
            store.saveProofs(DOCUMENT, mapOf(operation.id to byteArrayOf(1, 2, 3)))
            assertContentEquals(byteArrayOf(1, 2, 3), store.proofs(DOCUMENT, listOf(operation.id))[operation.id])
        } finally {
            database.close()
        }
    }

    @Test
    fun theElementsOfVersion19KeepTheirStackAndGetTheirOrderRegister() = runTest {
        // An element of every kind, stamped so that the stamps mix the kinds: the newest is a
        // PDF page, the oldest a stroke (each kind was painted in its layer)
        fun order(time: Long) = "${stamp(time)}/00000000"
        helper.createDatabase(19).use { connection ->
            connection.execSQL(
                "INSERT INTO documents (id, name, folderId, createdAt, modifiedAt, lastOpenedAt, defaultBackground, " +
                    "defaultWidth, defaultHeight, defaultsVersion, titleVersion) VALUES ('$DOCUMENT', 'Lectures', NULL, " +
                    "1, 2, NULL, '{\"type\":\"Solid\"}', 210.0, 297.0, '$STAMP', '$STAMP')"
            )
            connection.execSQL(
                "INSERT INTO pages (id, documentId, orderKey, width, height, background, added, removed, orderVersion, " +
                    "formatVersion, contentVersions, removalSaw) VALUES ('$PAGE', '$DOCUMENT', 'k', 210.0, 297.0, NULL, " +
                    "'$STAMP', NULL, '$STAMP', '$STAMP', '', NULL)"
            )
            connection.execSQL(
                "INSERT INTO strokes (id, pageId, orderKey, color, size, toolType, brushFamily, inputs, transform, added, " +
                    "removed, placed, updated) VALUES ('stroke', '$PAGE', '${order(100)}', -16777216, 0.5, 'STYLUS', " +
                    "'PRESSURE_PEN', X'', '1.0,0.0,0.0,1.0,0.0,0.0', '${stamp(100)}', NULL, '${stamp(150)}', '${stamp(100)}')"
            )
            connection.execSQL(
                "INSERT INTO texts (id, pageId, orderKey, text, x, y, width, height, rotation, color, fontSize, alignment, " +
                    "autoWidth, added, removed, placed, updated, contentVersions) VALUES ('text', '$PAGE', '${order(200)}', " +
                    "'waves', 0.0, 0.0, 40.0, 10.0, 0.0, -16777216, 16.0, 'START', 0, '${stamp(200)}', NULL, '${stamp(200)}', " +
                    "'${stamp(200)}', '')"
            )
            connection.execSQL(
                "INSERT INTO images (id, pageId, orderKey, resourceId, x, y, width, height, rotation, added, removed, " +
                    "placed, updated) VALUES ('image', '$PAGE', '${order(500)}', 'r', 0.0, 0.0, 20.0, 20.0, 0.0, " +
                    "'${stamp(500)}', NULL, '${stamp(500)}', '${stamp(500)}')"
            )
            connection.execSQL(
                "INSERT INTO custom_elements (id, pageId, orderKey, type, version, payload, x, y, width, height, rotation, " +
                    "added, removed, placed, updated) VALUES ('custom', '$PAGE', '${order(300)}', 'com.example.shape', 1, " +
                    "X'', 0.0, 0.0, 20.0, 20.0, 0.0, '${stamp(300)}', NULL, '${stamp(300)}', '${stamp(300)}')"
            )
            connection.execSQL(
                "INSERT INTO pdfs (id, pageId, orderKey, resourceId, pdfPageIndex, added, removed, placed, updated) " +
                    "VALUES ('pdf', '$PAGE', '${order(600)}', 'r', 0, '${stamp(600)}', NULL, '${stamp(600)}', '${stamp(600)}')"
            )
            connection.execSQL(
                "INSERT INTO text_markups (id, pageId, orderKey, resourceId, pdfPageIndex, pdfWidth, pdfHeight, startIndex, " +
                    "endIndex, text, rects, kind, color, added, removed, placed, updated) VALUES ('markup', '$PAGE', " +
                    "'${order(50)}', 'r', 0, 595.0, 842.0, 0, 4, 'wave', '[0.0,0.0,10.0,10.0]', 'HIGHLIGHT', 0, " +
                    "'${stamp(50)}', NULL, '${stamp(50)}', '${stamp(50)}')"
            )
        }

        helper.runMigrationsAndValidate(20, listOf(Migration19To20)).close()

        val database = createPageboardDatabase(Room.databaseBuilder<PageboardDatabase>(databaseFile.toString()))
        try {
            val page = assertNotNull(RoomDocumentStore(database, InkStrokeModeller).loadDocument(DOCUMENT)).pages.single()
            // The look it had: each kind in its layer
            assertEquals(listOf("pdf", "markup", "image", "custom", "text", "stroke"), page.snapshotContent().paintOrder.map { it.id })
            for (element in page.elements()) assertEquals(element.placed, element.ordered, element.id)
            assertEquals(stamp(150), page.find("stroke")?.ordered)
        } finally {
            database.close()
        }
    }

    @Test
    fun theTextsOfVersion20StayWhereTheyAreWithoutTheirHeight() = runTest {
        helper.createDatabase(20).use { connection ->
            connection.execSQL(
                "INSERT INTO documents (id, name, folderId, createdAt, modifiedAt, lastOpenedAt, defaultBackground, " +
                    "defaultWidth, defaultHeight, defaultsVersion, titleVersion) VALUES ('$DOCUMENT', 'Lectures', NULL, " +
                    "1, 2, NULL, '{\"type\":\"Solid\"}', 210.0, 297.0, '$STAMP', '$STAMP')"
            )
            connection.execSQL(
                "INSERT INTO pages (id, documentId, orderKey, width, height, background, added, removed, orderVersion, " +
                    "formatVersion, contentVersions, removalSaw) VALUES ('$PAGE', '$DOCUMENT', 'k', 210.0, 297.0, NULL, " +
                    "'$STAMP', NULL, '$STAMP', '$STAMP', '', NULL)"
            )
            // Upright, and turned by a quarter around the middle of its box of 40 x 10 mm
            for ((id, y, rotation) in listOf(Triple("upright", 20.0, 0.0), Triple("turned", 50.0, 90.0))) {
                connection.execSQL(
                    "INSERT INTO texts (id, pageId, orderKey, text, x, y, width, height, rotation, color, fontSize, alignment, " +
                        "autoWidth, added, removed, placed, ordered, updated, contentVersions) VALUES ('$id', '$PAGE', " +
                        "'$STAMP/00000000', 'waves', 10.0, $y, 40.0, 10.0, $rotation, -16777216, 16.0, 'START', 0, '$STAMP', " +
                        "NULL, '$STAMP', '$STAMP', '$STAMP', '')"
                )
            }
            // Following their width, a box of 30 mm on a page of 210 mm, in each alignment
            for ((id, x, alignment) in listOf(Triple("start", 10.0, "START"), Triple("center", 90.0, "CENTER"), Triple("end", 150.0, "END"))) {
                connection.execSQL(
                    "INSERT INTO texts (id, pageId, orderKey, text, x, y, width, height, rotation, color, fontSize, alignment, " +
                        "autoWidth, added, removed, placed, ordered, updated, contentVersions) VALUES ('$id', '$PAGE', " +
                        "'$STAMP/00000000', 'waves', $x, 100.0, 30.0, 10.0, 0.0, -16777216, 16.0, '$alignment', 1, '$STAMP', " +
                        "NULL, '$STAMP', '$STAMP', '$STAMP', '')"
                )
            }
            val changes = listOf(
                """{"type":"addElements","pageId":"$PAGE","elements":[{"type":"text","id":"turned","text":"waves","x":10.0,""" +
                    """"y":50.0,"width":40.0,"height":10.0,"rotation":90.0,"color":-16777216,"fontSize":16.0}]}""",
                """{"type":"placeElements","pageId":"$PAGE","placements":[{"type":"box","id":"turned","x":10.0,"y":50.0,""" +
                    """"width":40.0,"height":10.0,"rotation":90.0,"fontSize":16.0,"autoWidth":true},{"type":"box","id":"image",""" +
                    """"x":1.0,"y":2.0,"width":3.0,"height":4.0,"rotation":90.0}]}""",
                """{"type":"updateTexts","pageId":"$PAGE","texts":[{"id":"upright","text":"changed","x":10.0,""" +
                    """"y":20.0,"width":40.0,"height":10.0,"color":-16777216,"fontSize":16.0}]}"""
            )
            for ((sequence, change) in changes.withIndex()) {
                connection.execSQL(
                    "INSERT INTO operations (documentId, replica, sequence, stamp, change) VALUES ('$DOCUMENT', 'bob', " +
                        "${sequence + 1}, '$STAMP', '$change')"
                )
            }
        }

        helper.runMigrationsAndValidate(21, listOf(Migration20To21)).close()

        val database = createPageboardDatabase(Room.databaseBuilder<PageboardDatabase>(databaseFile.toString()))
        try {
            val store = RoomDocumentStore(database, InkStrokeModeller)
            val page = assertNotNull(store.loadDocument(DOCUMENT)).pages.single()
            val upright = page.texts.single { it.id == "upright" }
            assertEquals(10f to 20f, upright.x to upright.y, "an upright text where it was")
            // Its middle was (30, 55): its corner, turned by a quarter, is 5 mm right of it and 20 mm above
            val turned = page.texts.single { it.id == "turned" }
            assertEquals(35f, turned.x, 1e-4f)
            assertEquals(35f, turned.y, 1e-4f)
            assertEquals(90f, turned.rotation)
            turned.height = 10f
            assertEquals(30f, turned.centerX, 1e-4f, "its box where it was, as high as before")
            assertEquals(55f, turned.centerY, 1e-4f)

            // Their room, from the side of their alignment to the margin: their lines where they were
            fun room(id: String) = page.texts.single { it.id == id }.let { it.x to it.width }
            assertEquals(10f to 195f, room("start"))
            assertEquals(5f to 200f, room("center"), "as wide on both sides of its middle (105 mm)")
            assertEquals(5f to 175f, room("end"), "up to its right edge (180 mm)")

            val (added, placed, updated) = store.operationsAfter(DOCUMENT, emptyMap()).map { it.change }
            val text = assertIs<TextData>(assertIs<AddElements>(added).elements.single())
            assertEquals(35f to 35f, text.x to text.y)
            val (textPlacement, imagePlacement) = assertIs<PlaceElements>(placed).placements
            assertEquals(TextPlacement("turned", 35f, 35f, 40f, 90f, 16f, autoWidth = true), textPlacement)
            assertEquals(BoxPlacement("image", 1f, 2f, 3f, 4f, 90f), imagePlacement, "an image as it was")
            assertEquals(10f to 20f, assertIs<UpdateTexts>(updated).texts.single().let { it.x to it.y })
        } finally {
            database.close()
        }
    }

    @Test
    fun theDocumentsAndFoldersOfVersion21StayOutOfTheTrash() = runTest {
        helper.createDatabase(21).use { connection ->
            connection.execSQL("INSERT INTO folders (id, name, parentId, createdAt, modifiedAt) VALUES ('$FOLDER', 'Physics', NULL, 1, 2)")
            connection.execSQL(
                "INSERT INTO documents (id, name, folderId, createdAt, modifiedAt, lastOpenedAt, defaultBackground, " +
                    "defaultWidth, defaultHeight, defaultsVersion, titleVersion) VALUES ('$DOCUMENT', 'Lectures', '$FOLDER', " +
                    "1, 2, NULL, '{\"type\":\"Solid\"}', 210.0, 297.0, '$STAMP', '$STAMP')"
            )
            connection.execSQL(
                "INSERT INTO pages (id, documentId, orderKey, width, height, background, added, removed, orderVersion, " +
                    "formatVersion, contentVersions, removalSaw) VALUES ('$PAGE', '$DOCUMENT', 'k', 210.0, 297.0, NULL, " +
                    "'$STAMP', NULL, '$STAMP', '$STAMP', '', NULL)"
            )
            connection.execSQL("INSERT INTO shared_documents (documentId, secret, readOnly) VALUES ('$DOCUMENT', 'secret', 0)")
        }

        helper.runMigrationsAndValidate(22, listOf(Migration21To22)).close()

        val database = createPageboardDatabase(Room.databaseBuilder<PageboardDatabase>(databaseFile.toString()))
        try {
            val store = RoomDocumentStore(database, InkStrokeModeller)
            val summary = store.documents.first().single()
            assertEquals("Lectures" to FOLDER, summary.name to summary.folderId)
            assertTrue(summary.isShared)
            assertEquals(listOf("Physics"), store.folders.first().map { it.name })
            assertTrue(store.trash.first().isEmpty())
            assertEquals(listOf(PAGE), assertNotNull(store.loadDocument(DOCUMENT)).pages.map { it.id })
            assertEquals(mapOf(DOCUMENT to "secret"), store.sharingSecrets())

            // The trash works on what was migrated
            assertTrue(store.trashFolder(FOLDER))
            assertEquals(setOf(DOCUMENT), store.trash.first().single().documentIds)
            assertEquals("Physics", store.restore(FOLDER))
            assertEquals(listOf(DOCUMENT), store.documents.first().map { it.id })
        } finally {
            database.close()
        }
    }

    @Test
    fun theTextsOfVersion22AreKeptWithoutAFillAndTakeOne() = runTest {
        helper.createDatabase(22).use { connection ->
            connection.execSQL(
                "INSERT INTO documents (id, name, folderId, createdAt, modifiedAt, lastOpenedAt, defaultBackground, " +
                    "defaultWidth, defaultHeight, defaultsVersion, titleVersion, trashedAt) VALUES ('$DOCUMENT', 'Lectures', NULL, " +
                    "1, 2, NULL, '{\"type\":\"Solid\"}', 210.0, 297.0, '$STAMP', '$STAMP', NULL)"
            )
            connection.execSQL(
                "INSERT INTO pages (id, documentId, orderKey, width, height, background, added, removed, orderVersion, " +
                    "formatVersion, contentVersions, removalSaw) VALUES ('$PAGE', '$DOCUMENT', 'k', 210.0, 297.0, NULL, " +
                    "'$STAMP', NULL, '$STAMP', '$STAMP', '', NULL)"
            )
            connection.execSQL(
                "INSERT INTO texts (id, pageId, orderKey, text, x, y, width, rotation, color, fontSize, alignment, " +
                    "autoWidth, added, removed, placed, ordered, updated, contentVersions) VALUES ('note', '$PAGE', " +
                    "'$STAMP/00000000', '- limits\n  of a function', 10.0, 20.0, 40.0, 0.0, -16777216, 16.0, 'START', 0, '$STAMP', " +
                    "NULL, '$STAMP', '$STAMP', '$STAMP', '')"
            )
            // A text written by a version before the fill, in the log
            connection.execSQL(
                "INSERT INTO operations (documentId, replica, sequence, stamp, change) VALUES ('$DOCUMENT', 'bob', 1, '$STAMP', " +
                    "'{\"type\":\"updateTexts\",\"pageId\":\"$PAGE\",\"texts\":[{\"id\":\"note\",\"text\":\"changed\",\"x\":10.0," +
                    "\"y\":20.0,\"width\":40.0,\"color\":-16777216,\"fontSize\":16.0}]}')"
            )
        }

        helper.runMigrationsAndValidate(23, listOf(Migration22To23)).close()

        val database = createPageboardDatabase(Room.databaseBuilder<PageboardDatabase>(databaseFile.toString()))
        try {
            val store = RoomDocumentStore(database, InkStrokeModeller)
            val document = assertNotNull(store.loadDocument(DOCUMENT))
            val text = document.pages.single().texts.single()
            assertEquals("- limits\n  of a function" to null, text.text to text.background, "kept, without a fill")
            assertEquals(null, assertIs<UpdateTexts>(store.operationsAfter(DOCUMENT, emptyMap()).single().change).texts.single().background)

            // A fill kept and read again
            text.background = 0xFFFFF1B8.toInt()
            DocumentRepository(database, InkStrokeModeller).saveText(document.pages.single(), text)
            val again = assertNotNull(store.loadDocument(DOCUMENT)).pages.single().texts.single()
            assertEquals(0xFFFFF1B8.toInt(), again.background)
        } finally {
            database.close()
        }
    }

    @Test
    fun theTextsOfVersion23AreInNoChainAndTakeOne() = runTest {
        helper.createDatabase(23).use { connection ->
            connection.execSQL(
                "INSERT INTO documents (id, name, folderId, createdAt, modifiedAt, lastOpenedAt, defaultBackground, " +
                    "defaultWidth, defaultHeight, defaultsVersion, titleVersion, trashedAt) VALUES ('$DOCUMENT', 'Lectures', NULL, " +
                    "1, 2, NULL, '{\"type\":\"Solid\"}', 210.0, 297.0, '$STAMP', '$STAMP', NULL)"
            )
            connection.execSQL(
                "INSERT INTO pages (id, documentId, orderKey, width, height, background, added, removed, orderVersion, " +
                    "formatVersion, contentVersions, removalSaw) VALUES ('$PAGE', '$DOCUMENT', 'k', 210.0, 297.0, NULL, " +
                    "'$STAMP', NULL, '$STAMP', '$STAMP', '', NULL)"
            )
            connection.execSQL(
                "INSERT INTO texts (id, pageId, orderKey, text, x, y, width, rotation, color, fontSize, alignment, " +
                    "autoWidth, background, added, removed, placed, ordered, updated, contentVersions) VALUES ('note', '$PAGE', " +
                    "'$STAMP/00000000', 'a long note', 10.0, 20.0, 40.0, 0.0, -16777216, 16.0, 'START', 0, -3656, '$STAMP', " +
                    "NULL, '$STAMP', '$STAMP', '$STAMP', '')"
            )
        }

        helper.runMigrationsAndValidate(24, listOf(Migration23To24)).close()

        val database = createPageboardDatabase(Room.databaseBuilder<PageboardDatabase>(databaseFile.toString()))
        try {
            val store = RoomDocumentStore(database, InkStrokeModeller)
            val document = assertNotNull(store.loadDocument(DOCUMENT))
            val text = document.pages.single().texts.single()
            assertEquals(Triple("a long note", null, false), Triple(text.text, text.next, text.continuesLine), "kept, in no chain")
            assertEquals(-3656, text.background, "its fill kept")

            text.next = "following"
            text.continuesLine = true
            DocumentRepository(database, InkStrokeModeller).saveText(document.pages.single(), text)
            val again = assertNotNull(store.loadDocument(DOCUMENT)).pages.single().texts.single()
            assertEquals("following" to true, again.next to again.continuesLine)
        } finally {
            database.close()
        }
    }

    @Test
    fun theLibraryOfVersion24IsKeptAndItsFoldersCanBeShared() = runTest {
        helper.createDatabase(24).use { connection ->
            connection.execSQL("INSERT INTO folders (id, name, parentId, createdAt, modifiedAt, trashedAt) VALUES ('$FOLDER', 'Physics', NULL, 1, 2, NULL)")
            connection.execSQL(
                "INSERT INTO documents (id, name, folderId, createdAt, modifiedAt, lastOpenedAt, defaultBackground, " +
                    "defaultWidth, defaultHeight, defaultsVersion, titleVersion, trashedAt) VALUES ('$DOCUMENT', 'Lectures', '$FOLDER', " +
                    "1, 2, NULL, '{\"type\":\"Solid\"}', 210.0, 297.0, '$STAMP', '$STAMP', NULL)"
            )
            connection.execSQL(
                "INSERT INTO pages (id, documentId, orderKey, width, height, background, added, removed, orderVersion, " +
                    "formatVersion, contentVersions, removalSaw) VALUES ('$PAGE', '$DOCUMENT', 'k', 210.0, 297.0, NULL, " +
                    "'$STAMP', NULL, '$STAMP', '$STAMP', '', NULL)"
            )
            connection.execSQL(
                "INSERT INTO operations (documentId, replica, sequence, stamp, change) VALUES ('$DOCUMENT', 'bob', 1, " +
                    "'$STAMP', '{\"type\":\"renameDocument\",\"title\":\"Lectures\"}')"
            )
            connection.execSQL("INSERT INTO shared_documents (documentId, secret, readOnly) VALUES ('$DOCUMENT', 'secret', 0)")
        }

        helper.runMigrationsAndValidate(25, listOf(Migration24To25)).close()

        val database = createPageboardDatabase(Room.databaseBuilder<PageboardDatabase>(databaseFile.toString()))
        try {
            val store = RoomDocumentStore(database, InkStrokeModeller)
            val summary = store.documents.first().single()
            assertEquals("Lectures" to FOLDER, summary.name to summary.folderId)
            assertEquals(listOf("Physics"), store.folders.first().map { it.name })
            assertEquals(listOf(PAGE), assertNotNull(store.loadDocument(DOCUMENT)).pages.map { it.id })
            assertEquals(mapOf("bob" to 1L), store.versionVector(DOCUMENT))
            assertEquals(mapOf(DOCUMENT to "secret"), store.sharingSecrets())
            assertEquals(emptyList(), store.spaces(), "no space before")

            // A folder of before shared: a new document in it goes into the space, and so does the one
            // shared on its own (besides its own sharing, see docs/plans/shared-access.md), unless the
            // application keeps it apart
            val apart = SpaceLibrary(store, store, backgroundScope, keptApart = { _, documentId, _ -> documentId == DOCUMENT })
            apart.start()
            val space = assertNotNull(apart.share(FOLDER))
            assertEquals(emptyList(), apart.view(space.id), "the document shared on its own kept apart")
            val notes = store.createDocument("Notes", folderId = FOLDER)
            apart.reconcile()
            assertEquals(listOf(notes.id), apart.view(space.id).map { it.id })
            apart.stop()
            val library = SpaceLibrary(store, store, backgroundScope)
            library.start()
            assertEquals(setOf(notes.id, DOCUMENT), library.view(space.id).map { it.id }.toSet(), "shared on its own and in the space")
            assertEquals(listOf(space), store.spaces())
            library.stop()
        } finally {
            database.close()
        }
    }

    @Test
    fun version25ElementsMigrateUnlockedAndSupportLayersInVersion26() = runTest {
        helper.createDatabase(25).use { connection ->
            connection.execSQL(
                "INSERT INTO documents (id, name, folderId, createdAt, modifiedAt, lastOpenedAt, defaultBackground, " +
                    "defaultWidth, defaultHeight, defaultsVersion, titleVersion, trashedAt) VALUES ('$DOCUMENT', 'Lectures', NULL, " +
                    "1, 2, NULL, '{\"type\":\"Solid\"}', 210.0, 297.0, '$STAMP', '$STAMP', NULL)"
            )
            connection.execSQL(
                "INSERT INTO pages (id, documentId, orderKey, width, height, background, added, removed, orderVersion, " +
                    "formatVersion, contentVersions, removalSaw) VALUES ('$PAGE', '$DOCUMENT', 'k', 210.0, 297.0, NULL, " +
                    "'$STAMP', NULL, '$STAMP', '$STAMP', '', NULL)"
            )
            connection.execSQL(
                "INSERT INTO texts (id, pageId, orderKey, text, x, y, width, rotation, color, fontSize, alignment, " +
                    "autoWidth, background, next, continuesLine, added, removed, placed, ordered, updated, contentVersions) " +
                    "VALUES ('t1', '$PAGE', '$STAMP/00000000', 'hello', 10.0, 10.0, 40.0, 0.0, -16777216, 16.0, 'START', " +
                    "0, NULL, NULL, 0, '$STAMP', NULL, '$STAMP', '$STAMP', '$STAMP', '')"
            )
        }

        helper.runMigrationsAndValidate(26, listOf(Migration25To26)).close()

        val database = createPageboardDatabase(Room.databaseBuilder<PageboardDatabase>(databaseFile.toString()))
        try {
            val store = RoomDocumentStore(database, InkStrokeModeller)
            val loaded = assertNotNull(store.loadDocument(DOCUMENT))
            val text = assertNotNull(loaded.pages.single().find("t1"))
            assertFalse(text.locked)
            assertNull(text.layerId)
            assertEquals(Stamp.ZERO, text.lockVersion)
            assertEquals(Stamp.ZERO, text.layerVersion)

            val documents = OpenDocuments(store, kotlinx.coroutines.Dispatchers.Unconfined)
            val open = assertNotNull(documents.open(DOCUMENT))
            open.edit { session ->
                session.submit(UpsertPageLayer(PAGE, PageLayerData("layer-bg", "Background", "V", visible = true, locked = false)))
                session.submit(AssignElementsLayer(PAGE, listOf("t1"), "layer-bg"))
                session.submit(LockElements(PAGE, listOf("t1"), true))
            }
            open.flush()

            val reloaded = assertNotNull(store.loadDocument(DOCUMENT))
            val reloadedPage = reloaded.pages.single()
            assertEquals(listOf("layer-bg"), reloadedPage.layers.map { it.id })
            val reloadedText = assertNotNull(reloadedPage.find("t1"))
            assertTrue(reloadedText.locked)
            assertEquals("layer-bg", reloadedText.layerId)
        } finally {
            database.close()
        }
    }

    @Test
    fun theTextsOfVersion26KeepDefaultsAndSaveTheirFontContinuationAndHeight() = runTest {
        helper.createDatabase(26).use { connection ->
            connection.execSQL(
                "INSERT INTO documents (id, name, folderId, createdAt, modifiedAt, lastOpenedAt, defaultBackground, " +
                    "defaultWidth, defaultHeight, defaultsVersion, titleVersion, trashedAt) VALUES ('$DOCUMENT', 'Lectures', NULL, " +
                    "1, 2, NULL, '{\"type\":\"Solid\"}', 210.0, 297.0, '$STAMP', '$STAMP', NULL)"
            )
            connection.execSQL(
                "INSERT INTO pages (id, documentId, orderKey, width, height, background, added, removed, orderVersion, " +
                    "formatVersion, contentVersions, removalSaw) VALUES ('$PAGE', '$DOCUMENT', 'k', 210.0, 297.0, NULL, " +
                    "'$STAMP', NULL, '$STAMP', '$STAMP', '', NULL)"
            )
            connection.execSQL(
                "INSERT INTO texts (id, pageId, orderKey, text, x, y, width, rotation, color, fontSize, alignment, " +
                    "autoWidth, background, next, continuesLine, added, removed, placed, ordered, updated, contentVersions, " +
                    "locked, lockVersion, layerId, layerVersion) VALUES ('note', '$PAGE', '$STAMP/00000000', 'notes', 10.0, 20.0, " +
                    "40.0, 0.0, -16777216, 16.0, 'START', 0, NULL, NULL, 0, '$STAMP', NULL, '$STAMP', '$STAMP', '$STAMP', '', " +
                    "1, '$STAMP', NULL, '')"
            )
        }

        helper.runMigrationsAndValidate(27, listOf(Migration26To27)).close()

        val database = createPageboardDatabase(Room.databaseBuilder<PageboardDatabase>(databaseFile.toString()))
        try {
            val store = RoomDocumentStore(database, InkStrokeModeller)
            val document = assertNotNull(store.loadDocument(DOCUMENT))
            val text = document.pages.single().texts.single()
            assertEquals(Triple(null, null, null), Triple(text.fontFamily, text.continueNumberingFrom, text.maxHeight))
            assertEquals("notes", text.text)
            assertTrue(text.locked, "what version 26 kept stays")

            text.fontFamily = "jakarta"
            text.continueNumberingFrom = "prev-box"
            text.maxHeight = 120f
            DocumentRepository(database, InkStrokeModeller).saveText(document.pages.single(), text)
            val again = assertNotNull(store.loadDocument(DOCUMENT)).pages.single().texts.single()
            assertEquals(Triple("jakarta", "prev-box", 120f), Triple(again.fontFamily, again.continueNumberingFrom, again.maxHeight))
        } finally {
            database.close()
        }
    }

    @Test
    fun theResourcesOfVersion27StoreRelativePaths() = runTest {
        val localPdf = "${PlatformFiles.resourcesDirectory().trimEnd('/', '\\')}/pdf_local.pdf"
        val iosPdf = "/var/mobile/Containers/Data/Application/OLD-UUID/Documents/pageboard_resources/pdf_ios.pdf"
        val windowsImage = """C:\data\pageboard_resources\img_win.png"""
        val externalPdf = "/tmp/outside/slides.pdf"

        helper.createDatabase(27).use { connection ->
            connection.execSQL(
                "INSERT INTO documents (id, name, folderId, createdAt, modifiedAt, lastOpenedAt, defaultBackground, " +
                    "defaultWidth, defaultHeight, defaultsVersion, titleVersion, trashedAt) VALUES ('$DOCUMENT', 'Lectures', NULL, " +
                    "1, 2, NULL, '{\"type\":\"Solid\"}', 210.0, 297.0, '$STAMP', '$STAMP', NULL)"
            )
            connection.execSQL(
                "INSERT INTO pages (id, documentId, orderKey, width, height, background, added, removed, orderVersion, " +
                    "formatVersion, contentVersions, removalSaw) VALUES ('$PAGE', '$DOCUMENT', 'k', 210.0, 297.0, NULL, " +
                    "'$STAMP', NULL, '$STAMP', '$STAMP', '', NULL)"
            )
            fun insertResource(id: String, type: String, uri: String, hash: String) {
                connection.prepare("INSERT INTO `resources` (`id`, `documentId`, `type`, `uri`, `contentHash`) VALUES (?, ?, ?, ?, ?)").use {
                    it.bindText(1, id)
                    it.bindText(2, DOCUMENT)
                    it.bindText(3, type)
                    it.bindText(4, uri)
                    it.bindText(5, hash)
                    it.step()
                }
            }
            insertResource("r-local", "PDF", localPdf, "h1")
            insertResource("r-ios", "PDF", iosPdf, "h2")
            insertResource("r-win", "IMAGE", windowsImage, "h3")
            insertResource("r-ext", "PDF", externalPdf, "h4")
            insertResource("r-color", "COLOR", "#FFFFFF", "")
            insertResource("r-empty", "PDF", "", "h5")
        }

        helper.runMigrationsAndValidate(28, listOf(Migration27To28)).close()

        BundledSQLiteDriver().open(databaseFile.toString()).use { connection ->
            val raw = mutableMapOf<String, String>()
            connection.prepare("SELECT `id`, `uri` FROM `resources`").use { row ->
                while (row.step()) raw[row.getText(0)] = row.getText(1)
            }
            assertEquals("pdf_local.pdf", raw["r-local"])
            assertEquals("pdf_ios.pdf", raw["r-ios"])
            assertEquals("img_win.png", raw["r-win"])
            assertEquals(externalPdf, raw["r-ext"])
            assertEquals("#FFFFFF", raw["r-color"])
            assertEquals("", raw["r-empty"])
        }

        val database = createPageboardDatabase(Room.databaseBuilder<PageboardDatabase>(databaseFile.toString()))
        try {
            val store = RoomDocumentStore(database, InkStrokeModeller)
            val document = assertNotNull(store.loadDocument(DOCUMENT))
            assertEquals(ResourcePaths.resolve("pdf_local.pdf"), document.findResource("r-local")?.path)
            assertEquals(ResourcePaths.resolve("pdf_ios.pdf"), document.findResource("r-ios")?.path)
            assertEquals(ResourcePaths.resolve("img_win.png"), document.findResource("r-win")?.path)
            assertEquals(externalPdf, document.findResource("r-ext")?.path)
            assertEquals("#FFFFFF", document.findResource("r-color")?.path)
            assertEquals("", document.findResource("r-empty")?.path)
        } finally {
            database.close()
        }
    }

    @Test
    fun theOperationsOfVersion28HaveNoAuthorAndANewOneKeepsItsAuthor() = runTest {
        helper.createDatabase(28).use { connection ->
            connection.execSQL(
                "INSERT INTO documents (id, name, folderId, createdAt, modifiedAt, lastOpenedAt, defaultBackground, " +
                    "defaultWidth, defaultHeight, defaultsVersion, titleVersion, trashedAt) VALUES ('$DOCUMENT', 'Lectures', NULL, " +
                    "1, 2, NULL, '{\"type\":\"Solid\"}', 210.0, 297.0, '$STAMP', '$STAMP', NULL)"
            )
            connection.execSQL(
                "INSERT INTO operations (documentId, replica, sequence, stamp, change) VALUES ('$DOCUMENT', 'a10804a2', 1, " +
                    "'$STAMP', '{\"type\":\"renameDocument\",\"title\":\"Lectures\"}')"
            )
        }

        helper.runMigrationsAndValidate(29, listOf(Migration28To29)).close()

        val database = createPageboardDatabase(Room.databaseBuilder<PageboardDatabase>(databaseFile.toString()))
        try {
            val store = RoomDocumentStore(database, InkStrokeModeller)
            val before = store.operationsAfter(DOCUMENT, emptyMap()).single()
            assertEquals(RenameDocument("Lectures"), before.change, "what version 28 kept stays")
            assertNull(before.author)

            val document = assertNotNull(store.loadDocument(DOCUMENT))
            val written = Operation(OperationId("a10804a2", 2), stamp(2), RenameDocument("Notes"), ChangeAuthor.Model("Claude"))
            DocumentRepository(database, InkStrokeModeller).appendOperation(document, written)
            assertEquals(listOf(null, ChangeAuthor.Model("Claude")), store.operationsAfter(DOCUMENT, emptyMap()).sortedBy { it.id.sequence }.map { it.author })
        } finally {
            database.close()
        }
    }

    @Test
    fun version29ReplicasKeepTheirOperationsWhenBoundInVersion30() = runTest {
        val oldUuid = "a10804a2-6191-46be-950d-3394ba97cfef"
        val peerUuid = "b20905b3-6191-46be-950d-3394ba97cfef"
        val spaceId = "space-1"
        helper.createDatabase(29).use { connection ->
            connection.execSQL("INSERT INTO replica (id, replicaId) VALUES (1, '$oldUuid')")
            connection.execSQL(
                "INSERT INTO documents (id, name, folderId, createdAt, modifiedAt, lastOpenedAt, defaultBackground, " +
                    "defaultWidth, defaultHeight, defaultsVersion, titleVersion, trashedAt) VALUES ('$DOCUMENT', 'Lectures', NULL, " +
                    "1, 2, NULL, '{\"type\":\"Solid\"}', 210.0, 297.0, '$STAMP', '$STAMP', NULL)"
            )
            connection.execSQL("INSERT INTO shared_documents (documentId, secret, readOnly) VALUES ('$DOCUMENT', 'secret', 0)")
            connection.execSQL(
                "INSERT INTO operations (documentId, replica, sequence, stamp, change, author) VALUES " +
                    "('$DOCUMENT', '$oldUuid', 1, '$STAMP', '{\"type\":\"renameDocument\",\"title\":\"Lectures\"}', NULL), " +
                    "('$DOCUMENT', '$peerUuid', 2, '01a11f9462ad.00000000.$peerUuid', '{\"type\":\"renameDocument\",\"title\":\"Shared\"}', NULL)"
            )
            connection.execSQL(
                "INSERT INTO operation_bases (documentId, replica, sequence, stamp) VALUES ('$DOCUMENT', '$peerUuid', 1, '01a11f9462ac.00000000.$peerUuid')"
            )
            connection.execSQL(
                "INSERT INTO operation_proofs (documentId, replica, sequence, proof) VALUES ('$DOCUMENT', '$peerUuid', 2, X'010203')"
            )
            connection.execSQL(
                "INSERT INTO spaces (id, rootFolderId, sharing, readOnly) VALUES ('$spaceId', NULL, 'space-secret', 0)"
            )
            connection.execSQL(
                "INSERT INTO catalog_items (spaceId, itemId, item) VALUES ('$spaceId', '$DOCUMENT', " +
                    "'{\"id\":\"$DOCUMENT\",\"kind\":\"DOCUMENT\",\"name\":\"Lectures\",\"added\":\"$STAMP\",\"renamed\":\"$STAMP\",\"moved\":\"$STAMP\",\"broughtBy\":\"$oldUuid\",\"giver\":\"$peerUuid\"}')"
            )
            connection.execSQL(
                "INSERT INTO catalog_operations (spaceId, replica, sequence, stamp, change) VALUES " +
                    "('$spaceId', '$oldUuid', 1, '$STAMP', '{\"type\":\"renameFolder\",\"id\":\"$FOLDER\",\"name\":\"Physics\"}')"
            )
        }

        helper.runMigrationsAndValidate(30, listOf(Migration29To30)).close()

        val database = createPageboardDatabase(Room.databaseBuilder<PageboardDatabase>(databaseFile.toString()))
        try {
            val store = RoomDocumentStore(database, InkStrokeModeller)
            assertEquals(oldUuid, store.storedReplicaId())
            assertNull(store.identitySlot())
            assertTrue(store.formerReplicaIds().isEmpty())
            assertEquals(mapOf(DOCUMENT to "secret"), store.sharingSecrets())
            assertEquals(1, store.operationsAfter(DOCUMENT, emptyMap()).count { it.id.replica == oldUuid })
            assertEquals(mapOf(peerUuid to 1L), store.compactedOperations(DOCUMENT))
            assertEquals(1, store.proofs(DOCUMENT, listOf(OperationId(peerUuid, 2))).size)
            assertEquals(1, store.spaces().size)
            assertEquals(1, store.catalogOperationsAfter(spaceId, emptyMap()).size)

            val derived = "0123456789abcdef0123456789abcdef"
            store.bindReplica(derived, "pageboard-sync-identity")
            assertEquals(derived, store.replicaId())
            assertEquals("pageboard-sync-identity", store.identitySlot())
            assertEquals(setOf(oldUuid), store.formerReplicaIds())
            assertEquals(
                listOf(OperationId(oldUuid, 1), OperationId(peerUuid, 2)),
                store.operationsAfter(DOCUMENT, emptyMap()).map { it.id }.sortedBy { it.sequence }
            )

            val document = assertNotNull(store.loadDocument(DOCUMENT))
            val next = Operation(OperationId(derived, 1), Stamp(3, 0, derived), RenameDocument("Bound"))
            DocumentRepository(database, InkStrokeModeller).appendOperation(document, next)
            assertEquals(mapOf(oldUuid to 1L, peerUuid to 2L, derived to 1L), store.versionVector(DOCUMENT))
        } finally {
            database.close()
        }
    }

    @Test
    fun aDatabaseWithoutItsMigrationIsKept() = runTest {
        BundledSQLiteDriver().open(databaseFile.toString()).use { connection ->
            connection.execSQL("CREATE TABLE notes (text TEXT)")
            connection.execSQL("INSERT INTO notes VALUES ('kept')")
            connection.execSQL("PRAGMA user_version = 99")
        }

        val database = createPageboardDatabase(Room.databaseBuilder<PageboardDatabase>(databaseFile.toString()))
        try {
            assertFails { RoomDocumentStore(database, InkStrokeModeller).loadDocument(DOCUMENT) }
        } finally {
            database.close()
        }

        BundledSQLiteDriver().open(databaseFile.toString()).use { connection ->
            connection.prepare("SELECT text FROM notes").use {
                assertTrue(it.step())
                assertEquals("kept", it.getText(0))
            }
        }
    }

    private companion object {
        fun stamp(time: Long) = Stamp(time, 0, "a10804a2-6191-46be-950d-3394ba97cfef")

        const val DOCUMENT = "eb419115-8ec7-4602-a552-75bfebb25f5e"
        const val PAGE = "ba66823c-4af6-40d2-bfa6-aa0f907b5d1d"
        const val FOLDER = "5d0e8f3a-2b7c-4e61-9a3f-8c1d2e4b6a70"
        const val STAMP = "01a11f9462ac.00000000.a10804a2-6191-46be-950d-3394ba97cfef"
    }
}
