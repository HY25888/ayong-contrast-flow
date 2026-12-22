package io.github.hy25888.ayong.contrast

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * 行为基准来自 Xime 的 UnitContrastCombinationTest，
 * 并补充了词库切换与 JSON 持久化测试。
 */
class ContrastFlowTest {

    private class SequenceContext(
        var combineContextEnabled: Boolean = true,
        var combineGlobalEnabled: Boolean = false,
        var combineThreshold: Int = ContrastFlow.DEFAULT_COMBINE_THRESHOLD,
        var validator: WordValidator? = WordValidator { true },
    ) {
        private var secondLast = ""
        private var last = ""

        fun commit(flow: ContrastFlow, unit: String) {
            flow.learn(
                unit = unit,
                previousUnit = last,
                beforePreviousUnit = secondLast,
                mode = ContrastFlow.MODE_PINYIN,
                options = LearnOptions(
                    combineContextEnabled = combineContextEnabled,
                    combineGlobalEnabled = combineGlobalEnabled,
                    combineThreshold = combineThreshold,
                    validator = validator,
                ),
            )
            secondLast = last
            last = unit
        }
    }

    private fun candidates(flow: ContrastFlow, unit: String): List<String> =
        flow.predict(
            previousUnit = unit,
            mode = ContrastFlow.MODE_PINYIN,
            topK = 20,
            sortByFrequency = false,
        ).map { it.text }

    @Test
    fun `second occurrence of A B C creates combined contrast`() {
        val flow = ContrastFlow()
        val sequence = SequenceContext()

        listOf("我", "喜欢", "你").forEach { sequence.commit(flow, it) }
        assertFalse(candidates(flow, "我").contains("喜欢你"))

        listOf("我", "喜欢", "你").forEach { sequence.commit(flow, it) }

        assertTrue(candidates(flow, "我").contains("喜欢你"))
        assertFalse(candidates(flow, "你").contains("我喜欢"))
    }

    @Test
    fun `combined contrast also follows the unit observed after C`() {
        val flow = ContrastFlow()
        val sequence = SequenceContext()

        listOf("我", "喜欢", "你的", "小狗狗", "我", "喜欢", "你的").forEach {
            sequence.commit(flow, it)
        }

        assertTrue(candidates(flow, "我").contains("喜欢你的"))
        assertTrue(candidates(flow, "喜欢你的").contains("小狗狗"))
    }

    @Test
    fun `existing combined contrast also gets the later observed unit`() {
        val flow = ContrastFlow()
        val sequence = SequenceContext()

        listOf("我", "喜欢", "你的", "我", "喜欢", "你的").forEach {
            sequence.commit(flow, it)
        }
        assertFalse(candidates(flow, "喜欢你的").contains("小狗狗"))

        listOf("小狗狗", "我", "喜欢", "你的").forEach {
            sequence.commit(flow, it)
        }
        assertTrue(candidates(flow, "喜欢你的").contains("小狗狗"))
    }

    @Test
    fun `different first unit does not trigger combination`() {
        val flow = ContrastFlow()
        val sequence = SequenceContext()

        listOf("我", "喜欢", "你").forEach { sequence.commit(flow, it) }
        listOf("他", "喜欢", "你").forEach { sequence.commit(flow, it) }

        assertFalse(candidates(flow, "我").contains("喜欢你"))
        assertFalse(candidates(flow, "他").contains("喜欢你"))
    }

    @Test
    fun `combination is not created when combined word is not in dictionary`() {
        val flow = ContrastFlow()
        var allowed = false
        val checkedWords = mutableListOf<String>()
        val sequence = SequenceContext(validator = { word ->
            checkedWords.add(word)
            allowed && word == "喜欢你"
        })

        listOf("我", "喜欢", "你").forEach { sequence.commit(flow, it) }
        listOf("我", "喜欢", "你").forEach { sequence.commit(flow, it) }

        assertFalse(candidates(flow, "我").contains("喜欢你"))
        assertTrue(checkedWords.contains("喜欢你"))

        allowed = true
        listOf("我", "喜欢", "你").forEach { sequence.commit(flow, it) }
        assertTrue(candidates(flow, "我").contains("喜欢你"))
    }

