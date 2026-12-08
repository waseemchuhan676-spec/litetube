/*
 * Adapted from libre-tube/LibreTube (master 21f35280, 29 Nov 2026), GPL-3.0.
 * Original: com.github.libretube.player.manifest.AdaptationSet — package
 * renamed to com.litetube.app.sabr.manifest; otherwise unchanged. See the
 * README in com.litetube.app.sabr for the full attribution note.
 */
package com.litetube.app.sabr.manifest

import androidx.media3.common.C.TrackType
import androidx.media3.common.util.UnstableApi

/** Represents a set of interchangeable encoded versions of a media content component.  */
@UnstableApi
data class AdaptationSet(
    /** The [track type][androidx.media3.common.C.TrackType] of the adaptation set.  */
  val type: @TrackType Int,
  /** [Representation]s in the adaptation set.  */
  val representations: List<Representation?>
)
