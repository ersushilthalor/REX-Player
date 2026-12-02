package xyz.mpv.rex.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PhotonSpecialVideoDetectorTest {
  @Test
  fun parsesMainWideAndTelephotoTracks() {
    val result = PhotonSpecialVideoDetector.parseMetadata(
      """
        magic=PHOTON_SPECIAL_VIDEO_V1
        main=0
        ultraWide=1
        telephoto=2
      """.trimIndent(),
      listOf(0, 1, 2),
    )

    assertNotNull(result)
    assertEquals(0, result?.main)
    assertEquals(1, result?.ultraWide)
    assertEquals(2, result?.telephoto)
  }

  @Test
  fun acceptsSpecialVideoWithoutTelephotoTrack() {
    val result = PhotonSpecialVideoDetector.parseMetadata(
      "magic=PHOTON_SPECIAL_VIDEO_V1\nmain=0\nultraWide=1\ntelephoto=-1",
      listOf(0, 1),
    )

    assertNotNull(result)
    assertEquals(-1, result?.telephoto)
  }

  @Test
  fun rejectsUnknownMetadataAndInvalidTrackIndexes() {
    assertNull(
      PhotonSpecialVideoDetector.parseMetadata(
        "magic=OTHER\nmain=0\nultraWide=1\ntelephoto=-1",
        listOf(0, 1),
      ),
    )
    assertNull(
      PhotonSpecialVideoDetector.parseMetadata(
        "magic=PHOTON_SPECIAL_VIDEO_V1\nmain=0\nultraWide=4\ntelephoto=-1",
        listOf(0, 1),
      ),
    )
  }
}
