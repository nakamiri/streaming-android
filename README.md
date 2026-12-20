# Reaream

Android 向けライブ配信アプリ。スマートフォンのカメラ、または RTMP で受けたアクションカムなどの映像を、YouTube、Twitch、カスタムサーバーへリアルタイム配信できます。

## 機能

### 配信
- **対応プロトコル**: RTMP / RTMPS *[^1]*（SRT と RIST は未実装で、配信開始時に断る）
- **YouTube OAuth 連携**: アカウントログインで配信枠の自動作成・管理（ブランドアカウント対応）、アカウント切り替え対応
- **YouTube 配信枠の一覧**: `Settings > YouTube 配信枠` で、ライブ配信中・配信予定・終了済みの枠を確認し、視聴 URL のコピー、公開設定の変更、終了、削除、新規作成ができる
- **ストリームキー方式**: YouTube / Twitch / カスタムサーバー *[^1]*
- **画質プリセット**: 720p / 1080p / 4K *[^1]*、ビットレート・FPS 個別設定可（1080p は実機確認済み）
- **アダプティブ品質**: 接続品質が悪い状態が続くと映像ビットレートを段階的に下げ（下限は設定値の 40%）、回復すると設定値まで戻す。解像度と FPS は変えない
- **自動再接続**: 配信切断時に即時再試行し、その後は回数・間隔を設定して自動再接続。配信画面左上に `Reconnecting (n/x)` を表示
- **VBR エンコード**: H.264 / H.265 (HEVC) *[^1]*
- **配信ウィザード**: 3ステップで簡単セットアップ
- **熱対策トグル**: 配信中にプレビュー描画とエンコード bitrate を抑える省熱モードに切り替え可能。端末が高温になると自動でも切り替わり、さらに熱くなるとカメラの撮影を 30fps までに抑える。端末温度表示と黒画面モードにも対応
- **端末温度表示**: `Settings > Display > Show Device Temperature` から ON/OFF を切り替え可能。配信待機中でも左上に常時表示
- **左上 HUD の常時表示**: 待機中でも解像度と音声メーターを確認可能。配信中は `LIVE` / bitrate / fps / uptime も追加表示

### カメラ
- フロント / リアカメラ切り替え
- ピンチズーム（カメラが対応する倍率の範囲）
- トーチ（ライト）
- 映像安定化: `Auto / Optical / Electronic` 切り替え、対応方式の表示 *[^2]*

### RTMP 入力（外部機器から受信）
アクションカムや配信アプリなど、RTMP で配信できる機器から映像と音声を受信し、スマホのカメラの代わりに映像ソースとして使えます。ウィジェットを重ねたうえで、通常どおり YouTube などへ再配信します。

- `Settings > Camera > Video Source` を `RTMP Receive` に切り替える（受信ポートは既定 1935）
- スマホのテザリング（ホットスポット）を ON にし、配信元の機器をそのネットワークに接続する（同じ Wi-Fi にいれば テザリングでなくても可）
- 画面に表示される `rtmp://<スマホのIP>:1935/live/stream` を配信元の RTMP 配信先に設定する（ストリームキーは任意の値で受け付ける）
- 対応コーデック: H.264 / H.265（Enhanced RTMP）+ AAC。音声は Audio Source が `RTMP` のとき受信音声を使用（Microphone 選択時は自動で切り替え）。RTMP 受信を使う配信は音声をステレオで送り、配信元がステレオなら左右をそのまま、モノラルなら両チャンネルに同じ音を流す
- 映像のデコードと再エンコードはハードウェアのコーデックを優先して選び（使えないときだけソフトウェア）、デコーダから GL 合成、エンコーダまで映像を CPU に通さずに処理する。どちらで動いているかは画面に `HW` / `SW` で表示
- 配信元の切断中は直前のフレーム（未接続時は黒）を出し続け、再接続すると自動で復帰
- 受信ポートに認証はないため、同じネットワーク上の誰でも push できる点に注意
- Pixel 7 と DJI Osmo Action 4 の組み合わせで、1080p の映像と音声を受信できることを確認済み

### DJI カメラの操作
DJI のアクションカメラに Bluetooth で指示を送り、RTMP 入力へ配信させます。DJI Mimo アプリでライブ配信を設定する代わりになります。

