# `unit_contrasts.json` 格式

该格式与 Xime 当前保存的 `unit_contrasts.json` 一致。导出使用 UTF-8 JSON。

## 顶层字段

```json
{
  "unitContrastsByMode": {
    "pinyin": {
      "我": [
        { "unit": "喜欢", "count": 3, "ts": 1760000000000 }
      ]
    }
  },
  "unitTriplesByMode": {
    "pinyin": [
      { "first": "我", "second": "喜欢", "third": "你", "count": 2, "ts": 1760000000000 }
    ]
  },
  "unitPairCountsByMode": {
    "pinyin": [
      { "first": "喜欢", "second": "你", "count": 2, "ts": 1760000000000 }
    ]
  },
  "unitContextCountsByMode": {
    "pinyin": [
      { "first": "我", "second": "喜欢", "third": "你", "count": 2, "ts": 1760000000000 }
    ]
  }
}
```

- `unitContrastsByMode`：实际用于联想的前缀表。键是上次上屏单元，值是该单元后续出现过的完整单元及统计。
- `unitTriplesByMode`：原始三连观察历史，用于在组合成功后回填“组合词 → 后续单元”。
- `unitPairCountsByMode`：忽略前文的 B+C 全局观察次数。
- `unitContextCountsByMode`：按前文 A 统计的 A+B+C 上下文观察次数。
- `mode`：例如 `pinyin`、`handwriting`；不同模式互不影响。
- `count`：观察次数；`ts`：最后一次学习时间（毫秒时间戳）。

旧版本如果只包含 `unitTriplesByMode`，缺少 `unitPairCountsByMode` 或
`unitContextCountsByMode`，导入时会从三连记录回填缺失计数。

## 不包含的内容

- 词库（`lexicon.txt`）不在此 JSON 中，由宿主独立管理；
- 不存在模型权重、ONNX 文件或预训练模型；
- 不包含任何真实用户数据。学习数据由实际使用产生。
