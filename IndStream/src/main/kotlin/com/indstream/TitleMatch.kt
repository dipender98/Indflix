package com.indstream


import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*
import java.math.BigInteger
import java.net.URLEncoder
import java.util.LinkedHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject


object TitleMatch {

    private val NON_WORD = Regex("""[^\p{L}\p{N}]+""")
    private val WHITESPACE = Regex("""\s+""")
    private val AND_WORD = Regex("""\band\b""", RegexOption.IGNORE_CASE)
    private val ROMAN_IV = Regex("""\biv\b""")
    private val ROMAN_III = Regex("""\biii\b""")
    private val ROMAN_II = Regex("""\bii\b""")
    private val ROMAN_I = Regex("""\bi\b""")
    private val YEAR_TOKEN = Regex("""(19|20)\d{2}""")

    fun normalizeTitle(title: String?): String {
        if (title.isNullOrBlank()) return ""
        return title
            .lowercase()
            .trim()
            .replace(NON_WORD, " ")
            .trim()
            .replace(WHITESPACE, " ")
    }

    fun titleVariants(title: String?): List<String> {
        val n = normalizeTitle(title)
        if (n.isBlank()) return emptyList()
        val variants = linkedSetOf(n)
        if (title != null) {
            variants += normalizeTitle(title.replace("&", " and "))
            variants += normalizeTitle(title.replace(AND_WORD, "&"))
        }
        variants += n.replace("'", "")
        variants += n.replace("’", "")
        variants += n.replace(ROMAN_IV, "4")
        variants += n.replace(ROMAN_III, "3")
        variants += n.replace(ROMAN_II, "2")
        variants += n.replace(ROMAN_I, "1")
        return variants.filter { it.isNotBlank() }.distinct()
    }

    fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val dp = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) dp[i][0] = i
        for (j in 0..b.length) dp[0][j] = j
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                dp[i][j] = min(
                    min(dp[i - 1][j] + 1, dp[i][j - 1] + 1),
                    dp[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1
                )
            }
        }
        return dp[a.length][b.length]
    }

    fun titleDistance(query: String, title: String): Double {
        val q = normalizeTitle(query)
        val t = normalizeTitle(title)
        if (q.isBlank() || t.isBlank()) return 0.0
        if (q == t) return 1.0
        val qTokens = q.split(" ")
        val tTokens = t.split(" ")
        if (qTokens.all { qt -> tTokens.any { tt -> tt.startsWith(qt) } }) {
            val lenScore = q.length.toDouble() / t.length.toDouble()
            return 0.7 + 0.3 * min(1.0, lenScore)
        }
        val maxLen = maxOf(q.length, t.length)
        if (maxLen == 0) return 0.0
        return 1.0 - levenshtein(q, t).toDouble() / maxLen
    }

    fun yearMatches(queryYear: Int?, candidateYear: Int?, tolerance: Int = 2): Boolean {
        if (queryYear == null || candidateYear == null) return true
        return abs(queryYear - candidateYear) <= tolerance
    }

    fun isRelevant(query: String, title: String, queryYear: Int?, candidateYear: Int?): Boolean {
        if (!yearMatches(queryYear, candidateYear, tolerance = 2)) return false
        val q = stripYearTokens(normalizeTitle(query))
        val t = stripYearTokens(normalizeTitle(title))
        if (q.isBlank() || t.isBlank()) return q == t
        val qTokens = q.split(" ")
        val tTokens = t.split(" ")
        // Sequel/number tokens must match a candidate token exactly, not just as a prefix,
        // so "Jailer" cannot satisfy a "Jailer 2" query (and vice versa).
        val qNums = qTokens.filter { it.all { c -> c.isDigit() } }
        if (qNums.isNotEmpty() && !qNums.all { n -> tTokens.contains(n) }) return false
        val dist = titleDistance(q, t)
        // Without a year to disambiguate, require a strong title match.
        val threshold = if (queryYear == null) 0.85 else 0.7
        return dist >= threshold
    }

    private fun stripYearTokens(normalized: String): String {
        if (normalized.isBlank()) return normalized
        val stripped = normalized.split(" ")
            .filterNot { YEAR_TOKEN.matches(it) }
            .joinToString(" ")
            .trim()
        return stripped.ifBlank { normalized }
    }

    fun parseYear(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        return YEAR_TOKEN.find(raw)?.value?.toIntOrNull()
    }
}


