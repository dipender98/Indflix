package Test

import com.indstream.util.AbyssProxy
import kotlin.test.Test
import kotlin.test.assertEquals

class AbyssMultiQualityTest {

    @Test
    fun multiQualitySourcesKeepOnePerHeight() {
        val sources = AbyssProxy.parseSources(DATAS)
        assertEquals(listOf(1080, 720), sources.map { it.height })
        assertEquals(listOf("av1", "h264"), sources.map { it.codec })
    }

    @Test
    fun singleEntryUsesPageHeightAndSubHost() {
        val sources = AbyssProxy.parseSources(SINGLE, 1080)
        assertEquals(1, sources.size)
        assertEquals(1080, sources[0].height)
        assertEquals(6, sources[0].resId)
        assertEquals("hgexcwir16.sssrr.org", sources[0].domain)
        assertEquals(224322762L, sources[0].size)
    }

    @Test
    fun singleEntryKeepsUnknownHeight() {
        assertEquals(listOf(0), AbyssProxy.parseSources(SINGLE).map { it.height })
    }


    @Test
    fun rangeWindowsAreByteExactAcrossChunkBoundaries() {
        val chunk = 0x200000L
        val windows = AbyssProxy.windows(start = 0x1FF800L, end = 0x2007FFL, chunk = chunk)
        assertEquals(listOf(0L, 1L), windows.map { it.index })
        assertEquals(0x1FF800L, windows[0].offset)
        assertEquals(0x800L, windows[0].count)
        assertEquals(0L, windows[1].offset)
        assertEquals(0x800L, windows[1].count)
        assertEquals(0x1000L, windows.sumOf { it.count })
    }

    @Test
    fun rangeWindowsClampToRequestedTail() {
        val windows = AbyssProxy.windows(start = 0L, end = 0x2FFFL, chunk = 0x200000L)
        assertEquals(1, windows.size)
        assertEquals(0x3000L, windows[0].count)
        assertEquals(0L, windows[0].offset)
    }

    @Test
    fun rangeWindowsRejectEmptyWindow() {
        assertEquals(emptyList(), AbyssProxy.windows(start = 10L, end = 9L, chunk = 0x200000L))
    }

    private val SINGLE = """eyJzbHVnIjoiSXpwZ2ZOcHNnIiwibWQ1X2lkIjozMjgzNzQ5MCwidXNlcl9pZCI6NDE3OTI1LCJtZWRpYSI6IoWKXHUwMDE15I1R
XHUwMDBlezY3pfpa+1x1MDAwM8XoZv77TlKcZSjV+ln0v8lcdTAwMGLDmlx1MDAxZegoxvy0XHUwMDAy6GiSM3mhTmA9tZUpgiGF
X84rUNYwpFx1MDAxMok1PkGNXHUwMDAz79K1XHUwMDBlmkxcdTAwMTSK8eBcdTAwMTBR6rhRbjJcdTAwMDHRsM148Zj465hgXHUw
MDFjYO0gIHXmNvo+LpJMXGbDPlx1MDAwNKtKsSHDiVx1MDAxNfiEXHUwMDFhXHUwMDE5XGLjrlxyyYuJacvtRyIsImNvbmZpZyI6
eyJpc0Rvd25sb2FkIjp0cnVlfSwiaXNSYXciOnRydWUsImRhbm11Ijp7InZpZGVvSWQiOiJObFlYTW9YZ2dkcmJmODI1ZGZWdXVO
QWpsQnlsaTB6dE5rM2dNbzBNR240YUxYY0pzYmYtOGJCaHk1amFGbVhveXkzc3JMVGxMSzJtWUVuS2c1Q0pYamxkcnB4YWNFNzlx
dkkifX0=
""".trimIndent()

