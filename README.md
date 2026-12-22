# Ayong Contrast Flow

**N-gram 啊勇对照流**的独立 Kotlin/JVM 实现。

这是一个**运行时在线学习的本地统计联想引擎**，不是预训练模型，也不需要下载模型文件：

- 启动时没有任何联想数据，随着上屏逐步学习；
- 学习“上次上屏单元 → 本次上屏单元”的前后关系；
- 支持按上下文或全局计数，把多个单元自动组合成一个新单元；
- 自动组合时通过词库校验组合词是否成立；
- 词库可以随时替换，替换词库不会清空已经学到的对照数据；
- 数据可保存为与 Xime `unit_contrasts.json` 兼容的 JSON。

本项目不包含真实用户学习数据、Rime 主词典、ONNX 模型或 Android 界面。

## 快速验证

```bash
./gradlew test
```

要求 JDK 17 或更高；构建使用 Gradle。仓库包含 Gradle Wrapper，可以直接用 `./gradlew`。

发布到本机 Maven 仓库：

```bash
./gradlew publishToMavenLocal
```

坐标：

```text
io.github.hy25888:ayong-contrast-flow:0.1.0
```

## 最小用法

```kotlin
import io.github.hy25888.ayong.contrast.ContrastFlow
import io.github.hy25888.ayong.contrast.LearnOptions
import io.github.hy25888.ayong.contrast.TextFileLexicon
import java.nio.file.Path

val flow = ContrastFlow()

// 词库只用于自动组合词校验；也可以直接传 lambda 或自定义 WordValidator。
flow.setLexicon(TextFileLexicon(Path.of("lexicon.txt")))

// 模拟输入：我 → 喜欢 → 你
flow.learn("我")
flow.learn("喜欢", previousUnit = "我")
flow.learn("你", previousUnit = "喜欢", beforePreviousUnit = "我")

// 第二次出现同一序列；默认阈值是 2，此时会尝试生成“喜欢你”。
flow.learn("我")
flow.learn("喜欢", previousUnit = "我")
flow.learn("你", previousUnit = "喜欢", beforePreviousUnit = "我")

flow.predict("我")            // 后续单元列表
flow.predict("我", topK = 5, sortByFrequency = true)
```

每次上屏后调用 `learn`。`previousUnit` 是上一次上屏单元，`beforePreviousUnit`
是上上次上屏单元，用于记录三连观察历史。若省略 `previousUnit`，引擎会使用该模式下
自己保存的上一次单元；正常接入输入法时建议由宿主显式传入，避免输入框切换时产生歧义。

## 词库自定义与切换

词库接口是：

```kotlin
fun interface WordValidator {
    fun contains(word: String): Boolean
}
```

内置的 `TextFileLexicon` 每行一个词，空行和 `#` 开头的行会被忽略：

```kotlin
val first = TextFileLexicon(Path.of("lexicon-a.txt"))
flow.setLexicon(first)

// 运行时切换，不需要重启，也不需要清空已学对照。
val second = TextFileLexicon(Path.of("lexicon-b.txt"))
flow.setLexicon(second)

// 词库文件内容更新后可在原实例上重新加载。
second.reload()

// 不提供词库时只禁用自动组合，基础的“上次单元 → 本次单元”联想仍然可用。
flow.setLexicon(null)
```

注意：词库只参与“多个单元自动组合”的校验。它不会为空的对照流凭空生成预测，
也不是输入法本身的候选词库。要得到初始联想，需要让用户先正常上屏，或自行导入
一份由真实使用序列生成的对照数据。

## 组合规则

- 默认按**上下文**计数：完整三连 A、B、C 达到阈值后，建立“A → B+C”。
- 可同时开启**全局**计数：忽略前文，只统计 B+C 的出现次数。
- 阈值范围 1～5，默认 2。阈值越大，越谨慎。
- 组合成功后冷却一步，只建立外层的后续对照，不立即继续套娃组合。
- 标点、空白和换行会打断组合路径。
- 退格导致上次单元改变时，调用：

```kotlin
flow.replace(previousUnit = "你", oldUnit = "好的呀", newUnit = "好吗")
```

## 数据保存

```kotlin
flow.saveTo(Path.of("unit_contrasts.json"))

val restored = ContrastFlow()
restored.setLexicon(flow.lexicon)
restored.loadFrom(Path.of("unit_contrasts.json"))
```

也支持 `exportJson()` / `importJson(json)`。导入逻辑兼容 Xime 的
`unit_contrasts.json`，包括缺少全局/上下文计数字段的旧格式；旧格式会从三连数据
回填缺失计数。词库不与学习数据一起序列化，需由宿主自行保存和恢复。

## 接入约定

宿主（输入法或任意应用）需要负责：

1. 在每次上屏后调用 `learn`，传入本次单元和最近的上屏单元；
2. 退格修改上次单元时调用 `replace`；
3. 键盘隐藏、输入框切换或跨会话时调用 `clearTurnState`，避免上下文串线；
4. 查询时用 `predict`；
5. 提供自己的 `WordValidator`，或传 null 关闭自动组合。

引擎不读取屏幕、不读取 Rime 词典、不访问网络。所有学习数据都在调用方进程中。

## 数据与限制

- 每个模式最多保留 2000 个前缀、每个前缀最多 20 个后续单元；
- 三连、全局计数和上下文计数每个模式各有 2000 条上限；
- 模式是普通字符串命名空间，内置 `pinyin`、`handwriting` 两个常量；
- 对照数据是本地统计表，不需要 GPU，也不是神经网络模型。

## 许可证与来源

- 许可证：GNU GPL v3，见 [LICENSE](LICENSE)。
- 本实现抽取并改写了 Xime 项目的“N-gram 啊勇对照流”逻辑，来源说明见 [NOTICE](NOTICE)。
- 本仓库不包含用户数据、词库或预训练模型。

## English summary

Ayong Contrast Flow is a small Kotlin/JVM library implementing Xime's local online
"unit-to-unit" contrast learning. It ships **no pre-trained weights**. Hosts call
`learn` after each committed phrase, `predict` for follow-ups, and may switch a
`WordValidator` (lexicon) at runtime for automatic multi-unit phrase combination.
The JSON format is compatible with Xime's `unit_contrasts.json`.
