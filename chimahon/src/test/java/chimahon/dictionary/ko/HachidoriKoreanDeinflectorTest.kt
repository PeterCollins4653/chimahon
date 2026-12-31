package chimahon.dictionary.ko

import chimahon.TermResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.text.Normalizer

class HachidoriKoreanDeinflectorTest {

    private fun candidatesFor(surface: String): Set<String> {
        return HachidoriKoreanDeinflector.preProcess(surface)
            .flatMap { variant -> HachidoriKoreanDeinflector.deinflect(variant, "ko") }
            .map { it.text }
            .toSet()
    }

    @Test
    fun `every modern syllable round trips from NFC and NFD`() {
        for (ch in '가'..'힣') {
            val syllable = ch.toString()
            val jamo = HachidoriKoreanDeinflector.disassembleFull(syllable)
            val nfd = Normalizer.normalize(syllable, Normalizer.Form.NFD)
            assertEquals(jamo, HachidoriKoreanDeinflector.disassembleFull(nfd), syllable)
            assertEquals(syllable, HachidoriKoreanDeinflector.assembleFull(jamo), syllable)
        }
    }

    @Test
    fun `original spelling comes first and is unrestricted even when jamo reassemble differently`() {
        val nfd = Normalizer.normalize("먹었어요", Normalizer.Form.NFD)
        for (surface in listOf("ㄳ", "ㅘ", "진짜ㅋㅋ", "좋다ㅋ", "먹었어요", nfd)) {
            val input = HachidoriKoreanDeinflector.preProcess(surface).single()
            val results = HachidoriKoreanDeinflector.deinflect(input, "ko")
            assertEquals(surface, results.first().text)
            assertEquals(0, results.first().conditionsOut)
            assertEquals(results.size, results.distinctBy { it.text }.size)
        }
        assertTrue(candidatesFor(nfd).containsAll(listOf("먹었어요", "먹다")))
        assertTrue("먹었어요" in HachidoriKoreanDeinflector.lemmaVariants(nfd))
        assertTrue(candidatesFor("").isEmpty())
    }

    @Test
    fun `tagged senses must fit the candidate but exact and untagged entries survive`() {
        fun entry(text: String, rules: String) = TermResult(text, "", rules, emptyArray(), emptyArray(), emptyArray())

        val cases = listOf(
            Triple("떨어졌다", "떨다", "adj"),
            Triple("예쁘는", "예쁘다", "v"),
        )
        for ((surface, lemma, expected) in cases) {
            val candidate = HachidoriKoreanDeinflector.deinflect(surface, "ko").single { it.text == lemma }
            val wrong = if (expected == "v") "adj" else "v"
            for (rules in listOf(wrong, "n", "unknown $wrong")) {
                assertFalse(HachidoriKoreanDeinflector.matchesRules(candidate.conditionsOut, rules), "$surface / $rules")
                val filter = HachidoriKoreanDeinflector.MatchFilter { arrayOf(entry(it, rules)) }
                assertFalse(filter.accepts(candidate))
            }
            for (rules in listOf(expected, "n\t$expected", "$wrong,$expected", "", "custom")) {
                assertTrue(HachidoriKoreanDeinflector.matchesRules(candidate.conditionsOut, rules), "$surface / $rules")
                val filter = HachidoriKoreanDeinflector.MatchFilter { arrayOf(entry(it, wrong), entry(it, rules)) }
                assertTrue(filter.accepts(candidate))
            }
            val exact = HachidoriKoreanDeinflector.deinflect(lemma, "ko").first()
            assertTrue(HachidoriKoreanDeinflector.matchesRules(exact.conditionsOut, wrong))
            val filter = HachidoriKoreanDeinflector.MatchFilter { error("Exact match queried twice") }
            assertTrue(filter.accepts(exact))
        }
    }

    @Test
    fun `multiple derivations of a lemma retain all allowed parts of speech`() {
        val result = HachidoriKoreanDeinflector.deinflect("건강하려면", "ko").single { it.text == "건강하다" }
        assertTrue(HachidoriKoreanDeinflector.matchesRules(result.conditionsOut, "adjective"))
        assertTrue(HachidoriKoreanDeinflector.matchesRules(result.conditionsOut, "verb"))
        assertFalse(HachidoriKoreanDeinflector.matchesRules(result.conditionsOut, "noun"))
    }