- `Settings > DJI カメラ` で付近のカメラを探して選び、カメラがつなぐ Wi-Fi（テザリングなど）、解像度、ビットレート、手ブレ補正（対応機種のみ）を決めて開始・停止する
- Wi-Fi のネットワーク名は、端末がつないでいる Wi-Fi と、前に配信できたネットワークを候補に出す。パスワードは端末内に暗号化して保存し、バックアップには含めない
- ビットレートの既定は「自動」で、解像度から決める（1080p 10 Mbps、720p 6 Mbps、480p 4 Mbps）
- RTMP 入力の受信待ちの画面に「〈機種名〉に配信させる」ボタンが出る。映像が途切れたときは「配信させ直す」で最初からやり直せる
- 動作を確認したのは Osmo Action 4 だけ。Osmo Action 2/3/5 Pro/6、Osmo Pocket 3/4/4 Pro、Osmo 360 にも対応させているが未確認
- プロトコルは [Moblin](https://github.com/eerimoq/moblin)（MIT License）の実装を移植した

### ウィジェットオーバーレイ
配信映像にリアルタイム情報を重ねて表示。`Widgets` ボタンからその場で ON/OFF を切り替えられ、`配置を編集` からドラッグ移動、+/- によるサイズ調整、キャンセル/保存ができます。

- **時計**: 24時間 / 12時間表示
- **位置情報**: 住所 or 緯度経度（GPS）
- **速度**: km/h / mph 切り替え
- **地図**: OpenStreetMap ミニマップ（ズーム・マーカー ON/OFF）。タイルを拡大縮小せずに描くため、地図の文字は常に同じ大きさです。サイズを大きくすると広い範囲が映り、縮尺はズームで変わります

### その他
- Twitch チャット表示 *[^1]*
- 配信中の情報表示（ビットレート、FPS、解像度、経過時間、接続品質）
- **音声レベルメーター**: 左上 HUD に `IN / OUT` を `dBFS` で表示。マイク入力と配信へ送る音量を別々に確認可能
- YouTube 配信 URL のワンタップコピー
- **テストトーン音声入力**: `Settings > Audio > Audio Source` から 1kHz などの固定音を直接配信に載せて、マイクや周囲音の影響を切り分け可能
- **配信中の live 調整**: 配信しながら Video Bitrate / Audio Bitrate / ミュート / Gain / Audio Source を変更可能
- **配信画面の Live モーダル**: 下部バー右端の `Live` ボタンから、配信を止めずに bitrate / Audio Source / Gain を変更可能
- フォアグラウンドサービスによるバックグラウンド配信維持
- `Settings > オープンソースライセンス` で、取り込んだコードのライセンスを表示

[^1]: 実装済み・動作確認予定
[^2]: 設定画面で選択中カメラの対応方式を表示。効き具合は端末依存のため実機確認を継続

## 必要環境

- Android 8.0 (API 26) 以上
- カメラ・マイク搭載端末
- DJI カメラの操作には Bluetooth LE が必要

## ビルド

```bash
# デバッグビルド
./gradlew assembleDebug

# リリースビルド
./gradlew assembleRelease

# インストール
./gradlew installDebug

# テスト
./gradlew testDebugUnitTest
```

### Release keystore と CI Secrets

GitHub の tag release で署名付き APK を作るには、release 用 keystore と Secrets が必要です。

1. keystore を作成:

```bash
keytool -genkeypair -v \
  -keystore release.keystore \
  -alias reaream \
  -keyalg RSA \
  -keysize 2048 \
  -validity 10000
```

2. `release.keystore` を安全な場所にバックアップ
3. keystore を base64 化して GitHub Secrets に登録

macOS:

```bash
base64 -i release.keystore | pbcopy
```

Linux:

```bash
base64 -w 0 release.keystore | xclip -selection clipboard
```

登録する Secrets:

- `KEYSTORE_BASE64`: `release.keystore` の base64 文字列
- `KEYSTORE_PASSWORD`: keystore のパスワード
- `KEY_ALIAS`: 例 `reaream`
- `KEY_PASSWORD`: key のパスワード
- `YOUTUBE_CLIENT_ID`: YouTube OAuth 用
- `YOUTUBE_CLIENT_SECRET`: YouTube OAuth 用

リポジトリ設定場所:

1. GitHub のリポジトリを開く
2. `Settings`
3. `Secrets and variables` → `Actions`
4. `New repository secret` から追加

`release.yml` の挙動:

- `Manual Build` は secrets を任意 branch で使わないよう `main` ブランチ実行のみ許可
- `v*` tag push で実行
- `KEYSTORE_BASE64` などが揃っていれば signed `release` APK を作成
- keystore が無ければ unsigned `release` APK を作成
- tag 名に `-` を含む場合は GitHub Release が prerelease 扱いになる

注意:

- `release.keystore` は絶対にコミットしない
- keystore とパスワードを失うと、同じアプリの更新配布が困難になる

### YouTube OAuth セットアップ（任意）

YouTube アカウント連携を使う場合:

1. [Google Cloud Console](https://console.cloud.google.com/) でプロジェクト作成
2. YouTube Data API v3 を有効化
3. OAuth consent screen を Testing モードで設定
4. Credentials → **Desktop application** タイプの OAuth クライアント ID を作成
5. `local.properties` に追加:

```properties
youtube.client.id=YOUR_CLIENT_ID
youtube.client.secret=YOUR_CLIENT_SECRET
```

## 技術スタック

| カテゴリ | ライブラリ |
|---|---|
| UI | Jetpack Compose + Material 3 |
| カメラ | CameraX 1.4 |
| 配信 | RootEncoder 2.6 (RTMP) |
| 映像処理 | OpenGL ES（カメラ映像・受信映像とウィジェットの合成） |
| DJI カメラ操作 | Bluetooth LE（Moblin の実装を移植） |
| 認証 | Chrome Custom Tabs + PKCE OAuth 2.0 |
| トークン保管 | EncryptedSharedPreferences |
| 設定保存 | DataStore + Kotlinx Serialization |
| 地図 | OpenStreetMap タイルレンダリング |
| HTTP | OkHttp 4 |
| テスト | JUnit / MockK / Robolectric / Espresso |

## ライセンス

[MIT License](LICENSE)

DJI カメラの操作は [Moblin](https://github.com/eerimoq/moblin)（Copyright (c) 2023 Erik Moqvist、MIT License）のコードを移植したもので、その表記をアプリ内の `Settings > オープンソースライセンス` に載せている。
