package com.camapp.probe

import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.MediaStore.Images.Media
import androidx.lifecycle.SavedStateHandle
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.queue.RecipeNotes
import com.camapp.probe.queue.Stage
import com.camapp.probe.render.Adjustments
import com.camapp.probe.render.ChartDng
import com.camapp.probe.render.Look
import java.io.File
import java.io.IOException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/** What becomes of photos when storage fails, files get lost or the app stops. */
internal class DarkroomRecoveryTest : QueuedDarkroom() {
    @Test fun aCaptureThatFinishesAfterTheDarkroomClosedStillJoinsTheRoll() {
        val closed = model
        closeDarkrooms()
        val file = File(originals, "CAM_1_1.dng").apply { writeText("A negative") }
        closed.registerCapture(file, Look.Daylight) // As from the thread that wrote the DNG.
        model = darkroom()
        assertEquals(file, awaitStage(1, Stage.Waiting).original)
    }

    @Test fun aCaptureJoinsTheRollOnceStorageWorksAgain() {
        breakStorage()
        val file = capture("CAM_1_1.dng")
        model.registerCapture(file, Look.Daylight) // Twice, which must not make two of it.
        await { model.waitingToJoin.value.takeIf { it == setOf(file) } }
        assertEquals(emptyList<QueueFrame>(), onMain { model.queueFrames.value })

        repairStorage()
        awaitStage(1, Stage.Waiting)
        await { model.waitingToJoin.value.isEmpty().takeIf { it } }
        assertEquals(1, onMain { model.queueFrames.value!!.size })
        assertNull(onMain { model.status })
    }

    @Test fun aCaptureThatHadToWaitKeepsTheLookItWasTakenWith() {
        onMain { model.chooseNewPhotoLook(Look.Silver) }
        breakStorage()
        val file = capture("CAM_1_1.dng")
        await { model.waitingToJoin.value.takeIf { it == setOf(file) } }
        onMain { model.chooseNewPhotoLook(Look.Midnight) }
        model.registerCapture(file, Look.Midnight) // Not even this changes it.

        repairStorage()
        assertEquals(Recipe(Look.Silver).format(), awaitStage(1, Stage.Waiting).recipe)
    }

    @Test fun saysWhenTheLookForNewPhotosCannotBeRemembered() {
        // A directory with something in it can't be replaced by a file.
        val obstacle = File(originals, "new-photo-look.txt/in the way").apply { assertTrue(mkdirs()) }
        onMain { model.chooseNewPhotoLook(Look.Silver) }
        val notice = await { model.newPhotoLookProblem }
        assertTrue(notice.text, notice.failed && "Silver" in notice.text)
        assertTrue(obstacle.exists())
        // Until the app stops, it applies all the same.
        assertEquals(Look.Silver, onMain { model.newPhotoLook })

        // The user leaves to make room, and comes back.
        assertTrue(File(originals, "new-photo-look.txt").deleteRecursively())
        onMain {
            model.setVisible(false)
            model.setVisible(true)
        }
        await { (model.newPhotoLookProblem == null).takeIf { it } }
        assertEquals(Look.Silver, NewPhotoLook(File(originals, "new-photo-look.txt")).read())
    }

    /** Silver can't be saved here, and every other look can. */
    @Test fun onlyTheLastChoiceSaysWhetherItIsRemembered() {
        val file = File(originals, "new-photo-look.txt")
        model = darkroom(savedLook = NewPhotoLook(file) {
            if (file.readText() == Look.Silver.name) throw IOException("No space left")
        })
        capture("CAM_1_1.dng")
        awaitStage(1, Stage.Waiting)
        val release = occupyQueue()
        try {
            onMain {
                model.deleteFrame(1) // A task on the roll doesn't hide it.
                model.chooseNewPhotoLook(Look.Ochre)
                model.chooseNewPhotoLook(Look.Silver)
            }
            assertTrue("Silver" in await { model.newPhotoLookProblem }.text)
            assertEquals(Task.Delete, onMain { model.status })
            onMain {
                model.chooseNewPhotoLook(Look.Silver)
                model.chooseNewPhotoLook(Look.Midnight)
            }
            await { (model.newPhotoLookProblem == null).takeIf { it } }
            assertEquals(Look.Midnight.name, file.readText())
        } finally {
            release()
        }
    }

    @Test fun aPhotoKeepsItsLookIfTheAppStopsBeforeItIsOnTheRoll() {
        onMain { model.chooseNewPhotoLook(Look.Silver) }
        breakStorage()
        val source = File(folder.root, "picked").apply { writeBytes(ChartDng.encode(orientation = 1)) }
        onMain { model.importDng(Uri.fromFile(source)) }
        val notice = await { model.status as? Notice }
        assertTrue(notice.text, !notice.failed && "safe" in notice.text)
        val original = model.negatives.list().single().file
        stopTheApp()

        // Storage still fails when the app starts again, and that must not cost the look either.
        startQueue()
        assertNotNull(runCatching { runBlocking { queue.find(original) } }.exceptionOrNull())
        stopTheApp()

        repairStorage()
        startQueue()
        model = darkroom()
        assertEquals(Recipe(Look.Silver).format(), awaitStage(1, Stage.Waiting).recipe)
        assertArrayEquals(source.readBytes(), original.readBytes())
        assertEquals(emptyList<File>(), originals.listFiles { file -> file.extension == "recipe" }.orEmpty().toList())
    }

