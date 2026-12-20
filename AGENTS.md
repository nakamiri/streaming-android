# Agents Guide

## Android エミュレータでのテスト実行

### コマンド実行時の注意事項

- **コマンド置換 `$(...)` を使わない** — 権限承認ダイアログが出るため
  - NG: `adb logcat --pid=$(adb shell pidof com.reaream.app)`
  - OK: `adb logcat -d -s "StreamingEngine:*"`（タグフィルタで代替）
- **出力リダイレクト `>` を使わない** — 同上
  - NG: `adb logcat > /tmp/log.txt`
  - OK: `adb logcat -d -s "TAG:*" | head -20`
- パイプ `|` と `&&` は使用可

### Git / PR フロー

- **main への直接 push は禁止** — リポジトリルールにより PR 必須
- 作業は必ずフィーチャーブランチ（`feature/xxx`）で行い、`gh pr create` で PR を作成する
- PR タイトルは英語、PR 本文は日本語で書く
- PR 本文の形式は直近の `#21` 以前の PR に合わせ、`## Summary` と `## Test plan` を使う
- PR 本文や実行手順には `/Users/...` のようなローカル環境依存の絶対パスを書かない。リポジトリルート基準の相対パスか一般的なコマンドにする
- 実機での確認で見た手元の環境の値（端末やテザリングの IP アドレス、カメラの Bluetooth アドレス、Wi-Fi のネットワーク名、adb の接続先）を、コード・テストデータ・コミットメッセージ・PR 本文に入れない。テストには `192.168.1.20` や `10.0.0.1` のような例示用の値を使う
- PR 本文の `Test plan` には `asdf` やローカルの `JAVA_HOME` など、他の人に不要なローカル環境依存の前置きは書かず、`./gradlew ...` など共有可能なコマンドを優先する
- `git worktree` や Claude Code / OpenCode などの別 worktree で作業する場合、元 repo の `local.properties` は自動で来ないことがある。YouTube OAuth を使うビルドや確認の前に、元 repo からその worktree へ `local.properties` をコピーしておく

```bash
git checkout -b feature/my-change
git push -u origin feature/my-change
gh pr create --title "..." --body "..."
```

### ビルド・インストール

```bash
# ビルドのみ
./gradlew assembleDebug

# ビルド + インストール
./gradlew assembleDebug installDebug

# ビルド結果確認（末尾数行で十分）
./gradlew assembleDebug 2>&1 | tail -5

# ユニットテスト
./gradlew testDebugUnitTest

# Instrumented テスト（エミュレータ必要）
./gradlew connectedDebugAndroidTest
```

### アプリ操作

```bash
# ログクリア
adb logcat -c

# アプリ再起動
adb shell am force-stop com.reaream.app && adb shell am start -n com.reaream.app/.MainActivity

# データクリア + 権限付与 + 起動（設定リセット時）
adb shell pm clear com.reaream.app && \
adb shell pm grant com.reaream.app android.permission.CAMERA && \
adb shell pm grant com.reaream.app android.permission.RECORD_AUDIO && \
adb shell pm grant com.reaream.app android.permission.ACCESS_FINE_LOCATION && \
adb shell pm grant com.reaream.app android.permission.ACCESS_COARSE_LOCATION && \
adb shell am start -n com.reaream.app/.MainActivity

# タップ操作（縦画面、Pixel 7 1080x2400 基準）
# ※ Widgets ボタン追加でボタン位置がずれるため、uiautomator で確認推奨
# Play/Stop ボタン:  bounds [391,2121][538,2268]
adb shell input tap 465 2195
# Settings ボタン:   bounds [719,2100][845,2226]
adb shell input tap 782 2163
# Widgets ボタン:    bounds [871,2100][997,2226]
adb shell input tap 934 2163
# Flip ボタン:       bounds [568,2100][694,2226]
adb shell input tap 631 2163
# Mute ボタン:       bounds [83,2100][209,2226]
adb shell input tap 146 2163
# Torch ボタン:      bounds [235,2100][361,2226]
adb shell input tap 298 2163

# ボタン位置を正確に調べる方法
adb shell uiautomator dump /sdcard/ui.xml && adb pull /sdcard/ui.xml /tmp/ui.xml
grep -o 'content-desc="Settings[^"]*"[^>]*bounds="[^"]*"' /tmp/ui.xml

# スクリーンショット取得
adb shell screencap -p /sdcard/screen.png && adb pull /sdcard/screen.png /tmp/screen.png
```

