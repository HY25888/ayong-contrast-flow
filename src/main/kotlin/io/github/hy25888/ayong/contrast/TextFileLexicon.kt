package io.github.hy25888.ayong.contrast

/*
 * Derived from Xime's "N-gram 啊勇对照流" implementation.
 * Original project: https://github.com/ximeiorg/Xime
 * License: GNU GPL v3 (see LICENSE and NOTICE).
 */

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * 每行一个词条的词库。
 *
 * 空行和以 # 开头的行会被忽略。实例可以在运行时替换：
 * `flow.setLexicon(TextFileLexicon(newPath))`。
 *
 * 词库只参与“自动组合词”的校验，不会改变已经学到的上屏单元对照。
 */
class TextFileLexicon @JvmOverloads constructor(
    private val path: Path,
    autoLoad: Boolean = true,
) : WordValidator {

    @Volatile
    private var words: Set<String> = emptySet()

    init {
        if (autoLoad && Files.exists(path)) {
            reload()
        }
    }

    /** 从当前路径重新加载词库；可随时调用，同时不会清空学习数据。 */
    fun reload(): TextFileLexicon {
        val loaded = LinkedHashSet<String>()
        Files.newBufferedReader(path, StandardCharsets.UTF_8).useLines { lines ->
            lines.forEach { raw ->
                val word = raw.trim()
                if (word.isNotEmpty() && !word.startsWith("#")) {
                    loaded.add(word)
                }
            }
        }
        words = loaded
        return this
    }

    override fun contains(word: String): Boolean = word in words
}
