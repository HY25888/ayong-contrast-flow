package io.github.hy25888.ayong.contrast

/*
 * Derived from Xime's "N-gram 啊勇对照流" implementation.
 * Original project: https://github.com/ximeiorg/Xime
 * License: GNU GPL v3 (see LICENSE and NOTICE).
 */

import com.google.gson.GsonBuilder
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.withLock

/**
 * “N-gram 啊勇对照流”的独立 Kotlin/JVM 实现。
 *
 * 这是一个在线学习的本地统计模型，不包含、也不需要预训练权重：
 * - 每次上屏调用 [learn] 记录“上次单元 → 本次单元”；
 * - [predict] 返回上次单元之后出现过的候选；
 * - 多个单元自动组合时，通过 [WordValidator] 判断组合词是否在词库中；
 * - 词库可以在运行时替换，且不会清空已经学过的对照数据。
 *
 * 线程安全：公开方法内部使用读写锁保护学习数据。
 */
class ContrastFlow @JvmOverloads constructor(
    lexicon: WordValidator? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    @Volatile
    private var currentLexicon: WordValidator? = lexicon

    /**
     * 当前词库校验器。可随时通过 [setLexicon] 切换。
     *
     * 传 null 时仅停止自动组合校验，基础的“上次单元 → 本次单元”联想不受影响。
     */
    val lexicon: WordValidator?
        get() = currentLexicon

    private val lock = ReentrantReadWriteLock()

    private data class FollowupStat(
        var count: Int,
        var lastUpdated: Long,
    )

    private data class UnitPair(
        val first: String,
        val second: String,
    )

    private data class UnitTriple(
        val first: String,
        val second: String,
        val third: String,
    )

    private data class ActiveUnitState(
        var prevActive: String = "",
        var pending: String? = null,
        var cooldown: Boolean = false,
        var initialized: Boolean = false,
    )

    private data class FollowupEntry(
        var unit: String = "",
        var count: Int = 0,
        var ts: Long = 0,
    )

    private data class TripleEntry(
        var first: String = "",
        var second: String = "",
        var third: String = "",
        var count: Int = 0,
        var ts: Long = 0,
    )

    private data class PairEntry(
        var first: String = "",
        var second: String = "",
        var count: Int = 0,
        var ts: Long = 0,
    )

    private data class Snapshot(
        var unitContrastsByMode: Map<String, Map<String, List<FollowupEntry>>>? = null,
        var unitTriplesByMode: Map<String, List<TripleEntry>>? = null,
        var unitPairCountsByMode: Map<String, List<PairEntry>>? = null,
        var unitContextCountsByMode: Map<String, List<TripleEntry>>? = null,
    )

    private val gson = GsonBuilder().disableHtmlEscaping().create()

    private val unitContrastsByMode =
        mutableMapOf<String, MutableMap<String, MutableMap<String, FollowupStat>>>()
    private val lastUnitByMode = mutableMapOf<String, String>()
    private val unitTriplesByMode = mutableMapOf<String, MutableMap<UnitTriple, FollowupStat>>()
    private val unitPairCountsByMode = mutableMapOf<String, MutableMap<UnitPair, FollowupStat>>()
    private val unitContextCountsByMode = mutableMapOf<String, MutableMap<UnitTriple, FollowupStat>>()
    private val activeUnitStates = mutableMapOf<String, ActiveUnitState>()

    private fun activeStateKey(mode: String, scope: String): String = "$mode|$scope"

    /** 切换词库；只影响后续组合校验，不清空学习数据。 */
    fun setLexicon(validator: WordValidator?) {
        currentLexicon = validator
    }

    /**
     * 学习一次上屏单元。
     *
     * @param unit 本次上屏的完整单元，例如“喜欢你”“小狗狗”。
     * @param previousUnit 上次上屏单元；不传时使用本实例在该模式下的内部状态。
     * @param beforePreviousUnit 上上次上屏单元，用于记录三连观察；不传则不会记录三连。
     * @param mode 输入模式命名空间，默认使用拼音；手写等其他模式也使用同一个 [learn] 方法隔离。
     * @param options 组合开关、阈值与单次词库覆盖。
     */
    @JvmOverloads
    fun learn(
        unit: String,
        previousUnit: String? = null,
        beforePreviousUnit: String? = null,
        mode: String = MODE_PINYIN,
        options: LearnOptions = LearnOptions(),
    ) {
        if (unit.isBlank()) return

        val contextEnabled = options.combineContextEnabled || !options.combineGlobalEnabled
        val globalEnabled = options.combineGlobalEnabled
        val threshold = options.combineThreshold.coerceIn(
            MIN_COMBINE_THRESHOLD,
            MAX_COMBINE_THRESHOLD,
        )

        lock.writeLock().withLock {
            val rawLast = previousUnit ?: lastUnitByMode[mode].orEmpty()
            val rawBeforeLast = beforePreviousUnit

            normalizeActiveUnitStateLocked(mode, SCOPE_CONTEXT, rawLast, rawBeforeLast)
            normalizeActiveUnitStateLocked(mode, SCOPE_GLOBAL, rawLast, rawBeforeLast)

            val validationWords = mutableMapOf<String, String>()
            if (contextEnabled) {
                combinationValidationWordLocked(
                    mode,
                    SCOPE_CONTEXT,
                    unit,
                    rawLast,
                    threshold,
                )?.let { validationWords[SCOPE_CONTEXT] = it }
            }
            if (globalEnabled) {
                combinationValidationWordLocked(
                    mode,
                    SCOPE_GLOBAL,
                    unit,
                    rawLast,
                    threshold,
                )?.let { validationWords[SCOPE_GLOBAL] = it }
            }

            val validator = options.validator ?: lexicon
            val allowedWords = validationWords.values.distinct().associateWith { word ->
                try {
                    validator?.contains(word) == true
                } catch (_: Exception) {
                    false
                }
            }

            val now = clock()
            applyRawHistoryLocked(mode, unit, rawLast, rawBeforeLast, now)

            val addedFollowups = mutableSetOf<String>()
            val forwardedCombined = mutableSetOf<String>()
            applyScopePathLocked(
                mode = mode,
                scope = SCOPE_CONTEXT,
                unit = unit,
                rawLast = rawLast,
                rawBeforeLast = rawBeforeLast,
                combineThreshold = threshold,
                combineEnabled = contextEnabled,
                prevalidatedWord = validationWords[SCOPE_CONTEXT],
                prevalidatedAllowed = validationWords[SCOPE_CONTEXT]?.let { allowedWords[it] },
                now = now,
                addedFollowups = addedFollowups,
                forwardedCombined = forwardedCombined,
            )
            applyScopePathLocked(
                mode = mode,
                scope = SCOPE_GLOBAL,
                unit = unit,
                rawLast = rawLast,
                rawBeforeLast = rawBeforeLast,
                combineThreshold = threshold,
                combineEnabled = globalEnabled,
                prevalidatedWord = validationWords[SCOPE_GLOBAL],
                prevalidatedAllowed = validationWords[SCOPE_GLOBAL]?.let { allowedWords[it] },
                now = now,
                addedFollowups = addedFollowups,
                forwardedCombined = forwardedCombined,
            )

            lastUnitByMode[mode] = unit
            trimUnitContrastPrefixesIfNeededLocked()
        }
    }

    /**
     * 查询某上屏单元的后续候选。
     *
     * @param previousUnit 上次上屏单元。
     * @param topK 最多返回多少条。
     * @param sortByFrequency false 按最近使用排序，true 按出现次数排序。
     */
    @JvmOverloads
    fun predict(
        previousUnit: String,
        mode: String = MODE_PINYIN,
        topK: Int = 10,
        sortByFrequency: Boolean = false,
    ): List<Prediction> {
        if (topK <= 0) return emptyList()
        return lock.readLock().withLock {
            val followups = unitContrastsByMode[mode]?.get(previousUnit) ?: return@withLock emptyList()
            followups.entries
                .map { Triple(it.key, it.value.count, it.value.lastUpdated) }
                .sortedWith(
                    compareByDescending<Triple<String, Int, Long>> { t ->
                        if (sortByFrequency) t.second.toLong() else t.third
                    }.thenByDescending { it.second },
                )
                .take(topK)
                .mapIndexed { index, (word, _, _) ->
                    Prediction(word, 1000f - index)
                }
        }
    }

    /**
     * 退格把上次上屏单元改短后，撤销旧对照并重建新对照。
     *
     * 例：已有“你 → 好的呀”，退格把“好的呀”改为“好”，再上屏“吗”时，
     * 调用 replace("你", "好的呀", "好吗") 后，接下来可联想“好吗 → 啊”。
     */
    @JvmOverloads
    fun replace(
        previousUnit: String,
        oldUnit: String,
        newUnit: String,
        mode: String = MODE_PINYIN,
    ) {
        if (newUnit.isBlank()) return
        lock.writeLock().withLock {
            activeUnitStates.remove(activeStateKey(mode, SCOPE_CONTEXT))
            activeUnitStates.remove(activeStateKey(mode, SCOPE_GLOBAL))
            val now = clock()
            if (previousUnit.isNotEmpty() && oldUnit.isNotEmpty()) {
                val contrasts = unitContrastsByMode.getOrPut(mode) { mutableMapOf() }
                val oldFollowups = contrasts[previousUnit]
                val oldStat = oldFollowups?.get(oldUnit)
                if (oldStat != null) {
                    oldStat.count -= 1
                    if (oldStat.count <= 0) {
                        oldFollowups.remove(oldUnit)
                        if (oldFollowups.isEmpty()) contrasts.remove(previousUnit)
                    }
                }

                val newFollowups = contrasts.getOrPut(previousUnit) { mutableMapOf() }
                val newStat = newFollowups.getOrPut(newUnit) { FollowupStat(0, now) }
                newStat.count += 1
                newStat.lastUpdated = now
                trimFollowupsLocked(newFollowups)
                lastUnitByMode[mode] = newUnit
            } else {
                lastUnitByMode[mode] = newUnit
            }
            trimUnitContrastPrefixesIfNeededLocked()
        }
    }

    /**
     * 清空“上一次上屏单元”和运行时组合状态。
     *
     * 三连/全局/上下文统计不会被清空；不传 [mode] 时清空全部模式。
     */
    fun clearTurnState(mode: String? = null) {
        lock.writeLock().withLock {
            if (mode == null) {
                lastUnitByMode.clear()
                activeUnitStates.clear()
            } else {
                lastUnitByMode.remove(mode)
                val keys = activeUnitStates.keys.filter { it.startsWith("$mode|") }
                keys.forEach { activeUnitStates.remove(it) }
            }
        }
    }

    /** 清空全部学习数据、上屏状态与运行时组合状态；词库和配置不受影响。 */
    fun clearLearnedData() {
        lock.writeLock().withLock {
            unitContrastsByMode.clear()
            lastUnitByMode.clear()
            unitTriplesByMode.clear()
            unitPairCountsByMode.clear()
            unitContextCountsByMode.clear()
            activeUnitStates.clear()
        }
    }

    /**
     * 删除时间戳不早于 [timestamp] 的学习记录。
     *
     * 与当前 Xime 行为一致：会清理对照、三连、全局计数和上下文计数，
     * 并让运行时组合状态失效。
     */
    fun removeLearnedSince(timestamp: Long): Int = lock.writeLock().withLock {
        var removed = 0
        val contrastsModeIter = unitContrastsByMode.entries.iterator()
        while (contrastsModeIter.hasNext()) {
            val contrasts = contrastsModeIter.next().value
            val prefixIter = contrasts.entries.iterator()
            while (prefixIter.hasNext()) {
                val followups = prefixIter.next().value
                val followupIter = followups.entries.iterator()
                while (followupIter.hasNext()) {
                    if (followupIter.next().value.lastUpdated >= timestamp) {
                        followupIter.remove()
                        removed++
                    }
                }
                if (followups.isEmpty()) prefixIter.remove()
            }
            if (contrasts.isEmpty()) contrastsModeIter.remove()
        }

        val tripleModeIter = unitTriplesByMode.entries.iterator()
        while (tripleModeIter.hasNext()) {
            val triples = tripleModeIter.next().value
            val iter = triples.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().value.lastUpdated >= timestamp) {
                    iter.remove()
                    removed++
                }
            }
            if (triples.isEmpty()) tripleModeIter.remove()
        }

        val pairModeIter = unitPairCountsByMode.entries.iterator()
        while (pairModeIter.hasNext()) {
            val pairs = pairModeIter.next().value
            val iter = pairs.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().value.lastUpdated >= timestamp) {
                    iter.remove()
                    removed++
                }
            }
            if (pairs.isEmpty()) pairModeIter.remove()
        }

        val contextModeIter = unitContextCountsByMode.entries.iterator()
        while (contextModeIter.hasNext()) {
            val contexts = contextModeIter.next().value
            val iter = contexts.entries.iterator()
            while (iter.hasNext()) {
                if (iter.next().value.lastUpdated >= timestamp) {
                    iter.remove()
                    removed++
                }
            }
            if (contexts.isEmpty()) contextModeIter.remove()
        }

        activeUnitStates.clear()
        removed
    }

    /** 当前学习到的“上次单元 → 后续单元”对照条数。 */
    fun size(): Int = lock.readLock().withLock {
        unitContrastsByMode.values.sumOf { modeMap -> modeMap.values.sumOf { it.size } }
    }

    /** 是否存在任意对照流学习数据（含组合计数）。 */
    fun hasLearningData(): Boolean = lock.readLock().withLock {
        unitContrastsByMode.isNotEmpty() ||
            unitTriplesByMode.isNotEmpty() ||
            unitPairCountsByMode.isNotEmpty() ||
            unitContextCountsByMode.isNotEmpty()
    }

    /** 学习数据中最旧的时间戳；没有数据返回 0。 */
    fun oldestTimestamp(): Long = lock.readLock().withLock {
        var oldest = Long.MAX_VALUE
        fun consider(ts: Long) {
            if (ts > 0 && ts < oldest) oldest = ts
        }
        for (modeMap in unitContrastsByMode.values) {
            for (followups in modeMap.values) {
                for (stat in followups.values) consider(stat.lastUpdated)
            }
        }
        for (triples in unitTriplesByMode.values) {
            for (stat in triples.values) consider(stat.lastUpdated)
        }
        for (pairs in unitPairCountsByMode.values) {
            for (stat in pairs.values) consider(stat.lastUpdated)
        }
        for (contexts in unitContextCountsByMode.values) {
            for (stat in contexts.values) consider(stat.lastUpdated)
        }
        if (oldest == Long.MAX_VALUE) 0L else oldest
    }

    /**
     * 导出为与 Xime `unit_contrasts.json` 兼容的 JSON。
     *
     * 空库导出后仍是合法 JSON；不包含任何用户词库或预训练模型。
     */
    fun exportJson(): String = lock.writeLock().withLock {
        trimUnitContrastPrefixesIfNeededLocked()
        val contrasts = unitContrastsByMode.mapValues { (_, modeMap) ->
            modeMap.mapValues { (_, followups) ->
                followups.map { (unit, stat) ->
                    FollowupEntry(unit, stat.count, stat.lastUpdated)
                }
            }
        }
        val triples = unitTriplesByMode.mapValues { (_, modeMap) ->
            modeMap.map { (key, stat) ->
                TripleEntry(key.first, key.second, key.third, stat.count, stat.lastUpdated)
            }
        }
        val pairs = unitPairCountsByMode.mapValues { (_, modeMap) ->
            modeMap.map { (key, stat) ->
                PairEntry(key.first, key.second, stat.count, stat.lastUpdated)
            }
        }
        val contexts = unitContextCountsByMode.mapValues { (_, modeMap) ->
            modeMap.map { (key, stat) ->
                TripleEntry(key.first, key.second, key.third, stat.count, stat.lastUpdated)
            }
        }
        gson.toJson(
            Snapshot(
                unitContrastsByMode = contrasts,
                unitTriplesByMode = triples,
                unitPairCountsByMode = pairs,
                unitContextCountsByMode = contexts,
            ),
        )
    }

    /**
     * 导入 Xime `unit_contrasts.json` 或 [exportJson] 产生的 JSON。
     *
     * 兼容旧版本只含三连、缺少 pair/context 字段的文件；
     * 缺少的计数会按 Xime 的规则从三连回填。
     *
     * 解析失败会抛出异常，当前内存数据保持不变。
     */
    fun importJson(json: String) {
        val snapshot = gson.fromJson(json, Snapshot::class.java)
            ?: throw IllegalArgumentException("Empty contrast-flow JSON")

        val newContrasts = mutableMapOf<String, MutableMap<String, MutableMap<String, FollowupStat>>>()
        snapshot.unitContrastsByMode?.forEach { (mode, modeMap) ->
            val parsedMode = mutableMapOf<String, MutableMap<String, FollowupStat>>()
            modeMap.forEach { (prefix, entries) ->
                val followups = mutableMapOf<String, FollowupStat>()
                entries.forEach { entry ->
                    if (entry.unit.isNotEmpty() && entry.count > 0) {
                        followups[entry.unit] = FollowupStat(entry.count, entry.ts)
                    }
                }
                if (followups.isNotEmpty()) parsedMode[prefix] = followups
            }
            if (parsedMode.isNotEmpty()) newContrasts[mode] = parsedMode
        }

        val newTriples = mutableMapOf<String, MutableMap<UnitTriple, FollowupStat>>()
        snapshot.unitTriplesByMode?.forEach { (mode, entries) ->
            val parsed = mutableMapOf<UnitTriple, FollowupStat>()
            entries.forEach { entry ->
                if (entry.first.isNotEmpty() && entry.second.isNotEmpty() &&
                    entry.third.isNotEmpty() && entry.count > 0
                ) {
                    parsed[UnitTriple(entry.first, entry.second, entry.third)] =
                        FollowupStat(entry.count, entry.ts)
                }
            }
            if (parsed.isNotEmpty()) newTriples[mode] = parsed
        }

        val pairFieldPresent = snapshot.unitPairCountsByMode != null
        val contextFieldPresent = snapshot.unitContextCountsByMode != null

        val newPairs = mutableMapOf<String, MutableMap<UnitPair, FollowupStat>>()
        snapshot.unitPairCountsByMode?.forEach { (mode, entries) ->
            val parsed = mutableMapOf<UnitPair, FollowupStat>()
            entries.forEach { entry ->
                if (entry.first.isNotEmpty() && entry.second.isNotEmpty() && entry.count > 0) {
                    parsed[UnitPair(entry.first, entry.second)] = FollowupStat(entry.count, entry.ts)
                }
            }
            if (parsed.isNotEmpty()) newPairs[mode] = parsed
        }

        val newContexts = mutableMapOf<String, MutableMap<UnitTriple, FollowupStat>>()
        snapshot.unitContextCountsByMode?.forEach { (mode, entries) ->
            val parsed = mutableMapOf<UnitTriple, FollowupStat>()
            entries.forEach { entry ->
                if (entry.second.isNotEmpty() && entry.third.isNotEmpty() && entry.count > 0) {
                    parsed[UnitTriple(entry.first, entry.second, entry.third)] =
                        FollowupStat(entry.count, entry.ts)
                }
            }
            if (parsed.isNotEmpty()) newContexts[mode] = parsed
        }

        // 兼容旧文件：只有三连数组时，按当前实现回填上下文与全局计数。
        if (!pairFieldPresent || !contextFieldPresent) {
            for ((mode, triples) in newTriples) {
                if (!contextFieldPresent) {
                    val contexts = newContexts.getOrPut(mode) { mutableMapOf() }
                    for ((triple, stat) in triples) {
                        if (triple.first.isEmpty()) continue
                        contexts[triple] = FollowupStat(stat.count, stat.lastUpdated)
                    }
                    if (contexts.isEmpty()) newContexts.remove(mode)
                }
                if (!pairFieldPresent) {
                    val pairs = newPairs.getOrPut(mode) { mutableMapOf() }
                    for ((triple, stat) in triples) {
                        val key = UnitPair(triple.second, triple.third)
                        val existing = pairs[key]
                        if (existing == null) {
                            pairs[key] = FollowupStat(stat.count, stat.lastUpdated)
                        } else {
                            existing.count += stat.count
                            if (stat.lastUpdated > existing.lastUpdated) {
                                existing.lastUpdated = stat.lastUpdated
                            }
                        }
                    }
                    if (pairs.isEmpty()) newPairs.remove(mode)
                }
            }
        }

        lock.writeLock().withLock {
            unitContrastsByMode.clear()
            unitContrastsByMode.putAll(newContrasts)
            unitTriplesByMode.clear()
            unitTriplesByMode.putAll(newTriples)
            unitPairCountsByMode.clear()
            unitPairCountsByMode.putAll(newPairs)
            unitContextCountsByMode.clear()
            unitContextCountsByMode.putAll(newContexts)
            lastUnitByMode.clear()
            activeUnitStates.clear()
            trimUnitContrastsToLimitsLocked()
        }
    }

    /** 原子写入 JSON 文件。 */
    fun saveTo(path: Path) {
        val json = exportJson()
        val absolute = path.toAbsolutePath()
        val parent = absolute.parent ?: throw IllegalArgumentException("Invalid path: $path")
        Files.createDirectories(parent)
        val temp = parent.resolve("${absolute.fileName}.tmp")
        try {
            Files.writeString(
                temp,
                json,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE,
            )
            try {
                Files.move(
                    temp,
                    absolute,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /** 从 JSON 文件加载学习数据。 */
    fun loadFrom(path: Path) {
        importJson(Files.readString(path, StandardCharsets.UTF_8))
    }

    // region 学习与组合

    private fun normalizeActiveUnitStateLocked(
        mode: String,
        scope: String,
        rawLast: String,
        rawBeforeLast: String?,
    ): ActiveUnitState {
        val stateKey = activeStateKey(mode, scope)
        if (rawLast.isBlank() || !isCombinableUnit(rawLast)) {
            val state = ActiveUnitState(initialized = true)
            activeUnitStates[stateKey] = state
            return state
        }
        val existing = activeUnitStates[stateKey]
        if (existing != null && existing.initialized) {
            val consistent = if (existing.cooldown) {
                existing.pending == null
            } else {
                existing.pending == rawLast
            }
            if (consistent) return existing
        }
        val state = ActiveUnitState(
            prevActive = if (!rawBeforeLast.isNullOrEmpty() && isCombinableUnit(rawBeforeLast)) {
                rawBeforeLast
            } else {
                ""
            },
            pending = rawLast,
            cooldown = false,
            initialized = true,
        )
        activeUnitStates[stateKey] = state
        return state
    }

    private fun combinationValidationWordLocked(
        mode: String,
        scope: String,
        unit: String,
        rawLast: String,
        combineThreshold: Int,
    ): String? {
        val state = activeUnitStates[activeStateKey(mode, scope)] ?: return null
        if (!state.initialized || state.cooldown) return null
        val pending = state.pending ?: return null
        if (pending != rawLast) return null
        if (pending == unit) return null
        if (!isCombinableUnit(pending) || !isCombinableUnit(unit)) return null

        if (scope != SCOPE_GLOBAL && state.prevActive.isEmpty()) return null

        val combined = pending + unit
        if (state.prevActive == combined) return null

        val selectedCount = if (scope == SCOPE_GLOBAL) {
            val current = unitPairCountsByMode[mode]?.get(UnitPair(pending, unit))?.count ?: 0
            current + 1
        } else {
            val current = unitContextCountsByMode[mode]?.get(
                UnitTriple(state.prevActive, pending, unit),
            )?.count ?: 0
            current + 1
        }
        if (selectedCount < combineThreshold) return null

        val followups = unitContrastsByMode[mode]?.get(state.prevActive)
        if (followups?.containsKey(combined) == true) return null
        return combined
    }

    private fun applyRawHistoryLocked(
        mode: String,
        unit: String,
        rawLast: String,
        rawBeforeLast: String?,
        now: Long,
    ) {
        val rawPairRecorded = rawLast.isNotEmpty() && rawLast != unit
        if (rawPairRecorded) {
            addUnitFollowupLocked(mode, rawLast, unit, now)
        }

        val rawPairCombinable =
            rawPairRecorded && isCombinableUnit(rawLast) && isCombinableUnit(unit)
        if (rawPairCombinable) {
            incrementUnitCount(
                unitPairCountsByMode.getOrPut(mode) { mutableMapOf() },
                UnitPair(rawLast, unit),
                now,
                MAX_UNIT_PAIR_COUNTS_PER_MODE,
            )
        }
        if (!rawBeforeLast.isNullOrEmpty() && rawLast.isNotEmpty()) {
            recordRawUnitTriple(mode, rawBeforeLast, rawLast, unit, now)
        }
    }

    private fun addScopeFollowupOnce(
        mode: String,
        prefix: String,
        followup: String,
        now: Long,
        addedFollowups: MutableSet<String>,
    ) {
        if (prefix.isEmpty() || followup.isEmpty()) return
        if (!addedFollowups.add("$prefix\u0000$followup")) return
        addUnitFollowupLocked(mode, prefix, followup, now)
    }

    private fun applyScopePathLocked(
        mode: String,
        scope: String,
        unit: String,
        rawLast: String,
        rawBeforeLast: String?,
        combineThreshold: Int,
        combineEnabled: Boolean,
        prevalidatedWord: String?,
        prevalidatedAllowed: Boolean?,
        now: Long,
        addedFollowups: MutableSet<String>,
        forwardedCombined: MutableSet<String>,
    ) {
        val state = normalizeActiveUnitStateLocked(mode, scope, rawLast, rawBeforeLast)
        val stateKey = activeStateKey(mode, scope)

        if (!isCombinableUnit(unit)) {
            activeUnitStates[stateKey] = ActiveUnitState(initialized = true)
            return
        }

        if (state.cooldown) {
            if (state.prevActive.isNotEmpty() && isCombinableUnit(state.prevActive)) {
                addScopeFollowupOnce(mode, state.prevActive, unit, now, addedFollowups)
            }
            state.cooldown = false
            state.pending = unit
            return
        }

        val pending = state.pending
        if (pending == null) {
            state.prevActive = ""
            state.pending = unit
            state.cooldown = false
            return
        }

        if (pending != rawLast) {
            state.prevActive = ""
            state.pending = unit
            state.cooldown = false
            return
        }

        val candidateValid =
            pending != unit && isCombinableUnit(pending) && isCombinableUnit(unit)
        if (!candidateValid) {
            state.prevActive = pending
            state.pending = unit
            state.cooldown = false
            return
        }

        val prevActive = state.prevActive
        val contextKey = UnitTriple(prevActive, pending, unit)
        if (scope == SCOPE_CONTEXT && prevActive.isNotEmpty()) {
            incrementUnitCount(
                unitContextCountsByMode.getOrPut(mode) { mutableMapOf() },
                contextKey,
                now,
                MAX_UNIT_CONTEXT_COUNTS_PER_MODE,
            )
        }

        val thresholdMet = when {
            !combineEnabled -> false
            scope == SCOPE_GLOBAL -> {
                val count = unitPairCountsByMode[mode]?.get(UnitPair(pending, unit))?.count ?: 0
                count >= combineThreshold
            }
            prevActive.isEmpty() -> false
            else -> {
                val count = unitContextCountsByMode[mode]?.get(contextKey)?.count ?: 0
                count >= combineThreshold
            }
        }

        if (thresholdMet) {
            val combined = pending + unit
            val existing = unitContrastsByMode[mode]?.get(prevActive)?.containsKey(combined) == true
            val allowed = prevActive != combined &&
                (existing || (prevalidatedWord == combined && prevalidatedAllowed == true))
            if (allowed) {
                if (prevActive.isNotEmpty()) {
                    addScopeFollowupOnce(mode, prevActive, combined, now, addedFollowups)
                }
                if (forwardedCombined.add(combined)) {
                    addForwardUnitFollowupsFromRawHistory(mode, pending, unit, combined, now)
                }
                state.prevActive = combined
                state.pending = null
                state.cooldown = true
                return
            }
        }

        state.prevActive = pending
        state.pending = unit
        state.cooldown = false
    }

    private fun recordRawUnitTriple(
        mode: String,
        first: String,
        second: String,
        third: String,
        now: Long,
    ) {
        if (first.isEmpty() || second.isEmpty() || third.isEmpty()) return
        if (second == third) return
        if (!isCombinableUnit(first) || !isCombinableUnit(second) || !isCombinableUnit(third)) {
            return
        }
        incrementUnitCount(
            unitTriplesByMode.getOrPut(mode) { mutableMapOf() },
            UnitTriple(first, second, third),
            now,
            MAX_UNIT_TRIPLES_PER_MODE,
        )
    }

    private fun <K> incrementUnitCount(
        map: MutableMap<K, FollowupStat>,
        key: K,
        now: Long,
        maxEntries: Int,
    ) {
        val stat = map.getOrPut(key) { FollowupStat(0, now) }
        stat.count += 1
        stat.lastUpdated = now
        if (map.size > maxEntries) {
            val removeCount = maxOf(map.size - maxEntries, UNIT_TRIPLE_TRIM_BATCH)
            map.entries.asSequence()
                .filter { it.key != key }
                .sortedBy { it.value.lastUpdated }
                .take(removeCount)
                .forEach { map.remove(it.key) }
        }
    }

    private fun addUnitFollowupLocked(
        mode: String,
        prefix: String,
        followup: String,
        now: Long,
    ) {
        if (prefix.isEmpty() || followup.isEmpty()) return
        val contrasts = unitContrastsByMode.getOrPut(mode) { mutableMapOf() }
        val followups = contrasts.getOrPut(prefix) { mutableMapOf() }
        val stat = followups.getOrPut(followup) { FollowupStat(0, now) }
        stat.count += 1
        stat.lastUpdated = now
        trimFollowupsLocked(followups)
    }

    private fun trimFollowupsLocked(followups: MutableMap<String, FollowupStat>) {
        if (followups.size <= MAX_FOLLOWUPS_PER_PREFIX) return
        val kept = followups.entries
            .sortedByDescending { it.value.lastUpdated }
            .take(MAX_FOLLOWUPS_PER_PREFIX)
        followups.clear()
        kept.forEach { (key, value) -> followups[key] = value }
    }

    private fun addForwardUnitFollowupsFromRawHistory(
        mode: String,
        second: String,
        third: String,
        combined: String,
        now: Long,
    ) {
        val triples = unitTriplesByMode[mode] ?: return
        val nextTriple = triples.entries
            .asSequence()
            .filter { it.key.first == second && it.key.second == third }
            .maxByOrNull { it.value.lastUpdated }
            ?: return
        val nextUnit = nextTriple.key.third
        if (nextUnit.isEmpty() || nextUnit == combined) return

        val contrasts = unitContrastsByMode.getOrPut(mode) { mutableMapOf() }
        val combinedFollowups = contrasts.getOrPut(combined) { mutableMapOf() }
        if (combinedFollowups.containsKey(nextUnit)) return
        combinedFollowups[nextUnit] = FollowupStat(nextTriple.value.count, now)
        trimFollowupsLocked(combinedFollowups)
    }

    private fun isCombinableUnit(unit: String): Boolean {
        if (unit.isBlank()) return false
        return unit.none { it.isWhitespace() || it in UNIT_COMBINE_BLOCKED }
    }

    // endregion

    // region 容量限制与持久化

    private fun trimUnitContrastPrefixesIfNeededLocked() {
        for (modeMap in unitContrastsByMode.values) {
            if (modeMap.size <= MAX_UNIT_CONTRAST_PREFIXES_PER_MODE) continue
            val kept = modeMap.entries
                .sortedByDescending { (_, followups) ->
                    followups.values.maxOfOrNull { it.lastUpdated } ?: 0L
                }
                .take(MAX_UNIT_CONTRAST_PREFIXES_PER_MODE)
            modeMap.clear()
            kept.forEach { (prefix, followups) -> modeMap[prefix] = followups }
        }
    }

    private fun trimUnitContrastsToLimitsLocked(): Int {
        var removed = 0
        val modeIter = unitContrastsByMode.entries.iterator()
        while (modeIter.hasNext()) {
            val modeMap = modeIter.next().value
            val emptyPrefixes = modeMap.entries.filter { it.value.isEmpty() }.map { it.key }
            emptyPrefixes.forEach { modeMap.remove(it) }
            removed += emptyPrefixes.size
            for (followups in modeMap.values) {
                if (followups.size > MAX_FOLLOWUPS_PER_PREFIX) {
                    val kept = followups.entries
                        .sortedByDescending { it.value.lastUpdated }
                        .take(MAX_FOLLOWUPS_PER_PREFIX)
                    removed += followups.size - kept.size
                    followups.clear()
                    kept.forEach { (key, value) -> followups[key] = value }
                }
            }
            if (modeMap.size > MAX_UNIT_CONTRAST_PREFIXES_PER_MODE) {
                val kept = modeMap.entries
                    .sortedByDescending { (_, followups) ->
                        followups.values.maxOfOrNull { it.lastUpdated } ?: 0L
                    }
                    .take(MAX_UNIT_CONTRAST_PREFIXES_PER_MODE)
                removed += modeMap.size - kept.size
                modeMap.clear()
                kept.forEach { (prefix, followups) -> modeMap[prefix] = followups }
            }
            if (modeMap.isEmpty()) modeIter.remove()
        }

        val tripleModeIter = unitTriplesByMode.entries.iterator()
        while (tripleModeIter.hasNext()) {
            val triples = tripleModeIter.next().value
            if (triples.size > MAX_UNIT_TRIPLES_PER_MODE) {
                val kept = triples.entries
                    .sortedByDescending { it.value.lastUpdated }
                    .take(MAX_UNIT_TRIPLES_PER_MODE)
                removed += triples.size - kept.size
                triples.clear()
                kept.forEach { (key, value) -> triples[key] = value }
            }
            if (triples.isEmpty()) tripleModeIter.remove()
        }
        removed += trimUnitCountMapsToMax(unitPairCountsByMode, MAX_UNIT_PAIR_COUNTS_PER_MODE)
        removed += trimUnitCountMapsToMax(unitContextCountsByMode, MAX_UNIT_CONTEXT_COUNTS_PER_MODE)
        return removed
    }

    private fun <K> trimUnitCountMapsToMax(
        maps: MutableMap<String, MutableMap<K, FollowupStat>>,
        maxEntries: Int,
    ): Int {
        var removed = 0
        val modeIter = maps.entries.iterator()
        while (modeIter.hasNext()) {
            val map = modeIter.next().value
            if (map.size > maxEntries) {
                val kept = map.entries
                    .sortedByDescending { it.value.lastUpdated }
                    .take(maxEntries)
                removed += map.size - kept.size
                map.clear()
                kept.forEach { (key, value) -> map[key] = value }
            }
            if (map.isEmpty()) modeIter.remove()
        }
        return removed
    }

    // endregion

    companion object {
        const val MODE_PINYIN = "pinyin"
        const val MODE_HANDWRITING = "handwriting"

        const val SCOPE_CONTEXT = "context"
        const val SCOPE_GLOBAL = "global"

        const val DEFAULT_COMBINE_THRESHOLD = 2
        const val MIN_COMBINE_THRESHOLD = 1
        const val MAX_COMBINE_THRESHOLD = 5

        private const val MAX_FOLLOWUPS_PER_PREFIX = 20
        private const val MAX_UNIT_CONTRAST_PREFIXES_PER_MODE = 2000
        private const val MAX_UNIT_TRIPLES_PER_MODE = 2000
        private const val MAX_UNIT_PAIR_COUNTS_PER_MODE = 2000
        private const val MAX_UNIT_CONTEXT_COUNTS_PER_MODE = 2000
        private const val UNIT_TRIPLE_TRIM_BATCH = 200

        private val SENTENCE_PUNCTUATION = setOf(
            '，', '。', '！', '？', '、', '；', '：',
            '"', '“', '”', '\'', '‘', '’', ' ', '\n', '\t', '!',
        )

        private val UNIT_COMBINE_BLOCKED = SENTENCE_PUNCTUATION + setOf(
            ',', '.', '?', ';', ':', '(', ')', '[', ']', '{', '}', '/', '\\', '|',
            '~', '`', '…', '—', '–', '-', '_',
        )
    }
}