    @Test
    fun `global count combines same pair across different previous units`() {
        val flow = ContrastFlow()
        val sequence = SequenceContext(
            combineContextEnabled = false,
            combineGlobalEnabled = true,
        )

        listOf("我", "喜欢", "你", "他", "喜欢", "你").forEach {
            sequence.commit(flow, it)
        }

        assertTrue(candidates(flow, "他").contains("喜欢你"))
    }

    @Test
    fun `switching scope keeps existing global counts`() {
        val flow = ContrastFlow()
        val sequence = SequenceContext()
        listOf("我", "喜欢", "你").forEach { sequence.commit(flow, it) }

        sequence.combineContextEnabled = false
        sequence.combineGlobalEnabled = true
        listOf("他", "喜欢", "你").forEach { sequence.commit(flow, it) }

        assertTrue(candidates(flow, "他").contains("喜欢你"))
    }

    @Test
    fun `context and global can be enabled simultaneously`() {
        val flow = ContrastFlow()
        val sequence = SequenceContext(
            combineContextEnabled = true,
            combineGlobalEnabled = true,
        )

        listOf("我", "喜欢", "你", "他", "喜欢", "你").forEach {
            sequence.commit(flow, it)
        }

        assertTrue(candidates(flow, "他").contains("喜欢你"))
        assertFalse(candidates(flow, "我").contains("喜欢你"))
    }

    @Test
    fun `custom threshold can create combination on first occurrence`() {
        val flow = ContrastFlow()
        val sequence = SequenceContext(combineThreshold = 1)

        listOf("我", "喜欢", "你").forEach { sequence.commit(flow, it) }

        assertTrue(candidates(flow, "我").contains("喜欢你"))
    }

    @Test
    fun `custom threshold waits until configured occurrence`() {
        val flow = ContrastFlow()
        val sequence = SequenceContext(combineThreshold = 3)

        listOf("我", "喜欢", "你").forEach { sequence.commit(flow, it) }
        listOf("我", "喜欢", "你").forEach { sequence.commit(flow, it) }
        assertFalse(candidates(flow, "我").contains("喜欢你"))

        listOf("我", "喜欢", "你").forEach { sequence.commit(flow, it) }
        assertTrue(candidates(flow, "我").contains("喜欢你"))
    }

    @Test
    fun `successful combination cools down one step before next combination`() {
        val flow = ContrastFlow()
        val sequence = SequenceContext(combineThreshold = 1)

        listOf("我", "喜欢", "你", "小狗狗", "可爱").forEach {
            sequence.commit(flow, it)
        }

        assertTrue(candidates(flow, "喜欢你").contains("小狗狗"))
        assertTrue(candidates(flow, "喜欢你").contains("小狗狗可爱"))
        assertFalse(candidates(flow, "喜欢你").contains("喜欢你的小狗狗"))
    }

    @Test
    fun `triple statistics survive clearUnitState`() {
        val flow = ContrastFlow()
        val firstSequence = SequenceContext()
        listOf("我", "喜欢", "你").forEach { firstSequence.commit(flow, it) }

        flow.clearTurnState()
        val secondSequence = SequenceContext()
        listOf("我", "喜欢", "你").forEach { secondSequence.commit(flow, it) }

        assertTrue(candidates(flow, "我").contains("喜欢你"))
    }

    @Test
    fun `punctuation units do not create combined contrast`() {
        val flow = ContrastFlow()
        val sequence = SequenceContext()

        listOf("我", "喜欢", "。").forEach { sequence.commit(flow, it) }
        listOf("我", "喜欢", "。").forEach { sequence.commit(flow, it) }

        assertFalse(candidates(flow, "我").contains("喜欢。"))
    }

    @Test
    fun `unit contrast prefixes are capped`() {
        val flow = ContrastFlow()
        for (i in 0 until 2005) {
            flow.learn(
                unit = "后$i",
                previousUnit = "前$i",
                mode = ContrastFlow.MODE_PINYIN,
                options = LearnOptions(validator = null),
            )
        }

        assertTrue(flow.size() <= 2000)
    }

    @Test
    fun `clear learned data removes learned contrasts`() {
        val flow = ContrastFlow()
        flow.learn(
            unit = "你",
            previousUnit = "喜欢",
            mode = ContrastFlow.MODE_PINYIN,
            options = LearnOptions(validator = null),
        )
        assertTrue(flow.size() > 0)
        assertTrue(candidates(flow, "喜欢").contains("你"))

        flow.clearLearnedData()

        assertEquals(0, flow.size())
        assertTrue(candidates(flow, "喜欢").isEmpty())
    }

