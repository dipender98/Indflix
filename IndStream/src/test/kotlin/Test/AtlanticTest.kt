package Test

import com.indstream.util.LinkNaming
import com.indstream.catalog.ServerFarm
import com.indstream.catalog.ServerIdType
import com.indstream.shared.StreamEngine
import com.indstream.providers.atlantic.AtlanticResolver
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AtlanticTest {

    @Test
    fun atlantic_usesJsonResolverRoute() {
        val s = ServerFarm.allServers.first { it.id == "atlantic" }
        assertEquals("Atlantic", s.name)
        assertEquals(ServerIdType.TMDB, s.idType)
        assertTrue(s.isJsonApi)
        assertEquals(
            "https://stream.hls.lol/mbox?tmdbId=550&type=movie",
            ServerFarm.buildMovieUrl(s, "550"),
        )
        assertEquals(
            "https://stream.hls.lol/mbox?tmdbId=1399&type=tv&seasonId=2&episodeId=3",
            ServerFarm.buildTvUrl(s, "1399", 2, 3),
        )
    }

    @Test
    fun atlanticTracks_parsesTracks() {
        val json = """
            {"expiresAt":"2026-12-05T11:59:29Z","server":"Lyra","subtitles":[],"tracks":[
              {"id":"0","url":"https://cdn.example/a.mp4","kind":"mp4","quality":"1080p",
               "codec":"hevc","size":1462756782,"lang":"Hindi","mode":"dub"},
              {"id":"1","url":"not-a-url","quality":"720p"},
              {"id":"2","url":"https://cdn.example/b.m3u8","kind":"hls","quality":"720p",
               "codec":"h264","size":12,"lang":"Original","mode":"original"}
            ]}
        """.trimIndent()
        val tracks = AtlanticResolver.atlanticTracks(json)
        assertEquals(2, tracks.size)
        assertEquals("https://cdn.example/a.mp4", tracks[0].url)
        assertEquals("1080p", tracks[0].quality)
        assertEquals("hevc", tracks[0].codec)
        assertEquals("Hindi", tracks[0].language)
        assertEquals(1462756782L, tracks[0].bytes)
        assertEquals("hls", tracks[1].kind)
        assertEquals("Original", tracks[1].language)
    }

    @Test
    fun atlanticTracks_handlesMissPayloads() {
        assertTrue(AtlanticResolver.atlanticTracks("""{"error":"no_source"}""").isEmpty())
        assertTrue(AtlanticResolver.atlanticTracks("""{"tracks":[]}""").isEmpty())
        assertTrue(AtlanticResolver.atlanticTracks("nope").isEmpty())
        assertTrue(AtlanticResolver.atlanticTracks(null).isEmpty())
    }

    @Test
    fun atlanticTrackLanguages_mapToCanonicalNames() {
        assertEquals("Hindi", LinkNaming.languageLabel("Hindi"))
        assertEquals("Bengali", LinkNaming.languageLabel("Bengali"))
        assertEquals("Spanish", LinkNaming.languageLabel("Spanish (LatAm)"))
        assertEquals("Portuguese", LinkNaming.languageLabel("Portuguese (BR)"))
        assertEquals("Ukrainian", LinkNaming.languageLabel("ukr"))
        assertEquals("Original", LinkNaming.languageLabel("Original"))
        assertEquals("", LinkNaming.languageLabel(""))
    }

    @Test
    fun atlantic_streamName_followsSharedFormat() {
        val hindi = LinkNaming.displayName(
            serverName = "Atlantic",
            audioLabel = "Hindi",
            sizeLabel = "1.5GB",
            mediaLabel = "HEVC",
            originalLang = "English",
            hostLabel = "hakunaymatata",
        )
        assertEquals("Atlantic · hakunaymatata · 🎞️HEVC · 💾1.5GB · (🇮🇳 Hindi)", hindi)

        val original = LinkNaming.displayName(
            serverName = "Atlantic",
            audioLabel = "Original",
            mediaLabel = "H.264",
            originalLang = "English",
            hostLabel = "hakunaymatata",
        )
        assertEquals("Atlantic · hakunaymatata · 🎞️H.264 · (🇬🇧 English)", original)
    }

    @Test
    fun atlantic_liveMovie() = runBlocking {
        val spec = ServerFarm.allServers.first { it.id == "atlantic" }
        val out = StreamEngine.resolveOne(spec, 550, null, "movie", 0, 0)
        println("atlantic movie -> ${out.size} streams")
        for (s in out) {
            println("  ${s.qualityHint}p audio='${s.audioLabel}' size='${s.sizeLabel}' ${s.url.take(70)}")
        }
        assertTrue(out.isNotEmpty(), "atlantic must resolve live streams")
        assertTrue(out.all { it.qualityHint >= 720 }, "never emits below 720p")
        // The catalog's audio tracks change daily; assert the labelling, not one language.
        assertTrue(out.all { it.audioLabel.isNotBlank() }, "every stream must carry an audio label")
    }

    @Test
    fun atlantic_liveTv() = runBlocking {
        val spec = ServerFarm.allServers.first { it.id == "atlantic" }
        val out = StreamEngine.resolveOne(spec, 1399, null, "tv", 1, 1)
        println("atlantic tv -> ${out.size} streams")
        for (s in out) {
            println("  ${s.qualityHint}p audio='${s.audioLabel}' size='${s.sizeLabel}' ${s.url.take(70)}")
        }
        assertTrue(out.isNotEmpty(), "atlantic must resolve live TV streams")
        assertTrue(out.all { it.qualityHint >= 720 }, "never emits below 720p")
    }
}