    @Test
    fun `bare copula forms match verb-tagged ida dictionaries`() {
        for (surface in listOf("입니다", "입니다만", "이에요", "예요", "이라서", "이야", "이라면")) {
            val candidate = HachidoriKoreanDeinflector.deinflect(surface, "ko").single { it.text == "이다" }
            for (rules in listOf("v", "ida", "particle", "")) {
                assertTrue(HachidoriKoreanDeinflector.matchesRules(candidate.conditionsOut, rules), "$surface / $rules")
            }
        }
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

            // Noun + copula stripping (including 1-syllable vowel nouns & conjugated copulas)
            "배예요" to listOf("배"),
            "차야" to listOf("차"),
            "집이에요" to listOf("집"),
            "사과야" to listOf("사과"),
            "선생님이야" to listOf("선생님"),
            "사과예요" to listOf("사과"),
            "사과에요" to listOf("사과"),
            "선생님이에요" to listOf("선생님"),
            "선생님이예요" to listOf("선생님"),
            "사과라도" to listOf("사과"),
            "학생이라고" to listOf("학생"),
            "입니다만" to listOf("이다"),
            "때임" to listOf("때"),
            "학생이었어" to listOf("학생"),
            "선생님이셨어요" to listOf("선생님"),
            "친군데" to listOf("친구"),
            "친구잖아요" to listOf("친구"),
            "친구거든요" to listOf("친구"),
            "학생이라니" to listOf("학생"),
            "친굴까" to listOf("친구"),
            "학생이었을텐데" to listOf("학생"),
            "친구일지도" to listOf("친구"),
            "친구래요" to listOf("친구"),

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
            "도울거야" to listOf("돕다"),
            "걸을거야" to listOf("걷다"),
            "하실거예요" to listOf("하다"),
            "할꺼야" to listOf("하다"),
            "만들꺼예요" to listOf("만들다"),
            "먹을께요" to listOf("먹다"),
            "가랬어" to listOf("가다"),
            "먹댔어요" to listOf("먹다"),
            "먹대서" to listOf("먹다"),
            "먹댔는데" to listOf("먹다"),
            "했더래" to listOf("하다"),
            "먹으랬는데" to listOf("먹다"),
            "가쟀어" to listOf("가다"),
            "먹자더라" to listOf("먹다"),

            // Generalized unspaced auxiliaries, compound endings & irregular stacking
            "도와줘" to listOf("돕다"),
            "만들어드렸어" to listOf("만들다"),
            "적어뒀다" to listOf("적다"),
            "울어댔다" to listOf("울다"),
            "이겨낼" to listOf("이기다"),
            "열려있어" to listOf("열리다"),
            "누워있었다" to listOf("눕다"),
            "구워먹었다" to listOf("굽다"),
            "걸어갔다" to listOf("걷다"),
            "물어봤어요" to listOf("묻다"),
            "실어놨어" to listOf("싣다"),
            "지어놨다" to listOf("짓다"),
            "불러줬어" to listOf("부르다"),
            "흘러내렸다" to listOf("흐르다"),
            "퍼줬어" to listOf("푸다"),
            "아파보여" to listOf("아프다"),
            "좋아보인다" to listOf("좋다"),
            "여쭤봤어요" to listOf("여쭈다"),
            "알려주셨습니다" to listOf("알리다"),
            "읽고계세요" to listOf("읽다"),
            "알게됐다" to listOf("알다"),
            "가곤했다" to listOf("가다"),
            "갈텐데" to listOf("가다"),
            "추웠을텐데" to listOf("춥다"),
            "할테니까" to listOf("하다"),
            "잊어버렸을텐데" to listOf("잊다"),
            "먹어야돼" to listOf("먹다"),
            "가야해요" to listOf("가다"),
            "할수있다" to listOf("하다"),
            "할수밖에" to listOf("하다"),
            "할줄알아" to listOf("하다"),
            "갈줄몰랐어" to listOf("가다"),
            "먹을줄이야" to listOf("먹다"),
            "갈것같다" to listOf("가다"),
            "죽을뻔했다" to listOf("죽다"),
            "모르는척했다" to listOf("모르다"),
            "갈지도" to listOf("가다"),
            "할듯" to listOf("하다"),

            // Intentional connectives (chained through -(으)려고 / -(으)ㄹ려고)
            "먹으려다가" to listOf("먹다"),
            "살려다가" to listOf("살다"),
            "도우려다가" to listOf("돕다"),
            "걸으려다가" to listOf("걷다"),
            "만들려는" to listOf("만들다"),
            "드시려던" to listOf("들다"),
            "될려나" to listOf("되다"),
            "먹을려나" to listOf("먹다"),

            // Verb delimiters, derivational suffixes & colloquial web-novel spellings
            "먹질" to listOf("먹다"),
            "잊어만" to listOf("잊다"),
            "먹기만" to listOf("먹다"),
            "먹고만" to listOf("먹다"),
            "공주다워요" to listOf("공주"),
            "사랑스러워요" to listOf("사랑"),
            "평화로워요" to listOf("평화"),
            "됬는데" to listOf("되다"),
            "안되요" to listOf("안되다"),
            "순" to listOf("수"),
            "땐" to listOf("때"),

            // PR #210 gap fixes: consonant -되, 하-contractions (§40), spoken/quotative extras, written connectives
            "먹되" to listOf("먹다"),
            "듣되" to listOf("듣다"),
            "생각지" to listOf("생각하다"),
            "생각지도" to listOf("생각하다"),
            "생각건대" to listOf("생각하다"),
            "간편치" to listOf("간편하다"),
            "흔치" to listOf("흔하다"),
            "간편케" to listOf("간편하다"),
            "먹느냬" to listOf("먹다"),
            "좁으냬" to listOf("좁다"),
            "먹었잖니" to listOf("먹다"),
            "먹데" to listOf("먹다"),
            "먹어선" to listOf("먹다"),
            "하는거야" to listOf("하다"),
            "가려구" to listOf("가다"),
            "맛있더라구요" to listOf("맛있다"),
            "먹었다구" to listOf("먹다"),
            "있읍니다" to listOf("있다"),
            "주쇼" to listOf("주다"),
            "먹건마는" to listOf("먹다"),
            "간들" to listOf("가다"),
            "가나마" to listOf("가다"),
            "가니만큼" to listOf("가다"),
            "갈뿐더러" to listOf("가다"),
            "가련만" to listOf("가다"),
            "가려니와" to listOf("가다"),
            "가렷다" to listOf("가다"),
            "갑디다" to listOf("가다"),

            // Modern Korean grammar additions (from korean_grammar audit)
            "간대도" to listOf("가다"),
            "먹는다거나" to listOf("먹다"),
            "간다든지" to listOf("가다"),
            "갔다던데" to listOf("가다"),
            "먹는답시고" to listOf("먹다"),
            "가려거든" to listOf("가다"),
            "먹으려는데" to listOf("먹다"),
            "가렴" to listOf("가다"),
            "먹는데도" to listOf("먹다"),
            "가면서도" to listOf("가다"),
            "먹고서야" to listOf("먹다"),
            "먹기는요" to listOf("먹다"),
            "먹습니다만" to listOf("먹다"),
            "먹는지라" to listOf("먹다"),
            "학생인지라" to listOf("학생"),
            "먹어서인지" to listOf("먹다"),
            "좋구만요" to listOf("좋다"),
            "친구라는" to listOf("친구"),
            "사랑이란" to listOf("사랑"),
            "친구랄까" to listOf("친구"),
            "학생이랍니다" to listOf("학생"),
            "아냐" to listOf("아니다"),
            "누굴" to listOf("누구"),
            "사랑스런" to listOf("사랑"),
            "알게해줘" to listOf("알다"),
            "보고파" to listOf("보다"),
            "좋긴해" to listOf("좋다"),

            // Restored contractions & spaced -고/구 싶다
            "먹고 싶어요" to listOf("먹다"),
            "먹구 싶어" to listOf("먹다"),
            "가구 싶다" to listOf("가다"),
            "누군" to listOf("누구"),
            "어딜" to listOf("어디"),
            "어딘" to listOf("어디"),
            "아버진" to listOf("아버지"),
            "엄만" to listOf("엄마"),
            "아빤" to listOf("아빠"),
            "이야긴" to listOf("이야기"),
            "전시횐" to listOf("전시회"),
            "전시횔" to listOf("전시회"),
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
            // Guarded false-positive traps from PR #210 triage
            "정치" to "정하다",
            "가구" to "가다",
            "안되" to "안다",
            "오락" to "오다",
            "파란" to "파다",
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
