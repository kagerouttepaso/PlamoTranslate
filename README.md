# Mockingword（Android）

端末の中だけで動くAndroidの翻訳アプリです（旧名「PLaMo翻訳」）。翻訳にはPreferred NetworksのPLaMo 3 Translate（GGUF、Q4_K_M）を使い、llama.cppで端末上で推論します。訳す文字・画像・声を端末の外へ送ることはありません。通信するのは、モデルのダウンロード、GitHub版で更新を確認・取得するとき、文字の認識に使うGoogleのML Kitが利用の指標（画像や文字は含まない）をGoogleへ送るときだけです（[プライバシーポリシー](PRIVACY.md)）。

| 機能 | 内容 |
| --- | --- |
| 会話翻訳 | 開始するとマイクを入れたままにし、日本語・韓国語・英語・中国語などの発話を認識して、話している最中から途中訳を、話し終わると確定訳を出す。表示は対面（上半分が相手向け）と1画面を選べ、会話ログを共有・保存できる |
| カメラ翻訳 | 看板・メニュー・ラベルにカメラを向けると、読めた文字の上に訳を重ねる。文章（段落にまとめる）と表・メニュー（1行ずつ）を切り替えられ、タップで一時停止して読める |
| 画面翻訳 | フローティングボタンを押すと（または画面が止まったら自動で）画面を撮って文字を認識し、訳文を元の位置に重ねる。中国語・韓国語・英語の原文を自動で判定し、縦書きの漫画は縦書きの日本語で訳す。フローティングボタンの長押しで「場面」（漫画・チャット・ゲーム）を選ぶと、文字のまとめ方・訳の枠の広げ方・訳の消え方がまとめて変わる。一度訳した文は端末にキャッシュし、次から即座に出す |
| テキスト翻訳 | 入力欄に入れた文を訳す。PLaMoが扱う53言語に対応し、原文を音声でも入れられる |
| 読み上げ | 会話翻訳のカードの訳文をタップ、テキスト翻訳の🔊で訳文を読む。端末内のSupertonic 3（設定から約220MBをダウンロード）か、Androidの読み上げエンジンを選べる |

翻訳モデルは0.8B（既定、約570MB）と2B（約1.8GB）を切り替えられます。翻訳はSnapdragonの端末ではGPU（OpenCL）、それ以外の端末ではCPUで動きます。

個人の趣味で作っている非公式のアプリです。Preferred Networksとは関係ありません。PLaMo™はPreferred Networksの商標です。動作を確かめた端末は限られており、無保証です。

## インストールと更新

Google Play版は準備中です。Play版はGoogle Playで更新します。GitHub版をお使いの方は、設定とモデルを残すため、移行案内が出るまでアンインストールしないでください。

### GitHub版

1. [Releases](https://github.com/kagerouttepaso/PlamoTranslate/releases) から `PlamoTranslate-<版>.apk` を端末にダウンロードする。
2. ファイルを開き、「提供元不明のアプリのインストール」を、開いたアプリに許可する。
3. アプリを開き、「モデルの準備」で翻訳モデルの利用条件を確認して「同意してダウンロード」を押す。初期設定は PLaMo 0.8B、Cohere Transcribe 2 Nano、端末の読み上げです。合計約1.2GBのため、Wi-Fiでの取得をおすすめします。
4. 画面翻訳は「他のアプリの上に重ねて表示」と画面共有、会話翻訳はマイク、カメラ翻訳はカメラの許可を、使うときに求められる。

GitHub版では新しい版が出たら、設定の画面の「このアプリについて」で「更新を確認」→「ダウンロードして更新」を押すと、Releasesから取って上書きできます（設定とモデルは残ります）。初回だけ「提供元不明のアプリのインストール」の許可を求められます。

動く端末の条件：Android 13以上、64bit（arm64）。メモリは6GB以上を目安にしてください。翻訳が遅い端末では、設定の「性能」でスレッド数などを変え、「速さを測る」で比べられます。

## ライセンス

- このリポジトリのソースコード：[MIT License](LICENSE)
- 翻訳モデル PLaMo 3 Translate：[PLaMo Community License](https://plamo.preferredai.jp/info/plamo-community-license-ja)。モデルはアプリに同梱せず、使う人の端末が公式の配布元（Hugging Face）からダウンロードします。[契約全文](app/src/main/assets/licenses/plamo-ja.txt)はアプリ内でも読めます。商業目的での利用には、利用者または組織による事前登録と収入・売上の条件の確認、または別途契約が必要です。Built with PLaMo
- 使っているライブラリとモデル（llama.cpp、sherpa-onnx、SenseVoice、Silero VAD、Supertonic 3（OpenRAIL-M）、ML Kit、PP-OCRなど）のライセンスは、アプリの設定の画面の「このアプリについて」と [docs/設計/アーキテクチャ.md](docs/設計/アーキテクチャ.md)「採用している技術」にあります。

## ビルド

Windows・JDK 21・Android SDK（API 36）・NDK 29で作っています。手順は [docs/手順/開発環境.md](docs/手順/開発環境.md)。

```powershell
git clone --recurse-submodules https://github.com/kagerouttepaso/PlamoTranslate.git
cd PlamoTranslate
.\tools\get-sherpa-onnx.ps1
$env:PYTHONUTF8="1"
.\gradlew.bat :app:assembleGithubDebug
```

## 文書

設計と開発の文書は `docs/` にあります。文書の置き場と読む順番は [docs/README.md](docs/README.md) にあります。AIのコーディング支援（Claude Codeなど）で開発を続けられるよう、作業規則と、それを支える検査やフックを [CLAUDE.md](CLAUDE.md) に書いています。
