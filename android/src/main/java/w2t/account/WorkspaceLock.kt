package w2t.account

/** Elapsed realtime includes deep sleep. Never persist an unlocked session across process death. */
internal class WorkspaceLock {
    var locked = true
        private set
    private var stopped: Long? = null

    fun confirm() {
        locked = false
        stopped = null
    }

    fun lock() { locked = true }

    fun stop(now: Long) { stopped = now }

    fun start(now: Long, minutes: Int) {
        val previous = stopped ?: return
        if (now < previous || now - previous >= minutes.coerceIn(0, 30) * 60_000L) lock()
        stopped = null
    }
}
