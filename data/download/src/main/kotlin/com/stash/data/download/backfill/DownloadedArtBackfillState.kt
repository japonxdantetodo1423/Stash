package com.stash.data.download.backfill

/**
 * What the downloaded-art backfill sweep (#928) is doing right now — the
 * story Library Health's "Missing album covers" row shows. [Running]
 * carries the sweep's row progress (with the whole-run [percent] the
 * screen shows next to the counter); [Done] the totals the sweep ended
 * with — the rows it gave a cover, and the ones still without one
 * (checked: no picture in the file and none fetched online), so a sweep
 * that could not fix everything cannot read as if it had.
 */
sealed interface DownloadedArtBackfillState {
    data object Idle : DownloadedArtBackfillState
    data class Running(val processed: Int, val total: Int) : DownloadedArtBackfillState {
        /** The whole-run percentage the screen shows next to the counter. */
        val percent: Int get() = if (total <= 0) 0 else (processed * 100 / total).coerceIn(0, 100)
    }
    /**
     * The sweep ended. [addressed] rows left with a cover address;
     * [stillMissing] were stamped with the checked-and-none sentinel —
     * nothing was found for them under the mode in force. They rejoin the
     * sweep on the next app version or a storage-mode change, when the
     * sentinel reset puts them back in play.
     */
    data class Done(val addressed: Int, val stillMissing: Int) : DownloadedArtBackfillState
}
