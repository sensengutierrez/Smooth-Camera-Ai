package io.github.sensengutierrez.lumacam

/**
 * The clock of a time-lapse. The video gets one picture every 1/30 second, exactly, whatever the camera's rhythm; each is
 * mixed from several camera frames, as a slow shutter would, so that movement flows instead of jumping.
 */
class Lapse(val speed: Int) {
    /** What to do with a camera frame. */
    enum class Step { SKIP, ADD, SHOW }

    private var start = 0L
    private var next = 0L

    /** The time to write on the picture after [Step.SHOW]. */
    var time = 0L
        private set

    private val every = speed * FRAME

    /** How long before its moment a picture starts to collect light: half the way, but never so long that people vanish. */
    private val open = if (speed <= 3) every else minOf(every * 6 / 10, 12 * FRAME)

    fun step(now: Long): Step {
        if (start == 0L) {
            start = now
            time = now
            next = 1
            return Step.SHOW
        }
        val due = start + next * every
        if (now < due - SLACK) return if (now >= due - open + SLACK) Step.ADD else Step.SKIP
        // A camera that paused leaves a gap rather than a burst.
        val n = maxOf(next, (now - start + SLACK) / every)
        time = start + n * FRAME
        next = n + 1
        return Step.SHOW
    }

    companion object {
        const val FRAME = 33_333_333L
        private const val SLACK = 9_000_000L

        /** How calm the steadied path has to be, in seconds, for [speed]: a sway of seconds becomes a shake when sped up. */
        fun calm(speed: Int) = (speed * 0.7f).coerceIn(1.1f, 12f)
    }
}