    @Test fun anImportWhoseLookCannotBeNotedIsRefused() {
        model = darkroom(negatives = withoutRoomForNotes())
        val source = File(folder.root, "picked").apply { writeBytes(ChartDng.encode(orientation = 1)) }
        onMain { model.importDng(Uri.fromFile(source)) }
        val refusal = await { model.status as? Notice }
        assertTrue(refusal.text, refusal.failed && "look" in refusal.text)
        assertEquals(emptyList<String>(), originals.list().orEmpty().filter { it.startsWith("IMP_") })

        // Nothing is in the way of another try.
        model = darkroom()
        onMain { model.importDng(Uri.fromFile(source)) }
        val notice = await { model.status as? Notice }
        assertFalse(notice.text, notice.failed)
        assertArrayEquals(source.readBytes(), awaitStage(1, Stage.Waiting).original.readBytes())
    }

    @Test fun aCaptureWhoseLookCannotBeNotedIsKeptAndSaysSo() {
        val bytes = "A negative".toByteArray()
        val silver = Recipe(Look.Silver)
        fun shoot(): Negatives.Capture {
            val taken = model.negatives.capture(bytes.size.toLong(), silver) { it.write(bytes) }
            model.registerCapture(taken.file, silver.look, taken.noted)
            return taken
        }
        model = darkroom(negatives = withoutRoomForNotes())
        val taken = shoot()
        assertFalse(taken.noted)
        assertArrayEquals(bytes, taken.file.readBytes())
        val notice = await { model.trouble }
        assertTrue(notice.text, notice.failed && "look" in notice.text)
        // It still reaches the queue, as the app hasn't stopped.
        assertEquals(taken.file to silver.format(), awaitStage(1, Stage.Waiting).run { original to recipe })

        model = darkroom()
        assertTrue(shoot().noted)
        awaitStage(2, Stage.Waiting)
        assertNull(onMain { model.trouble })
    }

    @Test fun retriesEndAndStartAgainWhenTheAppIsBack() {
        closeDarkrooms()
        startQueue(retryMillis = 1)
        model = darkroom()
        await { model.queueFrames.value }
        breakStorage()
        val file = capture("CAM_1_1.dng")
        await { model.waitingToJoin.value.takeIf { it.isNotEmpty() } }
        await { background.coroutineContext.job.children.none().takeIf { it } }

        // The next darkroom hears of it too.
        closeDarkrooms()
        model = darkroom()
        assertEquals(setOf(file), onMain { model.waitingToJoin.value })
        repairStorage()
        show()
        awaitStage(1, Stage.Ready)
        await { model.waitingToJoin.value.isEmpty().takeIf { it } }
    }

    @Test fun registeringACaptureAgainKeepsItsRecipe() {
        val file = capture("CAM_1_1.dng")
        awaitStage(1, Stage.Waiting)
        val silver = Recipe(Look.Silver).format()
        runBlocking {
            queue.develop(1, silver)
            assertTrue(intake.enlist(file, Recipe(Look.Midnight).format()))
        }
        assertEquals(silver, await { frame(1)?.takeIf { it.recipe == silver } }.recipe)
        assertEquals(1, onMain { model.queueFrames.value!!.size })
    }

    @Test fun theEditorReplacesADamagedScan() {
        val entry = developed()
        entry.scan!!.jpeg.writeText("Not a JPEG")
        onMain { model.open(entry) }
        await { model.frame?.scan as? Scan.Ready }
        val repaired = await { frame(1)?.takeIf { it.stage == Stage.Ready && it.scan != entry.scan }?.scan }
        assertFalse(entry.scan!!.jpeg.exists())

        onMain {
            model.closeFrame()
            model.open(entry)
        }
        val scan = await { model.frame?.scan as? Scan.Ready }
        assertArrayEquals(repaired.jpeg.readBytes(), scan.jpeg)
        assertEquals(2, renders.get())
    }

    @Test fun theQueueReplacesADamagedScanIfTheEditorDoesNot() {
        val entry = developed()
        entry.scan!!.jpeg.writeText("Not a JPEG")
        stuck = entry.original
        onMain { model.open(entry) }
        await { renders.get().takeIf { it == 2 } }
        onMain { model.closeFrame() }
        stuck = null
        val repaired = await { frame(1)?.takeIf { it.stage == Stage.Ready && it.scan != entry.scan }?.scan }
        assertEquals(Recipe().format(), repaired.recipe)
        assertEquals(3, renders.get())
        assertFalse(entry.scan!!.jpeg.exists())
    }

