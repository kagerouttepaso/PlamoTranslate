"""デバッグ版に同じ WAV を流した logcat -v epoch を比較する。原文と訳文は表示しない。"""

import argparse
from pathlib import Path
import re
import statistics
import sys

LINE = re.compile(r"^\s*(\d+)\.(\d{3})\s+\d+\s+\d+\s+[ID] PlamoTranslate: (.*)$")
START = re.compile(r"会話: 音声ファイルの入力開始 (\w+)")
READY = re.compile(r"会話: 音声認識を読み込みました: (\w+) (\d+)ms")
CARD = re.compile(r"会話: 翻訳 (.*) 認識\d+ms")
TRANSCRIBE = re.compile(r"認識 文（transcribe）音声.*?処理(\d+)ms")
STOP = re.compile(r"計算資源 横取り LANGUAGE#\d+ → PARTIAL#")


def read(path):
    events = []
    for line in path.read_text(encoding="utf-8-sig").splitlines():
        match = LINE.fullmatch(line)
        if match:
            seconds, ms, message = match.groups()
            events.append((int(seconds) * 1000 + int(ms), message))
    starts = [(i, match[1]) for i, (_, msg) in enumerate(events) if (match := START.fullmatch(msg))]
    if len(starts) != 1:
        raise ValueError("1回分の WAV 再生ログが必要です。入力開始の行を確認してください")
    i, model = starts[0]
    ready = [m for _, msg in events[:i] if (m := READY.fullmatch(msg))]
    if len(ready) != 1 or ready[0][1] != model:
        raise ValueError("認識器の準備時間を特定できません")
    start = events[i][0]
    events = events[i + 1:]
    if not any(msg.startswith("会話: 音声ファイルの認識が終わりました") for _, msg in events):
        raise ValueError("WAV の終端が記録されていません")
    partial = [t - start for t, msg in events if msg.startswith("会話: 途中訳 ")]
    cards = [(t - start, m[1]) for t, msg in events if (m := CARD.match(msg))]
    if not cards:
        raise ValueError("確定訳がありません。デバッグ版の詳しい記録を確認してください")
    durations = [int(m[1]) for _, msg in events if (m := TRANSCRIBE.search(msg))]
    stops = sum(bool(STOP.match(msg)) for _, msg in events)
    row = [path.name, model, ready[0][2], partial[0] if partial else "-", len(partial), stops,
           statistics.median(durations) if durations else "-", len(cards), cards[-1][0]]
    return row, [text for _, text in cards]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("logs", type=Path, nargs="+", help="同じ録音のログ。各モデルの先頭が比較元")
    parser.add_argument("--expect", type=int, required=True, help="期待する確定訳の件数")
    args = parser.parse_args()
    if args.expect < 1:
        parser.error("確定訳の件数は1件以上を指定してください")
    print("ファイル\tモデル\t準備ms\t最初の途中訳ms\t途中訳数\t識別による途中認識中断\t文の認識中央値ms\t確定数\t最後の確定ms\t確定原文と訳文")
    baselines = {}
    changed = False
    for path in args.logs:
        try:
            row, cards = read(path)
        except ValueError as error:
            parser.error(f"{path.name} {error}")
        model = row[1]
        if len(cards) != args.expect:
            result = f"件数不一致（期待{args.expect}）"
            changed = True
        elif model not in baselines:
            baselines[model] = cards
            result = "比較元"
        else:
            diff = [str(i) for i, (a, b) in enumerate(zip(baselines[model], cards, strict=True), 1) if a != b]
            result = "差あり " + ",".join(diff) if diff else "一致"
            changed |= bool(diff)
        print(*row, result, sep="\t")
    return int(changed)


if __name__ == "__main__":
    sys.exit(main())
