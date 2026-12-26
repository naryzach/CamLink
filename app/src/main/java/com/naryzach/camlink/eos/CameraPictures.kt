package com.naryzach.camlink.eos

import com.naryzach.camlink.camera.RemoteCamera
import com.naryzach.camlink.camera.Tattling
import com.naryzach.camlink.edit.ShotNotes
import com.naryzach.camlink.map.PlaceBook
import com.naryzach.camlink.media.PhotoFront
import com.naryzach.camlink.raw.PiecesSource
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.io.IOException

/** What the phone has to show of a photo that is on the camera. */
data class CameraPicture(
    /** The camera's thumbnail: soon there, but coarse. */
    val small: File? = null,
    /** Sharp on the phone's whole screen. */
    val large: File? = null,
    /** A better one is still to come. */
    val more: Boolean = true,
    /** The camera has been asked again and again and does not hand anything over. */
    val missing: Boolean = false,
) {
    val best: File? get() = large ?: small
}

/** Where somebody sees a photo. What comes first matters most. */
enum class Sight {
    /** It fills the screen. */
    Open,

    /** A swipe away from the one that fills the screen. */
    Beside,

    /** One of many in a list. */
    Tile,

    /** Not in sight, but a little further along the list. */
    Near,
}

/**
 * Fetches the pictures of the photos that somebody looks at from the camera. The camera does one thing at a time, so the order matters: first what fills the
 * screen, then something for every photo in sight, then the sharp ones. [CameraWifiHub] calls [step] whenever nothing else needs the camera.
 *
 * A busy camera refuses what it is asked for, within milliseconds, and the connection can break. So a photo is asked for again until its picture is there or
 * nobody looks at it anymore. Asking only once would leave a whole row of empty boxes whenever the camera is busy for a moment.
 */