### ウィジェット操作

```bash
# Widgets ボタンからウィジェットを有効化する手順
# 1. 画面下の Widgets ボタンをタップ
# 2. クイックパネル内の各トグルを切り替える
# 3. 配置変更が必要なら「配置を編集」をタップ
# ※ クイックパネルは配信中でも開ける
# ※ トグルはその場で配信プレビュー/配信映像へ反映される

# ウィジェット一覧:
#   時計 — 現在時刻（24h/12h形式選択可）
#   位置情報 — 住所または緯度経度
#   速度 — 移動速度（km/h or mph）
#   地図 — OpenStreetMap ミニマップ（ズーム 10-18、マーカー ON/OFF）

# 編集モード（Widgets ボタン → 配置を編集）:
#   各ウィジェットをドラッグで移動可能。+/- とズームのボタンは、最後にタップかドラッグしたウィジェットにだけ出る（何もない場所をタップすると消える）
#   位置は縦画面用と横画面用で別々に保存される（編集中の向きの位置だけが変わる。サイズは共通）
#   +/- ボタンでサイズ変更（テキスト: 8-60, 地図: 60-400dp）
#   ボタンは選んだウィジェットの下・上・左・右のうち、プレビューの枠内に収まり、ほかのウィジェットに重ならない側に出る。地図は🔍ズーム操作ボタンが +/- の上に並ぶ
#   RTMP 受信でウィジェットを縮小表示していても、ボタンの大きさは変わらない
#   「Reset」で全ウィジェットのサイズと、編集中の向きの位置を初期値に戻す
#   「Cancel」で今回の編集内容を破棄
#   「Done」で編集内容を保存

# 横画面のコントロールバー
# 2列レイアウト: 左列にズームセレクター、右列にコントロールボタン（スクロール可能）
# 横画面でボタンが見切れる場合は右列をスクロールして操作

# エミュレータの位置情報を設定
adb emu geo fix 139.6917 35.6895   # 東京
adb emu geo fix 135.5023 34.6937   # 大阪

# GPS移動テスト（速度・地図追従の確認）
# 3-4秒間隔で位置を段階的に変更すると速度が表示される
adb emu geo fix 139.7670 35.6814   # 東京駅付近
# (4秒待つ)
adb emu geo fix 139.7640 35.6790   # 南西へ移動
# (4秒待つ)
adb emu geo fix 139.7610 35.6760   # さらに南西へ
# ※ GPS+FUSEDの二重更新をスキップするため1秒以内の重複は無視される
# ※ 5秒間移動がないと速度は自動で 0 km/h にリセットされる

# 位置情報の権限付与
adb shell pm grant com.reaream.app android.permission.ACCESS_FINE_LOCATION
adb shell pm grant com.reaream.app android.permission.ACCESS_COARSE_LOCATION

# 位置情報の権限取り消し（警告バナーのテスト用）
# FINE だけ取り消すと「おおよそ」扱いになり、速度ウィジェットがオンのときだけ別のバナーが出る
adb shell pm revoke com.reaream.app android.permission.ACCESS_FINE_LOCATION
adb shell pm revoke com.reaream.app android.permission.ACCESS_COARSE_LOCATION
```

### YouTube OAuth 配信

YouTube アカウント連携で配信する機能。Chrome Custom Tabs + PKCE OAuth フロー。

- **認証方式**: Desktop タイプ OAuth クライアントID + client_secret + PKCE
- **ブランドアカウント**: ブラウザ上の Google OAuth ページでアカウント切替可能
- **ストリームキー方式**: ブランドアカウントで OAuth が使えない場合の代替