    @Test
    fun `oldest timestamp includes unit contrasts`() {
        val flow = ContrastFlow()
        flow.learn(
            unit = "你",
            previousUnit = "喜欢",
            mode = ContrastFlow.MODE_PINYIN,
            options = LearnOptions(validator = null),
        )

        assertTrue(flow.oldestTimestamp() > 0L)
    }

    @Test
    fun `runtime lexicon can be replaced without clearing learned data`() {
        val flow = ContrastFlow(lexicon = { false })
        val sequence = SequenceContext(validator = null)

        listOf("我", "喜欢", "你").forEach { sequence.commit(flow, it) }
        listOf("我", "喜欢", "你").forEach { sequence.commit(flow, it) }
        assertFalse(candidates(flow, "我").contains("喜欢你"))
        assertTrue(flow.hasLearningData())

        flow.setLexicon { word -> word == "喜欢你" }
        listOf("我", "喜欢", "你").forEach { sequence.commit(flow, it) }

        assertTrue(candidates(flow, "我").contains("喜欢你"))
    }

    @Test
    fun `without lexicon basic unit contrast still works`() {
        val flow = ContrastFlow()
        flow.learn("我", mode = ContrastFlow.MODE_PINYIN)
        flow.learn("喜欢", previousUnit = "我", mode = ContrastFlow.MODE_PINYIN)

        assertTrue(candidates(flow, "我").contains("喜欢"))
    }

    @Test
    fun `json export and import round trip keeps combined contrast`() {
        val flow = ContrastFlow(lexicon = { it == "喜欢你" })
        val sequence = SequenceContext()
        listOf("我", "喜欢", "你").forEach { sequence.commit(flow, it) }
        listOf("我", "喜欢", "你").forEach { sequence.commit(flow, it) }

        val json = flow.exportJson()
        val restored = ContrastFlow(lexicon = { it == "喜欢你" })
        restored.importJson(json)

        assertTrue(candidates(restored, "我").contains("喜欢你"))
        assertTrue(candidates(restored, "喜欢").contains("你"))
    }

    @Test
    fun `save and load use the same json format`(@TempDir tempDir: Path) {
        val flow = ContrastFlow(lexicon = { it == "喜欢你" })
        val sequence = SequenceContext()
        listOf("我", "喜欢", "你").forEach { sequence.commit(flow, it) }
        listOf("我", "喜欢", "你").forEach { sequence.commit(flow, it) }

        val file = tempDir.resolve("unit_contrasts.json")
        flow.saveTo(file)

        val restored = ContrastFlow(lexicon = { it == "喜欢你" })
        restored.loadFrom(file)
        assertEquals(flow.exportJson(), restored.exportJson())
    }

    @Test
    fun `text file lexicon can be reloaded`(@TempDir tempDir: Path) {
        val file = tempDir.resolve("lexicon.txt")
        file.toFile().writeText("喜欢你\n# comment\n\n", Charsets.UTF_8)

        val lexicon = TextFileLexicon(file)
        assertTrue(lexicon.contains("喜欢你"))
        assertFalse(lexicon.contains("小狗狗"))

        file.toFile().writeText("小狗狗\n", Charsets.UTF_8)
        lexicon.reload()
        assertFalse(lexicon.contains("喜欢你"))
        assertTrue(lexicon.contains("小狗狗"))
    }

    @Test
    fun `legacy triples-only json is imported with derived counts`() {
        val flow = ContrastFlow(lexicon = { it == "喜欢你" })
        flow.importJson(
            """
            {
              "unitTriplesByMode": {
                "pinyin": [
                  {"first": "我", "second": "喜欢", "third": "你", "count": 2, "ts": 1}
                ]
              }
            }
            """.trimIndent(),
        )

        val sequence = SequenceContext()
        listOf("我", "喜欢", "你").forEach { sequence.commit(flow, it) }

        assertTrue(candidates(flow, "我").contains("喜欢你"))
        assertTrue(flow.exportJson().contains("\"unitPairCountsByMode\""))
        assertTrue(flow.exportJson().contains("\"unitContextCountsByMode\""))
    }
}
