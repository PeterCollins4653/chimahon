package chimahon.dictionary.ko

import org.junit.jupiter.api.Assertions.assertEquals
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
    fun `compound jamo round-trip preserves syllable boundaries`() {
        val samples = listOf(
            "도와서", "고마워", "찾아왔다", "갖췄다", "나눴다", "됐다",
            "읽지않다", "안하다", "읽어", "없었다", "사과예요", "아녜요",
        )
        for (sample in samples) {
            val roundTrip = HachidoriKoreanDeinflector.assembleFull(
                HachidoriKoreanDeinflector.disassembleFull(sample),
            )
            assertEquals(sample, roundTrip, "Round-trip failed for $sample")
        }
    }

    @Test
    fun `deinflects irregulars, vowel contractions, noun copulas, and custom web-novel forms`() {
        val cases = listOf(
            // Irregulars & contractions (require compound-Jamo splitting)
            "들어서" to listOf("들다", "듣다"),
            "도와서" to listOf("돕다"),
            "고마워" to listOf("고맙다"),
            "고마웠다" to listOf("고맙다"),
            "나아서" to listOf("나다", "낫다"),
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

            // Custom web-novel, quotative, and unspaced auxiliary rules
            "먹는다고" to listOf("먹다"),
            "먹겠도다" to listOf("먹다"),
            "읽지않다" to listOf("읽다"),
            "먹지않았다" to listOf("먹다"),
            "읽고있다" to listOf("읽다"),
            "먹고싶다" to listOf("먹다"),
            "먹어봤다" to listOf("먹다"),
            "먹어버렸다" to listOf("먹다"),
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
}