#### セットアップ

1. Google Cloud Console でプロジェクト作成、YouTube Data API v3 有効化
2. OAuth consent screen を Testing モードで設定、テストユーザー追加
3. Credentials → Create OAuth client ID → **Desktop application** タイプ
4. `local.properties` に追加:
   ```
   youtube.client.id=YOUR_CLIENT_ID
   youtube.client.secret=YOUR_CLIENT_SECRET
   ```
5. CI 用: GitHub Secrets に `YOUTUBE_CLIENT_ID`, `YOUTUBE_CLIENT_SECRET` を設定

#### 配信フロー (OAuth)

1. ウィザード → YouTube → アカウント連携 → Chrome Custom Tab で Google ログイン
2. 認証後チャンネル情報取得 → 画質選択 → 配信枠設定（新規/既存）
3. 配信開始ボタン → 配信枠選択ダイアログ表示（LIVE中/配信予定の既存枠 + 新規作成）
4. 既存枠選択 → 紐づくストリームの ingestion 情報を取得 → 配信再開
5. 新規作成 → API で broadcast + stream 作成・バインド → RTMP URL/キー自動取得 → 配信
6. 左上の情報表示にリンクアイコン表示（タップで共有用 YouTube URL コピー）
7. 配信停止 → broadcast を complete に遷移

#### 配信復帰（途切れた場合）

配信が途切れた場合（回線が切れた、アプリが終了した等）。アプリをバックグラウンドに回しただけでは途切れない（配信中はカメラも動き続ける）:
1. アプリに戻る → 配信ボタンを押す
2. ダイアログに「LIVE」ステータスの配信枠が表示される
3. その枠を選択 → 既存ストリームの RTMP URL/キーを再取得して配信再開

#### カメラ解像度・映像パイプライン
- CameraX の `ResolutionSelector` で配信解像度以上の最も近い 16:9 解像度を自動選択（`FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER`）
- 映像は CameraX の `Preview` → `GlStreamPipeline`（OpenGL ES）→ エンコーダの入力 Surface の順に流れる。カメラ解像度が設定解像度と異なる場合は、`GlStreamPipeline` が設定解像度のエンコーダ Surface へ拡大縮小して描画する
- `setTargetRotation` で端末の向きに合わせた回転を適用（横画面では rotation=0）
- エンコーダは `COLOR_FormatSurface` で初期化し、`createInputSurface()` で得た Surface を `GlStreamPipeline.attachEncoderSurfaceSync()` に渡す（`StreamingEngine.setupVideoEncoderForSurface()`）
- CameraX にバインドするのは `Preview` だけ。`Preview` の出力先は `GlStreamPipeline.prepareCameraSurface()` の Surface で、画面のプレビューと配信映像は同じカメラ映像から描画される
- ウィジェットオーバーレイは `screenDensity` を使って Compose UI と配信映像上の描画サイズを一致させる
- 実際のエンコード解像度は配信中の左上情報表示に表示される
- エミュレータのカメラは 16:9 で最大 1280x720。実機では設定解像度（720p/1080p/4K）に応じた解像度が選択される

#### アカウント切り替え

Streams 一覧から OAuth ストリームを編集 (Edit アイコン) すると、アカウントセクションが表示される。
- YouTube アカウントはアプリ全体で 1 つ。チャンネル名はログイン中のアカウント（`YouTubeAuthManager.account`）から表示し、未ログインなら「アカウント未連携」と出る
- 「切り替え」ボタン → `launchAuthFlow()` → Chrome Custom Tab でアカウントを選んで再認証。認証が成功するまで今のアカウントは連携したまま（ブラウザでキャンセルしても未連携にならない）。切り替えはアカウント連携したすべてのストリームに効く。アカウント連携したストリームを配信しているあいだは切り替えできない（配信枠の終了に、開始したアカウントが要る）
- 「YouTube 接続方法」でストリームキー方式に切り替えられる（連携に戻すにはウィザードで作り直す）

