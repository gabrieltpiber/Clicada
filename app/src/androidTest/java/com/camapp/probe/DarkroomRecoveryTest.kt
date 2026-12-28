package com.camapp.probe

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.MediaStore.Images.Media
import androidx.lifecycle.SavedStateHandle
import com.camapp.probe.queue.QueueFrame
import com.camapp.probe.queue.RecipeNotes
import com.camapp.probe.queue.Stage
import com.camapp.probe.render.Adjustments
import com.camapp.probe.render.CameraKit
import com.camapp.probe.render.ChartDng
import com.camapp.probe.render.FilmBody
import com.camapp.probe.render.Look
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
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
        closed.registerCapture(file, Recipe(Look.Daylight)) // As from the thread that wrote the DNG.
        model = darkroom()
        assertEquals(file, awaitStage(1, Stage.Waiting).original)
    }

    @Test fun aCaptureJoinsTheRollOnceStorageWorksAgain() {
        breakStorage()
        val file = capture("CAM_1_1.dng")
        model.registerCapture(file, Recipe(Look.Daylight)) // Twice, which must not make two of it.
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
        model.registerCapture(file, Recipe(Look.Midnight)) // Not even this changes it.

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
                model.deleteFrame(frame(1)!!) // A task on the roll doesn't hide it.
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
            model.registerCapture(taken.file, silver, taken.noted)
            return taken
        }
        model = darkroom(negatives = withoutRoomForNotes())
        val taken = shoot()
        assertFalse(taken.noted)
        assertArrayEquals(bytes, taken.file.readBytes())
        assertEquals(listOf(CaptureProblem.LookNotNoted), onMain { model.captureProblems.value })
        // It still reaches the queue, as the app hasn't stopped.
        assertEquals(taken.file to silver.format(), awaitStage(1, Stage.Waiting).run { original to recipe })

        model = darkroom()
        onMain { model.dismissCaptureProblems() }
        assertTrue(shoot().noted)
        awaitStage(2, Stage.Waiting)
        assertEquals(emptyList<CaptureProblem>(), onMain { model.captureProblems.value })
    }

    @Test fun aPhotoThatIsLostAfterTheDarkroomClosedIsReportedInTheNextOne() {
        val closed = model
        closeDarkrooms()
        // As from the thread of the camera, and from the one that writes the DNG.
        closed.reportCaptureProblem(CaptureProblem.Lost)
        closed.registerCapture(File(originals, "CAM_1_1.dng").apply { writeText("A negative") }, Recipe(Look.Daylight), noted = false)
        closed.reportCaptureProblem(CaptureProblem.NotSaved)

        val all = listOf(CaptureProblem.Lost, CaptureProblem.LookNotNoted, CaptureProblem.NotSaved)
        repeat(2) { // It isn't over just because a screen has shown it.
            model = darkroom()
            assertEquals(all, onMain { model.captureProblems.value })
        }
        awaitStage(1, Stage.Waiting)
        onMain { model.leaveRoll() }
        assertEquals(emptyList<CaptureProblem>(), onMain { model.captureProblems.value })
    }

    /** Two photos that are gone are more than one, and the user has to know. */
    @Test fun everyPhotoThatFailsIsReportedInOrder() {
        val problems = listOf(CaptureProblem.NotSaved, CaptureProblem.Lost, CaptureProblem.NotSaved, CaptureProblem.NotSaved)
        problems.forEach { model.reportCaptureProblem(it) }
        assertEquals(problems, onMain { model.captureProblems.value })

        repeat(100) { model.reportCaptureProblem(CaptureProblem.Lost) }
        val last = onMain { model.captureProblems.value }
        assertTrue("${last.size}", last.size in 2..20 && last.all { it == CaptureProblem.Lost })
        onMain { model.leaveRoll() }
        assertEquals(emptyList<CaptureProblem>(), onMain { model.captureProblems.value })
    }

    @Test fun deletingOrClosingAPhotoKeepsWhatWentWrongWithAnother() {
        val problems = listOf(CaptureProblem.Lost)
        capture("CAM_1_1.dng")
        val first = awaitStage(1, Stage.Waiting)
        capture("CAM_2_1.dng")
        awaitStage(2, Stage.Waiting)
        model.reportCaptureProblem(CaptureProblem.Lost)
        onMain { model.deleteFrame(frame(2)!!) } // On the roll, as none is open.
        await { model.queueFrames.value?.takeIf { it.size == 1 } }
        assertEquals(problems, onMain { model.captureProblems.value })

        await { model.status as? Notice } // Or the roll would still be busy.
        onMain { model.open(first) }
        await { model.frame }
        onMain { model.closeFrame() }
        assertEquals(problems, onMain { model.captureProblems.value })
        onMain { model.open(first) }
        await { model.frame }
        onMain { model.deleteFrame(frame(1)!!) }
        await { model.queueFrames.value?.isEmpty()?.takeIf { it } }
        assertEquals(problems, onMain { model.captureProblems.value })
    }

    /** As with a tap on the shutter just when the camera closes. */
    @Test fun aShutterPressThatIsIgnoredKeepsWhatWentWrongBefore() {
        model.reportCaptureProblem(CaptureProblem.NotSaved)
        var outcomes = 0
        CameraConnection().shoot(0, Recipe(), model::dismissCaptureProblems, { outcomes++ }, { outcomes++ })
        val answered = CountDownLatch(1)
        cameraQueue.post { answered.countDown() }
        assertTrue(answered.await(AWAIT_MILLIS, TimeUnit.MILLISECONDS))
        assertEquals(listOf(CaptureProblem.NotSaved), onMain { model.captureProblems.value })
        assertEquals(0, outcomes)
    }

    @Test fun anImportEndsWithItsDarkroomEvenIfTheProviderNeverAnswers() {
        val gate = Gate()
        try {
            model = darkroom(openImport = { gate.pass(); null }, stallMillis = 100 * AWAIT_MILLIS)
            onMain { model.importDng(Uri.EMPTY) }
            gate.awaitArrival()
            val begun = SystemClock.uptimeMillis()
            closeDarkrooms()
            assertTrue(SystemClock.uptimeMillis() - begun < AWAIT_MILLIS)
            assertEquals(emptyList<String>(), originals.list().orEmpty().filter { it.startsWith("IMP_") })
        } finally {
            gate.open()
        }
    }

    /** Neither the import nor the deletion after it may wait for a provider that never answers. */
    @Test fun anImportThatStallsFailsAndFreesTheRoll() {
        val gate = Gate()
        val source = File(folder.root, "picked").apply { writeBytes(ChartDng.encode(orientation = 1)) }
        val stalls = listOf<(Uri) -> InputStream?>(
            { gate.pass(); null },
            {
                object : InputStream() {
                    override fun read(): Int = (-1).also { gate.pass() }
                }
            },
        )
        capture("CAM_1_1.dng")
        awaitStage(1, Stage.Waiting)
        try {
            for (stall in stalls) {
                model = darkroom(openImport = stall, stallMillis = 200)
                await { frame(1) }
                onMain { model.importDng(Uri.fromFile(source)) }
                val refusal = await { model.status as? Notice }
                assertTrue(refusal.text, refusal.failed && "stopped responding" in refusal.text)
                assertEquals(emptyList<String>(), originals.list().orEmpty().filter { it.startsWith("IMP_") })
            }
            model = darkroom()
            await { frame(1) }
            onMain { model.importDng(Uri.fromFile(source)) }
            val notice = await { model.status as? Notice }
            assertFalse(notice.text, notice.failed)
            onMain { model.deleteFrame(frame(1)!!) }
            await { model.queueFrames.value?.takeIf { frames -> frames.none { it.number == 1L } } }
        } finally {
            gate.open()
        }
    }

    @Test fun lowStorageRefusesAnImportButNotADeletion() {
        developed()
        val source = File(folder.root, "picked").apply { writeBytes(ChartDng.encode(orientation = 1)) }
        freeBytes = 200L shl 20 // Plenty for the file, but not for what comes after it.
        onMain { model.importDng(Uri.fromFile(source)) }
        val refusal = await { model.status as? Notice }
        assertTrue(refusal.text, refusal.failed && "free storage" in refusal.text)
        assertEquals(1, model.negatives.list().size)
        assertEquals(1L, runBlocking { queue.frames.first() }.single().number)

        onMain { model.open(frame(1)!!) }
        await { model.frame?.scan as? Scan.Ready }
        onMain { model.deleteFrame(frame(1)!!) }
        await { model.queueFrames.value?.isEmpty()?.takeIf { it } }
        await { model.status as? Notice } // Or the roll would still be busy.

        freeBytes = Long.MAX_VALUE
        onMain { model.importDng(Uri.fromFile(source)) }
        await { frame(2) }
    }

    /** The pipe takes every byte, and only its other end knows that they went nowhere. */
    @Test fun anExportFailsIfItsProviderReportsAnError() {
        capture("CAM_1_1.dng")
        val entry = awaitStage(1, Stage.Waiting)
        model = darkroom {
            val (read, write) = ParcelFileDescriptor.createReliablePipe()
            object : FilterOutputStream(DocumentOutput(write)) {
                override fun close() {
                    read.closeWithError("The upload failed.")
                    super.close()
                }
            }
        }
        await { frame(1) }
        onMain { model.open(entry) }
        await { model.frame }
        onMain { model.exportOriginal(entry.negative, Uri.EMPTY) }
        val refusal = await { model.status as? Notice }
        assertTrue(refusal.text, refusal.failed && "may be incomplete" in refusal.text)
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
            queue.develop(file, silver)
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

    /** Before there were aspects, the body alone decided what a scan was cut to, and its recipe named none. */
    @Test fun aScanFromBeforeThereWereAspectsOnlyShowsWithoutItsOriginal() {
        val recipe = Recipe(Look.Silver, kit = CameraKit(FilmBody.HalfFrame))
        val earlier = recipe.format().removeSuffix("\naspect=Full")
        assertNotEquals(recipe.format(), earlier)
        fun plant(entry: QueueFrame): QueueFrame {
            runBlocking { queue.keepScan(entry.original, earlier, entry.scan!!.jpeg.readBytes()) }
            return await { frame(1)?.takeIf { it.scan?.recipe == earlier } }
        }

        // With the original, it makes way for a new one.
        val old = plant(developed(recipe = recipe))
        val before = renders.get()
        onMain { model.open(old) }
        await { model.frame?.scan as? Scan.Ready }
        assertEquals(before + 1, renders.get())
        val redeveloped = await { frame(1)?.takeIf { it.scan?.recipe == recipe.format() } }
        onMain { model.closeFrame() }

        // Without it, there won't be another.
        val left = plant(redeveloped)
        val jpeg = left.scan!!.jpeg.readBytes()
        loseOriginal(left)
        model = darkroom()
        val entry = await { frame(1)?.takeIf { it.originalMissing } }
        onMain { model.open(entry) }
        val scan = await { model.frame?.scan as? Scan.Ready }
        assertArrayEquals(jpeg, scan.jpeg)
        assertEquals(recipe, scan.recipe)
        assertEquals(before + 1, renders.get())

        // Nor may it pass for a new one, in case the original comes back. Closing waits for what was to be kept.
        closeDarkrooms()
        assertEquals(earlier, runBlocking { queue.find(entry.original) }?.scan?.recipe)
    }

    /** The queue itself only notices on a restart. */
    @Test fun aPhotoWhoseOriginalGetsLostWhileItIsOpenSaysSo() {
        val entry = developed()
        onMain { model.open(entry) }
        val scan = await { model.frame?.scan as? Scan.Ready }
        assertTrue(entry.original.delete())
        onMain { model.choose(Look.Silver) }
        val failure = await { model.frame?.scan as? Scan.Failed }
        assertTrue(failure.reason, failure.originalMissing && "no longer on this phone" in failure.reason)
        assertEquals(1, renders.get())
        onMain {
            model.choose(Look.Daylight)
            assertSame(scan, model.frame?.scan)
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