class CameraPictures(
    private val store: PictureStore,
    /** Learns along the way where the photos were taken. */
    private val places: PlaceBook,
    /** Makes a picture for the phone's screen, the second file, from a photo of any size. False when it can't be read. */
    private val shrink: (File, File) -> Boolean,
    private val log: (String) -> Unit = {},
    /** Whether the camera is needed for something else. No whole photo is copied then, and one that is being copied is broken off. */
    private val isCameraWanted: () -> Boolean = { false },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private class Look(val sight: Sight, val order: Int)

    /** A photo that somebody looks at. */
    private inner class Watched(val item: CameraMediaItem) {
        val looks = ArrayList<Look>()
        val picture = MutableStateFlow(known(item))

        /** How often in a row asking for it came to nothing, and when to ask again. */
        var failures = trouble[item]?.brokenConnections ?: 0
        var notBefore = 0L

        /** How often these ways were tried in vain. */
        var previewTries = 0
        var wholeTries = 0
        var placeTries = 0

        val sight: Sight get() = looks.minOf { it.sight }
        val order: Int get() = looks.minOf { it.order }
    }

    private enum class Wish { Small, Large, Place }

    /** The job with the lowest [rank] is next. */
    private class Job(val photo: Watched, val wish: Wish, val rank: Int)

    private enum class Outcome {
        /** The camera gave what it was asked for. */
        Arrived,

        /** The camera refused. */
        Refused,

        /** The camera gave it, but the phone can't read it, or has no room for it. */
        Useless,

        /** There was nothing of that kind in the photo, or something else is more important. What to do next is decided anew. */
        GoOn,
    }

    /** What is wrong with a photo. It is not asked for anymore when it breaks the connection every time, or when its pictures can't be shown. */
    private class Trouble {
        var brokenConnections = 0
        var spoiledPictures = 0
        val isTooMuch: Boolean get() = brokenConnections >= MOST_TROUBLE || spoiledPictures >= MOST_TROUBLE
    }

    private val lock = Any()
    private val watched = LinkedHashMap<CameraMediaItem, Watched>()
    private val trouble = HashMap<CameraMediaItem, Trouble>()

    /** What the first look into a photo has shown. Kept for a while: scrolling back and forth should not need another one. */
    private val fronts = object : LinkedHashMap<CameraMediaItem, PhotoFront>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<CameraMediaItem, PhotoFront>) = size > FRONTS
    }

    /** Refusals in a row, whatever the photo. */
    private var refusals = 0
    private var pausedUntil = 0L

    /** While files are copied one after the other, the next one follows right away. Copying a photo for a list can wait until that is over. */
    private var filesUntil = 0L

    /** What is on the phone already. */
    fun known(item: CameraMediaItem) = CameraPicture(store.find(item, large = false), store.find(item, large = true))

    /** Shows the pictures of [item] as they arrive, until it is canceled. Photos with a lower [order] come first among those with the same [sight]. */
    suspend fun watch(item: CameraMediaItem, sight: Sight, order: Int, show: (CameraPicture) -> Unit) {
        val look = Look(sight, order)
        val photo = synchronized(lock) { register(item, look) }
        try {
            photo.picture.collect { show(it) }
        } finally {
            drop(photo, look)
        }
    }

    /** Has the small pictures of [items] fetched when there is nothing better to do, until it is canceled. The first ones come first. */
    suspend fun expect(items: List<CameraMediaItem>) {
        val looks = items.mapIndexed { i, item -> Look(Sight.Near, i).let { look -> synchronized(lock) { register(item, look) } to look } }
        try {
            awaitCancellation()
        } finally {
            looks.forEach { (photo, look) -> drop(photo, look) }
        }
    }

    private fun register(item: CameraMediaItem, look: Look): Watched = watched.getOrPut(item) { Watched(item) }.also { it.looks += look }

    private fun drop(photo: Watched, look: Look) = synchronized(lock) {
        photo.looks -= look
        if (photo.looks.isEmpty()) watched.remove(photo.item, photo)
    }

    /** Asks for everything once more that the camera would not give. */
    fun startOver() = synchronized(lock) {
        trouble.clear()
        refusals = 0
        pausedUntil = 0
        for (photo in watched.values) {
            photo.failures = 0
            photo.askAgain()
            photo.picture.value = photo.picture.value.copy(missing = false)
        }
    }

    /** A picture that was kept can't be shown. */
    fun spoiled(item: CameraMediaItem, file: File) {
        synchronized(lock) {
            val large = listOf(false, true).firstOrNull { store.find(item, it) == file } ?: return // somebody else has said so already
            log("the picture of ${item.filename} can't be shown")
            store.forget(item, large)
            trouble.getOrPut(item, ::Trouble).spoiledPictures++
            watched[item]?.let {
                it.picture.value = known(item)
                it.failed()
            }
        }
    }

    private fun Watched.askAgain() {
        notBefore = 0
        previewTries = 0
        wholeTries = 0
        placeTries = 0
    }

    private fun Watched.failed() {
        failures++
        val longest = if (looks.any { it.sight == Sight.Open }) LONGEST_WAIT_OPEN_MS else LONGEST_WAIT_MS
        notBefore = nowMs() + minOf(FIRST_WAIT_MS shl minOf(failures - 1, 10), longest)
        if (failures >= MISSING_AFTER && picture.value.best == null) picture.value = picture.value.copy(missing = true)
    }

    /**
     * Fetches one thing, the one that matters most. False when there is nothing to do right now. In the middle of copying a file [most] limits it to what is
     * really needed, [BLANK] or [IN_SIGHT]. An IOException means that the connection is broken.
     */
    fun step(camera: RemoteCamera, most: Int = Int.MAX_VALUE): Boolean {
        val job = synchronized(lock) {
            if (most <= IN_SIGHT) filesUntil = nowMs() + SETTLE_MS
            next(camera, most)
        } ?: return false
        val photo = job.photo
        val outcome = try {
            when (job.wish) {
                Wish.Small -> fetchSmall(camera, photo)
                Wish.Large -> fetchLarge(camera, photo)
                Wish.Place -> fetchPlace(camera, photo)
            }
        } catch (e: IOException) {
            synchronized(lock) {
                trouble.getOrPut(photo.item, ::Trouble).brokenConnections++
                photo.failed()
            }
            log("the connection broke at ${photo.item.filename}")
            throw e
        } catch (e: RuntimeException) {
            // a strange file; the connection is fine
            log("the picture of ${photo.item.filename}: $e")
            Outcome.Useless
        }
        synchronized(lock) {
            when (outcome) {
                Outcome.Arrived -> {
                    answered()
                    photo.failures = 0
                    trouble[photo.item]?.brokenConnections = 0
                }
                Outcome.Useless -> {
                    answered()
                    photo.failed()
                }
                Outcome.Refused -> {
                    photo.failed()
                    // one photo that is refused says nothing about the others, but several in a row mean that the camera is busy
                    if (++refusals >= BUSY_AFTER) pausedUntil = nowMs() + BUSY_WAIT_MS
                    if (refusals == LONG_BUSY_AFTER) log("the camera is busy; it is asked again")
                }
                Outcome.GoOn -> Unit
            }
        }
        return true
    }

    /** The camera is not busy anymore. What it refused in the meantime is asked for again at once, but not a photo that it refuses every time. */
    private fun answered() {
        if (refusals >= BUSY_AFTER) watched.values.forEach { if (it.failures < MISSING_AFTER) it.askAgain() }
        if (refusals >= LONG_BUSY_AFTER) log("the camera answers again")
        refusals = 0
    }

    private fun next(camera: RemoteCamera, most: Int): Job? {
        val now = nowMs()
        if (now < pausedUntil) return null
        val isWanted = isCameraWanted()
        var best: Job? = null
        for (photo in watched.values) {
            val job = jobFor(camera, photo)
            // whoever looks at it may want to say whether there is more to come
            val picture = photo.picture.value
            photo.picture.value = picture.copy(more = job != null && job.wish != Wish.Place, missing = picture.missing || (job == null && picture.best == null))
            if (job == null || now < photo.notBefore || job.rank > most) continue
            if (job.wish == Wish.Large && takesWhole(camera, photo) && (isWanted || (now < filesUntil && job.rank > IN_SIGHT))) continue
            if (best == null || compareValuesBy(job, best, { it.rank }, { it.photo.failures }, { it.photo.order }) < 0) best = job
        }
        return best
    }

    /** What to fetch next for this photo. Null when there is everything that can be had. */
    private fun jobFor(camera: RemoteCamera, photo: Watched): Job? {
        val item = photo.item
        if (trouble[item]?.isTooMuch == true) return null
        val picture = photo.picture.value
        val isInSight = photo.sight != Sight.Near
        // when there is no getting the small one, the large one may still work
        val insteadOfSmall = photo.failures >= MISSING_AFTER && photo.failures % 2 == 1
        val wish = when {
            isInSight && picture.large == null && (picture.small != null || insteadOfSmall) && canBeLarge(camera, photo) -> Wish.Large
            picture.best == null -> Wish.Small
            isInSight && photo.placeTries < PLACE_TRIES && places.isMissing(item.filename, item.sizeBytes) -> Wish.Place
            else -> return null
        }
        return Job(photo, wish, rank(camera, photo, wish))
    }

    private fun canBeLarge(camera: RemoteCamera, photo: Watched): Boolean {
        val item = photo.item
        val largest = if (photo.sight == Sight.Open) LARGEST_OPEN else LARGEST_TILE
        val canBeCopied = item.kind == MediaKind.Jpeg && photo.wholeTries < WHOLE_TRIES && item.sizeBytes in 1..largest
        return when {
            item.isVideo -> false
            camera.hasPreviews -> photo.previewTries < PREVIEW_TRIES || canBeCopied
            item.isCr3 -> fronts[item]?.mayHavePreview != false
            else -> canBeCopied
        }
    }

    /** Whether a sharp picture of this photo takes a copy of the whole file, which is much slower than the other ways. */
    private fun takesWhole(camera: RemoteCamera, photo: Watched) = if (camera.hasPreviews) photo.previewTries >= PREVIEW_TRIES else !photo.item.isCr3

    private fun rank(camera: RemoteCamera, photo: Watched, wish: Wish): Int = when (photo.sight) {
        Sight.Open -> when (wish) { Wish.Small -> 0; Wish.Large -> 1; Wish.Place -> 2 }
        Sight.Beside -> when (wish) { Wish.Small -> 3; Wish.Large -> 4; Wish.Place -> 9 }
        Sight.Tile -> when (wish) { Wish.Small -> BLANK; Wish.Large -> if (takesWhole(camera, photo)) 8 else IN_SIGHT; Wish.Place -> 9 }
        Sight.Near -> 7
    }

    private fun fetchSmall(camera: RemoteCamera, photo: Watched): Outcome {
        val item = photo.item
        val front = synchronized(lock) { fronts[item] }
        val canLookInside = front == null && !camera.hasPreviews && (item.isCr3 || item.kind == MediaKind.Jpeg) && item.sizeBytes > 0
        // the beginning of a photo says more than the camera's thumbnail does, but if one way does not work, the other one may
        if (canLookInside && photo.failures % 2 == 0) return lookInside(camera, photo)
        val jpeg = camera.thumbnail(item)?.let(LiveView::jpegOf) ?: return Outcome.Refused
        return keep(photo, large = false, jpeg, front?.orientation ?: 1)
    }

    /** Reads the beginning of a photo. It has the thumbnail, which way up the photo is, and where it was taken. */
    private fun lookInside(camera: RemoteCamera, photo: Watched): Outcome {
        val item = photo.item
        val pieces = Pieces(camera, item, 1 shl 16)
        val front = PhotoFront.read(pieces.source)
        if (!pieces.arrived()) return Outcome.Refused
        synchronized(lock) { fronts[item] = front ?: PhotoFront.Empty }
        places.look(item.filename, item.sizeBytes) { pieces.source }
        pieces.arrived() // if it did not, it is tried again another time; but if the connection is broken, this says so
        val small = front?.thumbnail?.let(LiveView::jpegOf)
        return when {
            photo.picture.value.small != null -> Outcome.Arrived
            small != null -> keep(photo, large = false, small, front.orientation)
            else -> Outcome.GoOn
        }
    }

    private fun fetchLarge(camera: RemoteCamera, photo: Watched): Outcome {
        val item = photo.item
        if (takesWhole(camera, photo)) return fetchWhole(camera, photo)
        if (camera.hasPreviews) {
            val jpeg = camera.preview(item)?.let(LiveView::jpegOf) ?: return Outcome.Refused.also { photo.previewTries++ }
            return keep(photo, large = true, jpeg, 1)
        }
        val front = synchronized(lock) { fronts[item] } ?: return lookInside(camera, photo)
        val pieces = Pieces(camera, item, 1 shl 12)
        val preview = runCatching { front.findPreview(pieces.source) }.getOrNull()
        if (!pieces.arrived()) return Outcome.Refused
        if (preview == null) return Outcome.GoOn.also { synchronized(lock) { fronts[item] = front.withoutPreview() } }
        val jpeg = camera.read(item, preview.offset, preview.size)?.let(LiveView::jpegOf) ?: return Outcome.Refused
        return keep(photo, large = true, jpeg, front.orientation)
    }

    /** Copies a whole JPEG and makes a picture for the screen from it. */
    private fun fetchWhole(camera: RemoteCamera, photo: Watched): Outcome {
        var stopped = false
        var phoneFailed = false
        var lost: IOException? = null
        var arrived = false
        val file = store.keep(photo.item, large = true) { target ->
            val whole = File(target.path + ".whole")
            try {
                arrived = whole.outputStream().use { file ->
                    try {
                        camera.download(photo.item, Tattling(file) { phoneFailed = true }, keepGoing = { !hasToStop(camera, photo).also { stopped = it } })
                    } catch (e: IOException) {
                        if (!phoneFailed) lost = e
                        false
                    }
                }
                arrived && shrink(whole, target)
            } finally {
                whole.delete()
            }
        }
        lost?.let { throw it }
        if (stopped) return Outcome.GoOn
        if (file == null) return (if (arrived || phoneFailed) Outcome.Useless else Outcome.Refused).also { photo.wholeTries++ }
        photo.show(large = true, file)
        return Outcome.Arrived
    }

    /** Whether the camera is needed for something that matters more than a large picture of [photo]. */
    private fun hasToStop(camera: RemoteCamera, photo: Watched): Boolean = isCameraWanted() || synchronized(lock) {
        if (photo.looks.isEmpty()) return true
        val own = rank(camera, photo, Wish.Large)
        // not for the sake of one that may well be refused again
        watched.values.any { it.failures == 0 && (jobFor(camera, it)?.rank ?: own) < own }
    }

    private fun fetchPlace(camera: RemoteCamera, photo: Watched): Outcome {
        photo.placeTries++
        val pieces = Pieces(camera, photo.item, 1 shl 16)
        places.look(photo.item.filename, photo.item.sizeBytes) { pieces.source }
        return if (pieces.arrived()) Outcome.Arrived else Outcome.Refused
    }

    private fun keep(photo: Watched, large: Boolean, jpeg: ByteArray, orientation: Int): Outcome {
        val file = store.keep(photo.item, large) { part ->
            part.outputStream().use { if (orientation == 1) it.write(jpeg) else ShotNotes.insert(jpeg, ShotNotes.turned(orientation), it) }
            true
        } ?: return Outcome.Useless
        photo.show(large, file)
        return Outcome.Arrived
    }

    private fun Watched.show(large: Boolean, file: File) = synchronized(lock) {
        picture.value = picture.value.let { if (large) it.copy(large = file, more = false, missing = false) else it.copy(small = file, missing = false) }
    }

    private val CameraMediaItem.isCr3: Boolean get() = sizeBytes > 0 && filename.endsWith(".CR3", ignoreCase = true)

    /** A photo on the camera that is read in pieces of [size] bytes. */
    private class Pieces(camera: RemoteCamera, item: CameraMediaItem, size: Int) {
        private var lost: IOException? = null
        val source = PiecesSource(item.sizeBytes, size) { offset, count ->
            try {
                camera.read(item, offset, count)
            } catch (e: IOException) {
                lost = e
                throw e
            }
        }

        /** Whether the camera gave every piece that was asked for. Throws an IOException when the connection is broken. */
        fun arrived(): Boolean {
            lost?.let { throw it }
            return !source.failed
        }
    }

    companion object {
        /** For [step]: nothing but photos in sight that have no picture at all, and whatever fills the screen. */
        const val BLANK = 5

        /** For [step]: the same, and sharp pictures for a list too, unless that takes a copy of the whole file. */
        const val IN_SIGHT = 6

        private const val FRONTS = 400

        /** After this many failures in a row, about four seconds, a photo without a picture is shown as missing. It is still asked for. */
        private const val MISSING_AFTER = 5
        private const val FIRST_WAIT_MS = 250L
        private const val LONGEST_WAIT_MS = 5_000L
        private const val LONGEST_WAIT_OPEN_MS = 1_000L

        private const val BUSY_AFTER = 2
        private const val BUSY_WAIT_MS = 250L
        private const val LONG_BUSY_AFTER = 6

        private const val SETTLE_MS = 2_000L

        private const val MOST_TROUBLE = 2
        private const val PREVIEW_TRIES = 2
        private const val WHOLE_TRIES = 2
        private const val PLACE_TRIES = 2

        /** How large a JPEG may be to be copied for the whole screen, and for a list. */
        private const val LARGEST_OPEN = 80_000_000L
        private const val LARGEST_TILE = 16_000_000L
    }
}