#### 配信枠の一覧（Settings > YouTube 配信枠）

ログイン中のアカウントの配信枠を「ライブ配信中」「配信予定」「終了済み」に分けて出す。終了済みは 20 件ずつで、「さらに読み込む」で続きを取る。画面を開いたときと右上のボタンで読み直す。時間の経過では読み直さない（API の割り当てを使うため）。
- 各行の︙メニュー: 視聴 URL のコピー、公開設定の変更、配信を終了（ライブ配信中の枠だけ）、削除
- 右上の「+」で配信枠を作る。タイトル・説明・公開設定・開始予定（今すぐか日時指定）・配信遅延・自動スタート/ストップ・DVR・埋め込み・子ども向けを選ぶ。画質と、遅延・自動スタート/ストップの初期値は、選択中の YouTube ストリーム（無ければ最初の YouTube ストリーム）の設定を使う。4K では超低遅延を選べない。子ども向けは作成後に変えられない。作るときにストリームも作って紐づけるので、そのまま Go Live の選択ダイアログから配信できる。紐づけに失敗したら、作ったストリームは消す
- 終了・削除・「公開」への変更は確認ダイアログで枠のタイトルを出す。削除は元に戻せず、アーカイブ動画も消えることがある
- アプリが配信している枠と、Go Live から配信開始までのあいだは、終了と削除を押せない。「一時停止」で止めた枠は終了・削除できる。終了・削除するとアプリはその枠を忘れ、削除した枠を保存しているストリームからはその指定を外す
- 公開設定の変更は `liveBroadcasts.update`（`part=status`）で `privacyStatus` だけを送る。API の説明では、送らなかった項目は保たれる（終了済みの枠で変更できることは確認済み）

#### アダプティブ品質

`StreamEditScreen` の「アダプティブ品質」スイッチで有効化。
`StreamingEngine` が 1 秒ごとに接続品質を判定し、POOR が 3 秒続くと映像ビットレートを 0.75 倍に下げる（下限は設定ビットレートの 40%）。解像度は変えない。
接続品質は、RTMP では送信キュー（RootEncoder がネットワークへ書き出す前にフレームを溜める）の埋まり具合で決める。キューの 20% 以上が埋まっているか、満杯でフレームを捨てたら POOR、5% 以上なら FAIR、それ未満なら GOOD。送信キューの無い接続では、実際に送れたビットレートをエンコーダに指示中のビットレートと比べる。
GOOD が 10 秒続くと 1.5 倍に上げ、設定ビットレートに達したら元に戻る。`StreamState.adaptiveBitrateKbps` で下げた後のビットレートを公開（UI に `▼ 3750kbps` のように表示。下げていない間は 0 で非表示）。

#### 関連ファイル

- `YouTubeAuthManager.kt` — OAuth 認証、PKCE、トークン管理
- `YouTubeApiClient.kt` — YouTube Live Streaming API クライアント
- `OAuthRedirectActivity.kt` — ブラウザリダイレクト受信
- `StreamWizardScreen.kt` — ウィザード UI（認証/配信枠設定ステップ）
- `YouTubeBroadcastsScreen.kt` / `BroadcastList.kt` — 配信枠の一覧画面と、その一覧・操作の状態
- `StreamEditScreen.kt` — ストリーム編集（YouTube アカウント切り替え、アダプティブ品質スイッチ）
- `StreamConfig.kt` — `AuthType.YOUTUBE_OAUTH` / `YouTubePrivacy` enum
- `StreamingEngine.kt` — アダプティブ品質制御、`applyRequestedVideoBitrate()`、`resolveRequestedVideoBitrateKbps()`

### 未確認機能

