package chimahon.dictionary.ko

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HachidoriKoreanDeinflectorTest {

    private fun candidatesFor(surface: String): Set<String> {
        return HachidoriKoreanDeinflector.preProcess(surface)
            .flatMap { variant -> HachidoriKoreanDeinflector.deinflect(variant, "ko") }
            .map { it.text }
            .toSet()
    }

    @Test
    fun `compound jamo round-trip and NFC normalization preserve syllable boundaries`() {
        val samples = listOf(
            "도와서", "고마워", "찾아왔다", "갖췄다", "나눴다", "됐다",
            "읽지않다", "안하다", "읽어", "없었다", "사과예요", "아녜요",
            "學校", "K팝", "ㅋㅋ",
        )
        for (sample in samples) {
            val roundTrip = HachidoriKoreanDeinflector.assembleFull(
                HachidoriKoreanDeinflector.disassembleFull(sample),
            )
            assertEquals(sample, roundTrip, "Round-trip failed for $sample")
        }

        // NFD conjoining Jamo (먹ㅇㅓㅆㅇㅓㅇㅛ -> 먹었어요 -> 먹다)
        val nfdMeogeosseoyo = "\u1106\u1165\u11A8\u110B\u1165\u11BB\u110B\u1165\u110B\u116D"
        assertEquals("ㅁㅓㄱㅇㅓㅆㅇㅓㅇㅛ", HachidoriKoreanDeinflector.disassembleFull(nfdMeogeosseoyo))
        assertTrue("먹다" in candidatesFor(nfdMeogeosseoyo), "NFD conjoining Jamo should deinflect to 먹다")
    }

    @Test
    fun `deinflects irregulars, vowel contractions, noun copulas, and custom web-novel forms`() {
        val cases = listOf(
            // Irregulars & contractions (require compound-Jamo splitting)
            "들어서" to listOf("들다", "듣다"),
            "도와서" to listOf("돕다"),
            "고마워" to listOf("고맙다"),
            "고마웠다" to listOf("고맙다"),
            "나아서" to listOf("낫다"),
            "나서" to listOf("나다"),
            "달라서" to listOf("다르다"),
            "불러" to listOf("부르다"),
            "불렀다" to listOf("부르다"),
            "써서" to listOf("쓰다"),
            "파래서" to listOf("파랗다"),
            "압니다" to listOf("알다"),
            "아니까" to listOf("알다"),
            "갖췄다" to listOf("갖추다"),
            "나눴다" to listOf("나누다"),
            "나눠" to listOf("나누다"),
            "찾아왔다" to listOf("찾아오다"),
            "찾아온다" to listOf("찾아오다"),
            "찾아봐" to listOf("찾아보다"),
            "찾아왔다고" to listOf("찾아오다"),
            "됐다" to listOf("되다"),
            "돼" to listOf("되다"),
            "갔다" to listOf("가다"),
            "섰다" to listOf("서다"),
            "냈다" to listOf("내다"),
            "켰다" to listOf("켜다"),
            "했다" to listOf("하다"),
            "예뻐지셨습니다" to listOf("예쁘다", "예뻐지다"),

            // Noun + copula stripping
            "사과야" to listOf("사과"),
            "선생님이야" to listOf("선생님"),
            "사과예요" to listOf("사과"),
            "사과에요" to listOf("사과"),
            "선생님이에요" to listOf("선생님"),
            "선생님이예요" to listOf("선생님"),
            "사과라도" to listOf("사과"),
            "학생이라고" to listOf("학생"),
            "입니다만" to listOf("이다"),

            // 아니다 contractions & variants
            "아니야" to listOf("아니다"),
            "아니에요" to listOf("아니다"),
            "아니예요" to listOf("아니다"),
            "아녜요" to listOf("아니다"),
            "아녀요" to listOf("아니다"),
            "아니어서" to listOf("아니다"),
            "아니었다" to listOf("아니다"),
            "아니였다" to listOf("아니다"),
            "아니라도" to listOf("아니다"),
            "아니라서" to listOf("아니다"),

            // Custom web-novel, quotative, and chained unspaced auxiliary rules
            "먹는다고" to listOf("먹다"),
            "먹겠도다" to listOf("먹다"),
            "읽지않다" to listOf("읽다"),
            "먹지않았다" to listOf("먹다"),
            "먹지않았지만" to listOf("먹다"),
            "먹지못했지만" to listOf("먹다"),
            "먹지마세요" to listOf("먹다"),
            "읽고있다" to listOf("읽다"),
            "읽고있으면" to listOf("읽다"),
            "먹고싶다" to listOf("먹다"),
            "먹고싶은데" to listOf("먹다"),
            "먹어봤다" to listOf("먹다"),
            "먹어봤자" to listOf("먹다"),
            "가봤다" to listOf("가다"),
            "먹어버렸다" to listOf("먹다"),
            "먹어버리면" to listOf("먹다"),
            "써놓았다" to listOf("쓰다"),
            "살거야" to listOf("살다"),
            "가랬어" to listOf("가다"),
            "먹댔어요" to listOf("먹다"),
        )

        val failures = mutableListOf<String>()
        for ((surface, expected) in cases) {
            val candidates = candidatesFor(surface)
            val missing = expected.filterNot { it in candidates }
            if (missing.isNotEmpty()) {
                failures += "$surface missing $missing (got ${candidates.take(8)})"
            }
        }
        assertTrue(failures.isEmpty(), "Failures (${failures.size}):\n${failures.joinToString("\n")}")
    }

    @Test
    fun `enforces stem constraints and rejects negative false-positive cases`() {
        val negatives = listOf(
            // Upstream hoshidicts cases.tsv negative traps
            "나아서" to "나다",
            "나아요" to "나다",
            "나아도" to "나다",
            "나았다" to "나다",
            "몰라요" to "몰다",
            "불러요" to "불다",
            "달라요" to "달다",
            "들은" to "들다",
            "들으면" to "들다",
            "가습니다" to "가다",
            "넓니다" to "널다",
            "감기로" to "감다",
            "사고는" to "사다",
            "물건만" to "물다",
            "걸려" to "걸다",
            "네" to "다",
            "아서" to "다",
            "어서" to "다",
            "에요" to "다",
            "말야" to "말다",
            // Phonological coda guards on noun + copula
            "책야" to "책",
            "사과이에요" to "사과",
        )

        val failures = mutableListOf<String>()
        for ((surface, forbidden) in negatives) {
            val candidates = candidatesFor(surface)
            if (forbidden in candidates) {
                failures += "$surface unexpectedly produced forbidden candidate '$forbidden'"
            }
        }
        assertTrue(failures.isEmpty(), "Negative check failures (${failures.size}):\n${failures.joinToString("\n")}")
    }

    @Test
    fun `filters out non-dictionary intermediate states`() {
        val meogeosseoyo = candidatesFor("먹었어요")
        assertTrue("먹었어요" in meogeosseoyo)
        assertTrue("먹다" in meogeosseoyo)
        assertFalse("먹었" in meogeosseoyo, "Intermediate past stem '먹었' should not be emitted")

        val gagesseoyo = candidatesFor("가겠어요")
        assertTrue("가다" in gagesseoyo)
        assertFalse("가겠" in gagesseoyo, "Intermediate future stem '가겠' should not be emitted")

        val badeuseyo = candidatesFor("받으세요")
        assertTrue("받다" in badeuseyo)
        assertFalse("받으시" in badeuseyo, "Intermediate honorific stem '받으시' should not be emitted")
    }
}