    private val DATAS = """
eyJzbHVnIjoiY3pvYXB0bFJIIiwibWQ1X2lkIjoyMjUwNjgwNywidXNlcl9pZCI6NDE3OTI1LCJtZWRpYSI6IkW0XVx1MDAxNMMmaXRcdTAwMT
Fa7IxltUfhTC+4X4zxl7vRSiP/cSjrWVx1MDAwMlMszHE/ya7XSPMmUEmF2qsymVx1MDAxZEFcdTAwMDW7gbIvzFx1MDAxZC258JbllfJAXHKP
/OFHQ1x1MDAxNteTrytTiXBCPVx1MDAwZqhUg0x7MW9cdTAwMTBtXHUwMDFiXG443pShdXPIf3gvsVF+PNBccuCbgFx1MDAxMSObmjc9iynk6F
JVLO2w0PObcVxmPcBXQXmQrUNcco/Q+PKBtdzFXHUwMDA1PeHuXHUwMDEw2PZ6MFBcdJiHcjS/XHUwMDE13GiYjm8gU3vbI1x1MDAwNeBcdTAw
MDPiYXBi8IhXiPYoKrJcdTAwMDH8dv6Oklx1MDAxMrNcdTAwMTVmu1RK0IkpQd2Xszzw3MjiM4iu2Es4+ze6X1jmu1x1MDAwNlx1MDAwMIud8W
shQVx1MDAwZVx1MDAwNFgpg/asTC+YOcqQ9iDYRFx1MDAwYsnix9t2yjstv2MvXHUwMDFmhEJZKC9xKn9cdTAwMTRcdTAwMTd1olx1MDAwZkN3
VTRcdTAwMDE/oS0jwE2eSd7hYafFPTlcdTAwMDN8tHXoQcH5hVx1MDAxZlxyXHUwMDFlMlx1MDAxOSDDNFx1MDAxMNGEh757XqT2VqjZXHUwMD
E12Fx1MDAxOMRFg2CeLF1ps4cqQjHfXHUwMDAyrayk3Vx1MDAxND5RLkl9XG4vx2C9iSbWvOZC7N4+XHUwMDFmeTI1wd0kNksuztF1XHK3x1jG
sSe8Xi9cdTAwMWSkoCpcdTAwMTE8t90kflx1MDAwMJ+2vM6HtjjD6qmoyzZcIpQ5s+SInk2rgewzzztgXHUwMDAzaKBcdTAwMDEjR0nUs+PUkm
RtJSUsK2Er1Dgjb32tcjjfuYfkIPVcdTAwMTBSJDPFYFx1MDAxY1x1MDAwNlx0dMDGxlx1MDAxYkO9o1LSkOhpkStmKmRcdTAwMWaGaspHPYJR
XHUwMDE4kSpJev7jwFx1MDAxN35wmVMgfJd0KN+/J86jq518eGNqXHUwMDBlv1x1MDAwM1x1MDAwNefPzJJcZvup8MBxUsPfXHUwMDFiKVovse
+cXHUwMDE3OzFdM8TR01rDRT9cdTAwMTA79Vx1MDAxMnpcbsf3g2LonsVcXHFtQcai+yu3Klx1MDAxMs8pW5VIj7VcdTAwMWSNdtVpXHUwMDBm
vLY9Jlx1MDAwZsa2rdO75ZOgSEbOelxcoOqTS1x1MDAxMz/6XCKloNJg9C+k1+mImyR/LIfO6z2yMNjROyNC8KZcdTAwMWLOW5iH5FcrOCqy1W
78Wm5oXHUwMDFjXHUwMDA1KtWVjFx1MDAwN1x0nPD8XidayFfz40+L+H2ceGA95Fxy/6KEq2m3hmdhXHUwMDE0a/HVXG70//VG+VxcjFxyri2e
buws/X2X1HOQbs5qsZ+DrpCOvJJLXHUwMDAyWVxyqPFy3SdM/J/Y7ymZXHUwMDFm09rL1z161rRcdTAwMTWkbUKiXHI5r1x1MDAxM33rXfrC2V
x1MDAwYmrDkH3A4zKnJCidPIgmPleVXHTB9dlroZnIUUNrJEjFm5iKVDydyr751TOwl46hKJbDck2w7d6mb5dQcrua8HWx1vRcdTAwMTS8kSZc
dTAwMWFcdTAwMTJSx1xu11xijclcdTAwMGbX746ame/wXHUwMDEwXHUwMDE5yEV8ftTj6KpcdTAwMTnLM1x1MDAwYpOEiJ1cdTAwMDGbb2hP2V
x1MDAxMpKR71x1MDAxMcVxXHUwMDBmeXRAXHUwMDAzK2+MeS2N26Vz1XNj6ahlXHUwMDBmoWMlR+/KXHSCXedkZEK9yj+aq197WnUxdH1XZNI5
XHUwMDAw7WRIdfmOIFx1MDAxNcFcdTAwMWNtvbVKWODBzVeCXHUwMDA3U1bO3GaDjFx1MDAwN1XSQchENV+nKcdcInyGQFxuXHUwMDA1X9gwo1
wi4fGOSmvRO7Ey2yPQy84xXHUwMDE2+lxcaq75Uo1cdTAwMWHj5Mzyb6VcdTAwMWVsYUiGvbZcdTAwMWVIZ8qU1ENltP52gkJ5fkNcdTAwMTku
ZqLywNORzjiQivprNoFKgi+62JGOWn43lEgq8XqfXGa6vWaPXHUwMDFi7aJcdTAwMWLPd/PgVvakh4VCcV1Rzpi+XHUwMDAw2UVxOU1XWFx1MD
AxYlv2PqjfY1xiQWuGKkNvk3I8869cdTAwMWHaNN+wT3jx+lx1MDAxOI6O41x1MDAwMlx1MDAxNWqmJ1x1MDAxMXzQNc7UtvZ+SF2/PmiRRK8v
Ki1cdTAwMTGhaGJcXPTrXHUwMDAyROyo/Fx0XHLY42ZpozchXHUwMDA2P25JTD6sKlx1MDAwNqcqs2R36unQXHUwMDE3pavjkGBcdTAwMTebq5
tz0MaLzICXnlx1MDAxY6Kbjlx1MDAwNkYkypRLXHUwMDAyQujrqrOROe/M3E+voSmy5LO1bGqwiiBzoTlm67RXtFx1MDAxYpbkmKtlzWyt4Vx1
MDAxYnmP7qqiN5EtSz48WJNcdTAwMDdcYjpz1NFCXGLlXHUwMDAwWPXo9/0hX/SEMNLmc0jydFxmJlvGbf0x0YtcdTAwMTSmXGItXHUwMDE5XG
JcdTAwMGJuVlx1MDAwM3jlOcZcdTAwMWVhXGZQqF5cYpTFQjrdeJC9U+ckiNuvScRcdTAwMTP9XHUwMDA3dlx1MDAwZVx1MDAwNUJZgIv9JJS6
mGNWujpcdTAwMDZcdTAwMTdEn1x1MDAwNq/IXGLGlOh+q1XuUSPN0v1cdTAwMTTxzkr4Ybo6o1xy8nzao1xmj6LwYNtcclx1MDAwZVwizY6uKV
5CgfhcdTAwMWRcYlhR+Vx1MDAwZY30XiFAXHUwMDE5/l6aWf2lqatccvabRSCfYIl4LyUsx3Rccq3zSlxmR+/GpVx1MDAxZVx1MDAwMFx1MDAx
ZJjcxzxaZKspt+NcdTAwMTBfilx1MDAwNVx1MDAwMlwiVVx1MDAxNCRfa2ftXCKJXHUwMDEwvIKf4lx1MDAxM2rExIHbmqFcdTAwMTW+JnlcdT
AwMGJcdTAwMWG/hd9GkZQlVVtHRsUqzSOdTlLuh0zj/CBcdTAwMDGUKFT7WulcdTAwMTHXizNcdTAwMTKQXHUwMDAz+pLV1Vx1MDAwYkVcdTAw
MDHtJ6jlTVx1MDAwNUGKcubbereVvY7bkKvbzVx1MDAwNOSgT+GHJfmsn121aVnbhky10LYtX1x0dpVcdTAwMDHCRJ+2XHUwMDBmkUW1aS3JPl
x1MDAxN1x1MDAwMeOn9VxcXVpcdTAwMDdcdTAwMWZ2g1x1MDAxZXfMZSponts2TzRRflxubbCRR+Is7c1mME3um1dYUVx1MDAxMm9oXHUwMDE0
XHUwMDE3widcdTAwMDekTOvudVx1MDAwNmZ9IMGxZb2f5D1cdTAwMTFBScNcdTAwMWFcXH9cdCxkXHUwMDA37/iaRFx1MDAwNlx1MDAwND/U2v
H9XbJUeW+6wFx1MDAxNVx1MDAwMtAhqZWybzFKTHCsqpTxmSj9aDHzoK/YQ1q2XCJcdD6a7Vx1MDAxNK5RnHJvQ7dJWVx1MDAxM+hcdTAwMWFM
ne1X8jJ0xrAp6rhXwMXoL32kmIUs6VfoOIZ5pGbKhc7hSJ/V5Z1cdTAwMDbbb7TDiN28ukn+jcdo20igvC7Np1x1MDAxYY5b4qku3UZcdTAwMT
S8IyaVWDBcdTAwMWX+XG7sidNcdTAwMTeCVEVvZlx1MDAxM8+7ONpUL5x4xzG2XHUwMDBl2XuO3XVhXHUwMDA1fcd950fNZlx1MDAxY21MmIuy
XHUwMDFicSNB4/y+9vF96vJcdTAwMDb9uWdcdTAwMDHkLTCehZVcdTAwMGI6K9qcU5/EonM4JGyLy1x1MDAwZZZMoHRzXHUwMDBiuVwiXGI+/L
NcdTAwMTi9PTn9qJBQYVx1MDAxM1BO5zk1XHUwMDFh79DyXHUwMDA154RTb7FSlNNm5ED3M1x1MDAwYr2jXGawPkxNOFVy2ifmw8Iz8Shl21xm
qrFcdTAwMTWe4PV9i1fXOCNcdTAwMWVcdTAwMTjaUkY6XHUwMDA0p1x1MDAxYUlT/Fx1MDAxZE1+hi+OOa2p8zKU9cc2I8QgXCLZ6/2bTzMgM1
x1MDAxZr7TOVx1MDAxN5OP6NdcdTAwMTL+/lx1MDAxMVqEqvZpsijpRvHcXHUwMDBlULVcdTAwMWEvyUBvaVx0inU+eYJ65jFJyDqHalx1MDAw
NUjAOaqVSM9jjue0MKDUctclttOBYNvqhCSpXHUwMDAyY3NcdTAwMTH2j/j4VvKlnj1BP1xyNqp/UMahkX08X86hZ1x1MDAxMqyIJcBRNbGzbF
x1MDAxNixvfW5VK5Vx4btZY0oiLCJjb25maWciOnsicG9zdGVyIjp0cnVlLCJwcmV2aWV3Ijp0cnVlLCJpc0Rvd25sb2FkIjp0cnVlfSwiZGFu
bXUiOnsidmlkZW9JZCI6Im9uMUJfalRpbHA1TEhnQXZ5bDdxQkNfU1g4SWl2UzEyTWJRU1dGc01zdV82Vm1nNVVmTGRGemdTWVZmMWZfck5pME
96bXkzU05FRHRCUUtMbWdoOUNPbWw3SGFMeXhob2JwOCJ9fQ==
""".trimIndent()
}