#### 動作確認予定
- [ ] RTMPS 配信（Twitch 等）
- [ ] SRT 配信（未実装。配信開始時に「SRT 配信はまだ実装されていません。」で拒否される）
- [ ] RIST 配信（未実装。配信開始時に「RIST 配信はまだ実装されていません。」で拒否される）
- [ ] ストリームキー方式での配信
- [ ] H.265 (HEVC) エンコード
- [ ] 4K 解像度での配信
- [ ] Twitch チャット表示
- [ ] DJI カメラの操作で Osmo Action 4 以外の機種（Osmo Action 2/3/5 Pro/6、Osmo Pocket 3/4/4 Pro、Osmo 360）。Moblin の実装どおりに移植しただけで、手元に実機が無い

#### 実機テスト予定
- [x] トーチ（ライト）（Pixel 7 で確認済み）
- [x] 映像安定化（Pixel 7 で確認済み: Settings > Camera で Auto / Optical / Electronic を選択可能。選択中カメラの対応方式を表示）
- [x] 1080p 解像度での配信（Pixel 7 で確認済み: I420→NV12 変換 + ストライドパディング + 解像度スケーリング）

### ログ確認

```bash
# タグフィルタでログ確認（コマンド置換不要）
adb logcat -d -s "StreamingEngine:*" "RtmpConnection:*" "RtmpSender:*"

# grep でフィルタ
adb logcat -d -s "StreamingEngine:*" | grep -E "Error|Video" | head -20

# エラーのみ
adb logcat -d -s "RtmpConnection:*" "RtmpSender:*" | grep -E "Broken|Error|failed" | head -10

# Go Live を押しても配信が始まらないとき（タップが届いたか、どこで止まったか）
# 「Go Live tapped」が無ければタップがアプリに届いていない（接続中はボタンが無効で、押しても届かない）
# あれば続く行に止まった理由が出る。YouTube の API エラーは YouTubeApi タグに出る
adb logcat -d -s "MainViewModel:*" "StreamingEngine:*" "YouTubeApi:*" | grep -vE ":[[:space:]]+at " | tail -40

# 位置情報プロバイダーのログ
adb logcat -d -s "LocationProvider:*"

# クラッシュログ
adb logcat -d | grep "AndroidRuntime" | grep -E "FATAL|Exception" | head -5
```

### ffmpeg での受信確認

```bash
# ホストで RTMP を待ち受け（エミュレータからは 10.0.2.2 で到達）
ffmpeg -listen 1 -i rtmp://0.0.0.0:1935/stream/test -c copy -f null -

# アプリ側の設定例
# URL: rtmp://10.0.2.2:1935/stream
# Stream Key: test
# Stream Edit > 自動再接続: ON
# Stream Edit > Reconnect Attempts / Reconnect Interval (sec): 任意

# 自動再接続の確認:
# 1. 上の ffmpeg を起動した状態で配信開始
# 2. ffmpeg を Ctrl+C で止めて切断を発生させる
# 3. 数秒後に同じ ffmpeg コマンドを再実行
# 4. adb logcat -d -s "StreamingEngine:*" "RtmpConnection:*" で再接続ログを確認
# 5. 画面左上に `Reconnecting (n/x)` が表示されることを確認
```

### RTMP 受信（RTMP Receive）の確認

カメラの代わりに、端末内の RTMP サーバーで受けた映像を配信映像にする機能。

```bash
# 1. Settings > Camera > Video Source を RTMP Receive にする
#    Audio Source が Microphone のときは自動で RTMP に切り替わる
# 2. 画面中央のパネルに表示される受信 URL を確認する
#    既定のポートは 1935（Settings > Camera > RTMP Receive Port で変更可）
#    ポートは入力を確定したとき（キーボードの完了、欄から離れたとき、画面を閉じたとき）に保存し、受信サーバーをそのポートで開き直す
#    app 名とストリームキーは何でも受け付ける
# 3. 端末と同じネットワークのホストから送信する
ffmpeg -re -f lavfi -i testsrc2=size=1280x720:rate=30 -f lavfi -i sine=frequency=440 -c:v libx264 -g 60 -c:a aac -f flv rtmp://<端末のIP>:1935/live/stream

# 受信・デコードのログ
adb logcat -d -s "RtmpIngest:*" "RtmpIngestDecoder:*"

# 受信した音声が途切れたとき
# 受信した音声が 1 秒より長く届かないと、配信には無音を入れる（「Source audio stalled」）
# 遅れて届いた音声が実時間より 0.1 秒以上先に進むと、少しずつ間引いて追いつく（「Source audio ... ahead」）
adb logcat -d -s "AudioCapture:*"
```

