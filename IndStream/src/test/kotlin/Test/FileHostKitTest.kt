package Test

import com.indstream.util.Base64Kit
import com.indstream.util.FileHostKit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.json.JSONArray
import org.json.JSONObject

class FileHostKitTest {

    @Test
    fun unpackFindsMixdropWurl() {
        val unpacked = FileHostKit.unpack(MIXDROP)
        assertNotNull(unpacked)
        assertTrue(unpacked.contains("MDCore.wurl"))
        assertEquals(
            "https://a-delivery42.mxcontent.net/v2/gjjjxw90fw0mg0x.mp4?s=ZCFDe9ggV-yBPpklSSX3IQ&e=1796428326&_t=1796409965",
            FileHostKit.mixdropUrl(MIXDROP),
        )
    }

    @Test
    fun packedHlsUrlsResolveRelativePaths() {
        val html = """{"hls4":"https://cdn.example/a.m3u8","hls3":"/b.m3u8","hls2":"c.m3u8"}"""
        assertEquals(
            listOf(
                "https://cdn.example/a.m3u8",
                "https://cdn.example/b.m3u8",
                "https://cdn.example/x/c.m3u8",
            ),
            FileHostKit.packedHlsUrls(html, "https://cdn.example/x/y"),
        )
    }

    @Test
    fun byseDecryptsAesGcmPayload() {
        val key = ByteArray(32) { (it + 1).toByte() }
        val parts = JSONArray()
        for (i in 0 until 30) {
            val part = when (i) {
                14 -> key.copyOfRange(0, 16)
                15 -> key.copyOfRange(16, 32)
                else -> ByteArray(16) { (i * 7).toByte() }
            }
            parts.put(Base64Kit.encode(part))
        }
        val iv = ByteArray(12) { (it * 3).toByte() }
        val plain = """{"sources":[{"quality":"x","label":"1080p","mime_type":"application/vnd.apple.mpegurl","url":"https://cdn.example/master.m3u8","height":1080}]}"""
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        val payload = cipher.doFinal(plain.toByteArray())
        val playback = JSONObject()
            .put("algorithm", "AES-256-GCM")
            .put("iv", Base64Kit.encode(iv))
            .put("payload", Base64Kit.encode(payload))
            .put("key_parts", parts)
            .put("version", "15")
        val body = JSONObject().put("playback", playback).toString()
        val media = FileHostKit.byseMedia(body)
        assertNotNull(media)
        assertEquals(1, media.size)
        assertEquals("https://cdn.example/master.m3u8", media[0].url)
        assertEquals(1080, media[0].height)
        assertTrue(media[0].isM3u8)
    }

    private val MIXDROP = """eval(function(p,a,c,k,e,d){e=function(c){return c};if(!''.replace(/^/,String)){while(c--){d[c]=k[c]||c}k=[function(e){return d[e]}];e=function(){return'\\w+'};c=1};while(c--){if(k[c]){p=p.replace(new RegExp('\\b'+e(c)+'\\b','g'),k[c])}}return p}('1.34="//3-2.7.6/33/32.31";1.30=" ";1.29="//3-2.7.6/28/27.5?26=25-24&23=22&21=20";1.19="18.5";1.17="3-2";1.16="";1.15=0;1.14="";1.13="12%11%4%10.9.8%4";',10,35,'|MDCore|delivery42|a|2F|mp4|net|mxcontent|com|theneozen|2Fpro|3A|https|referrer|adTagUrl|chromeInject|remotesub|vserver|fe4005e840fbd952bda942277568564e|vfile|1796409965|_t|1796428326|e|yBPpklSSX3IQ|ZCFDe9ggV|s|gjjjxw90fw0mg0x|v2|wurl|furl|jpg|gjjjxw90fw0mg0x_3x3|thumbs|poster'.split('|'),0,{}))"""
}