    @Test fun aPhotoWithoutItsOriginalStillGivesItsJpeg() {
        val made = developed("CAM_${System.currentTimeMillis()}_1.dng")
        val jpeg = made.scan!!.jpeg.readBytes()
        loseOriginal(made)
        var opened = false
        model = darkroom { opened = true; null }
        val entry = await { frame(1) }
        assertTrue(entry.originalMissing)

        onMain { model.open(entry) }
        val scan = await { model.frame?.scan as? Scan.Ready }
        assertArrayEquals(jpeg, scan.jpeg)
        onMain { model.exportOriginal(entry.negative, Uri.fromFile(folder.newFile())) }
        val refusal = await { model.status as? Notice }
        assertTrue(refusal.text, refusal.failed && refusal.text.startsWith("Original unavailable"))
        assertFalse(opened)

        val photos = Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        try {
            onMain { model.saveJpeg(entry.negative, scan) }
            val notice = await { (model.status as? Notice)?.takeIf { it !== refusal } }
            assertFalse(notice.text, notice.failed)
        } finally {
            val published = arrayOf(jpegName(entry.negative, scan.recipe))
            assertEquals(1, app.contentResolver.delete(photos, "${Media.DISPLAY_NAME} = ?", published))
        }
    }

    @Test fun reopensAPhotoWithoutItsOriginalAfterProcessDeath() {
        val saved = SavedStateHandle()
        model = darkroom(saved)
        val made = developed()
        onMain { model.open(made) }
        await { model.frame?.scan as? Scan.Ready }
        // A look that never came out can't come back without the original.
        stuck = made.original
        onMain { model.choose(Look.Silver) }
        loseOriginal(made)
        stuck = null
        val before = renders.get()

        model = darkroom(saved)
        val scan = await { model.frame?.scan as? Scan.Ready }
        assertEquals(Recipe(), scan.recipe)
        assertArrayEquals(made.scan!!.jpeg.readBytes(), scan.jpeg)
        assertEquals(made.original, onMain { model.frame?.negative?.file })
        assertEquals(before, renders.get())
    }

    @Test fun anOriginalCanBeRescuedWhileStorageFails() {
        val original = capture("CAM_1_1.dng")
        val entry = awaitStage(1, Stage.Waiting)
        closeDarkrooms()
        startQueue(directory = File(folder.root, "nowhere")) // It can't even list that.
        model = darkroom()
        val copy = folder.newFile()
        onMain { model.exportOriginal(entry.negative, Uri.fromFile(copy)) }
        // The photo isn't open, so its status isn't on screen.
        await { (copy.length() == original.length()).takeIf { it } }
        assertArrayEquals(original.readBytes(), copy.readBytes())
    }

    @Test fun takesOverTheLooksOfAnOlderVersion() {
        closeDarkrooms()
        val directory = File(originals, "recipes").apply { assertTrue(mkdir()) }
        // Cyberpunk, under the name it had at first.
        File(directory, "CAM_1_1.recipe")
            .writeText("look=NightCity\ngrain=false\nstops=-0.5\nkelvin=4000\nglow=2.0\nlift=1.0")
        File(directory, "CAM_0_1.recipe").writeText(Recipe(Look.Midnight).format()) // Of a deleted photo.
        File(originals, "CAM_1_1.dng").writeText("A negative")
        startQueue(oldRecipes = Recipes(directory))
        model = darkroom()
        val entry = awaitStage(1, Stage.Waiting)
        assertFalse(directory.exists())
        onMain { model.open(entry) }
        val cyberpunk = Recipe(Look.NightCity, adjustments = Adjustments(-.5f, 4000, 2f, 1f))
        assertEquals(cyberpunk, await { model.frame?.scan as? Scan.Ready }.recipe)
    }

    private fun withoutRoomForNotes() =
        Negatives(originals, notes = RecipeNotes(originals) { throw IOException("No space left") })

    /** Forgets everything that isn't on disk, such as the retries of the [intake]. */
    private fun stopTheApp() {
        closeDarkrooms()
        runBlocking { background.coroutineContext.job.children.toList().forEach { it.cancelAndJoin() } }
    }

    /** Closes the darkroom, and restarts the queue as that only notices when the app starts. */
    private fun loseOriginal(frame: QueueFrame) {
        closeDarkrooms()
        assertTrue(frame.original.delete())
        startQueue()
    }

    private fun breakStorage() = database.openHelper.writableDatabase.execSQL(
        "CREATE TRIGGER broken BEFORE INSERT ON frames BEGIN SELECT RAISE(ABORT, 'Broken'); END",
    )

    private fun repairStorage() = database.openHelper.writableDatabase.execSQL("DROP TRIGGER broken")
}