#### DJI カメラの操作（Settings > DJI カメラ）

DJI のアクションカメラに Bluetooth で指示を送り、この端末の受信 URL へ RTMP 配信させる。DJI Mimo アプリでのライブ配信設定の代わりになる。プロトコルは Moblin（MIT）からの移植で、`com.reaream.app.dji` にある。ライセンス表記は Settings > オープンソースライセンス。

- 使えるのは Video Source が RTMP Receive のときだけ
- 「カメラを探す」で付近の DJI カメラを一覧し、タップで選ぶ。初回は「付近のデバイス」の権限を求める（Android 11 以前は位置情報の権限）
- カメラがつなぐ Wi-Fi のネットワーク名とパスワードは、ユーザーが自分で入れる。テザリングで受けるならテザリングのもの。パスワードは配信を開始したときに、ネットワーク名ごとに EncryptedSharedPreferences（`dji_camera`）に入れ、バックアップから外している
- ネットワーク名の候補には、端末がいまつないでいる Wi-Fi（位置情報の権限が要る）と、カメラが配信できたネットワーク（新しい順に 5 件）を出す。端末自身のテザリングの名前はアプリから読めないので、一度配信できると候補に出る
- 「カメラの配信を開始」の流れ: 検索 → 接続 → ペアリング確認 → 配信の準備 → Wi-Fi 設定 → 手ブレ補正の設定（対応機種のみ）→ 配信開始。初回はカメラの画面でペアリングを許可する
- 送り先は受信 URL から選ぶ（既定は前回使った URL、無ければ一覧の先頭。テザリング中はテザリング側が先頭）
- カメラを選んであれば、トップ画面の受信待ちパネル（映像が届いていないときに出る）に「〈機種名〉に配信させる」ボタンが出る。保存済みの設定で配信を指示する。Bluetooth 上は配信中なのに映像が 10 秒以上届いていないときは「配信させ直す」になり、最初からやり直す（開始直後はカメラが接続中なので出さない）。Wi-Fi のパスワードや権限が足りなければ DJI カメラ画面を開く
- 解像度・ビットレート・手ブレ補正（Osmo Action 4 など）・フレームレートとコーデック（対応機種のみ）を選べる。Osmo Action 4 のフレームレートは 30fps 固定
- ビットレートの既定は「自動」で、解像度で決まる（1080p 10 Mbps、720p 6 Mbps、480p 4 Mbps）。端末で配信用にもう一度エンコードするので、低すぎると画質が二重に落ちる
- 配信中はカメラのバッテリーを出す。電池を外して給電しているカメラは 0 を送るので、そのときは出さない
- アプリを終了すると、カメラは受信サーバーにつなぎ直さない。もう一度「カメラの配信を開始」を押せば戻る（Osmo Action 4 で確認済み）
- 配信中に Bluetooth が切れても（端末の Bluetooth をオフにした場合を含む）、カメラの配信は続く。画面は停止中に戻り、その旨を出す
- 開始から 60 秒で配信が始まらなければ、その時点の段階に合わせた理由を出して止める
- Wi-Fi のパスワードを含むフレームはログに出さない

```bash
adb logcat -d -s "DjiCamera:*"
```

### テストサイクル（一連の流れ）

1. `adb logcat -c` — ログクリア
2. `adb shell am force-stop com.reaream.app && adb shell am start -n com.reaream.app/.MainActivity` — アプリ再起動
3. `sleep 3 && adb shell input tap 465 2195` — 再生ボタンタップ
4. `sleep 10 && adb logcat -d -s "StreamingEngine:*" | grep ...` — ログ確認
5. `adb shell screencap ...` — スクリーンショット確認
