# 日迹 · 每日计划与日记

> 一个只存在你本机的每日计划 App：日历里的待办与日程、一天一篇的日记、按天导出 TXT。
> 手机浏览器 / 主屏幕 PWA / 安卓 APK 共用同一份单文件前端，没有服务器，没有账号。

<p align="center">
  <a href="https://98-69.github.io/DayTrace/"><b>▶ 在线使用</b></a>
  &nbsp;·&nbsp;
  <a href="https://98-69.github.io/DayTrace/download/riji.apk">下载安卓 APK</a>
  &nbsp;·&nbsp;
  <a href="https://github.com/98-69/DayTrace/releases">版本发布</a>
</p>

<p align="center">
  <img src="docs/screenshots/calendar.png" width="230" alt="日历：月历选日期，下面列出当天的待办与日程">
  <img src="docs/screenshots/diary.png" width="230" alt="日记：一天一篇，自动保存">
  <img src="docs/screenshots/settings.png" width="230" alt="设置：统计、导出导入、检查更新">
</p>

<p align="center"><img src="docs/screenshots/desktop.png" width="640" alt="电脑宽屏：左边月历，右边当天日程"></p>

## 功能

**日历与当天记录**

- 月历选日期，可左右翻月，也能**在月历上左右滑动切换月份**（带滑动动画，电脑上按住鼠标横向拖动也行）；「回到今天」一键回当天
- 有日程的日期标砖红点，写过日记的日期标青点
- 每天挂两种记录，在底部添加栏切换：
  - **待办**：左边有圈，可勾选完成；时间可选。点文字原地修改，点 × 删除
  - **日程**：没有完成圈，表示“某段时间要做的事”；起止时间都选填——都填显示 `14:00–15:30`，只填开始显示 `08:00 起`，只填结束显示 `至 20:00`，都不填就是一条无时间日程；两边都填时才检查结束晚于开始
- 带时间的排前面，按时间先后排；无时间的按创建顺序排

**一句话：说话或打字都能记，也能直接跳到某天**

日历页右上角的「一句话」按钮：**点按**弹出输入框，写一句日常口语（或点输入框右侧麦克风说），实时显示解析结果；**长按约半秒松手**就直接开始语音识别，说完自动弹窗填好文字，确认即可。弹窗右上角可以切换这次记成**待办**还是**日程**，确认后自动翻到那一天并记下：

```
1月24日 下午3点 提醒我交报告   →  2027年1月24日 · 15:00 · 待办「交报告」
明天下午2点到4点 组会          →  12月22日 · 14:00–16:00 · 日程「组会」
明天下午3点 复盘（切到“日程”）  →  12月22日 · 15:00 起 · 日程「复盘」
下周三早上8点半 体检           →  12月30日 · 08:30 · 待办「体检」
2月14日                       →  不新建，直接跳到 2027年2月14日
买牛奶                         →  没说日期，记到今天（当前选中的日子）
```

- 支持的日期说法：`1月24日`、`1月24号`、`2027年1月24日`、`2027-1-24`、`一月二十四日`、`今天/明天/后天/大后天`、`3天后`、`两周后`、`周三`、`这周五`、`下周三`、`下下周一`、`这个月25号`、`下个月3号`，以及只写 `24号`；没写年份且今年已过会自动顺延到明年
- 支持的时间说法：`下午3点`、`15:00`、`8点半`、`10点15分`、`今晚8点`、`明早7点`；写 `下午2点到4点` / `14:00-15:30` 这类区间会自动切到**日程**（显示 `14:00–16:00`、无完成圈）
- 单个时间默认是**待办**；在弹窗右上角切到**日程**后，单个时间会变成该时间开始的日程（显示 `15:00 起`，结束留空，之后可用添加栏补），不带时间也能记成无时间日程
- 开头的“提醒我 / 记得 / 别忘了 / 麻烦”等词会自动去掉；时间区间倒置（如“下午4点到2点”）会提示并禁用确定
- **语音**：点弹窗里输入框右侧的麦克风，或在日历页**长按「一句话」按钮**（按住显示“松手说话”并轻震一下 → 松手开始听 → 按钮显示“在听…”）。APK 里调系统语音识别；浏览器里用 Web Speech（Chrome / Edge 等支持）；识别不可用时会提示改用输入法键盘上的麦克风——输入框就是普通文本框，随时可以用键盘自带的语音输入

<p align="center"><img src="docs/screenshots/quick.png" width="260" alt="一句话弹窗：待办/日程切换，输入“明天下午3点 复盘”切到日程后显示 2026年12月22日 周二 · 日程 · 15:00 起"></p>

**日记**

- 一天一篇，和日历共用选中的日期
- 停笔约 0.5 秒自动保存；写作过程中右下角保持空白，离开输入框后才显示「已保存 HH:MM」，左下角是字数
- 右上角「导出这一天」：把当天日记存成一个 txt

**导出与导入**

- 导出只导日记、不导待办和日程，**按天**一个文件：`日迹-YYYY-MM-DD.txt`（UTF-8 带 BOM，Windows 记事本打开不乱码）
  - 日记页右上角直接导出当前这一天
  - 设置页「导出日记（按天）」列出所有写过日记的日期，点哪天导哪天
- 导入：
  - 按天的日记 txt 是**合并**——只更新文件里那几天的日记，其他不动；可一次多选多个 txt 批量导入
  - 旧版整份备份（JSON 或带待办的合并 txt）仍能导入，整机覆盖，会先确认
  - 另有「粘贴文本导入」，文件选不了时的备用
- 手机浏览器里导出优先调起系统分享（存文件 / 发微信），不支持时弹面板供复制全文或下载
- 安卓 APK 里导出直接存到「下载」文件夹

**设置**

- 统计：多少条日程、多少篇日记、多少天有记录
- 导出 / 导入 / 清空所有数据
- **检查更新**：读取线上 `version.json`；网页版发现新版一键刷新，APK 发现新版跳浏览器下载安装包（覆盖安装即可，数据保留）
- 版本号

**多端**

- 手机优先的单栏布局；电脑宽屏（≥1000px）自动两栏：左月历、右当天日程
- 带 PWA 清单和图标，手机浏览器「添加到主屏幕」后全屏、独立图标运行
- 安卓壳是原生 WebView，包名 `com.riji.dailyplan`，Android 8.0+（minSdk 26 / targetSdk 34）

## 隐私与数据

- 所有日程、日记都存在**当前设备当前浏览器 / 应用的本地存储**（`localStorage`）里，没有服务器、没有账号，也不会上传到任何地方
- 网页版平时不联网；APK 仅声明了 `INTERNET` 权限，只在点「检查更新」时读取一次线上版本号
- 代价：**卸载应用、清除应用数据或清理浏览器数据，内容就没了**。换手机或重装前，先在设置页导出一份
- 电脑浏览器里的数据和手机 App 里的数据各存各的，互不相通，靠导出 txt 再导入来搬

## 素材与依赖

- 未复用第三方代码或素材；前端无外部字体、CDN 或网络接口，界面样式全部手写
- 图标由本项目仓库内的 `.tools/make_icons.py` 生成（仅生成时在本地用 Pillow，运行时不需要）
- 安卓壳只使用系统 WebView 与 Android SDK，无第三方库

**在线使用**：<https://98-69.github.io/DayTrace/>（GitHub Pages 静态托管，无需账号；安卓安装包也可从页面设置页或 [Releases](https://github.com/98-69/DayTrace/releases) 下载）

## 直接使用

- **Windows 电脑**：双击 `start-web.cmd`，用默认浏览器打开本地页面（也可以直接打开 `app/www/index.html`）
- **手机**：浏览器直接打开上面的在线链接；也可以把 `site/` 目录部署到任意静态托管。安卓在页面设置页「下载安卓安装包」，或安装任一 Release 里附的 APK
- **不联网也能用**：本地网页版不依赖任何 CDN、字体或接口，双击即可运行

## 目录结构

```
app/
  www/                        前端：全部界面与逻辑
    index.html                HTML + CSS + JS 单文件，无依赖、无构建
    manifest.webmanifest      PWA 清单（带 UTF-8 BOM，避免托管不带 charset 时中文乱码）
    icons/                    主屏幕图标 192 / 512 / apple-touch-icon
  android/                    安卓 WebView 壳 + 手工打包
    AndroidManifest.xml       包名、版本、权限
    src/com/riji/dailyplan/
      MainActivity.java       WebView、导出存「下载」、选文件、httpGet、打开外部链接
    res/                      主题色、自适应图标
    tools/
      package.py              重封 APK（修正 Windows 上 aapt2 的反斜杠路径 + 打入 classes.dex）
      make_version.py         生成 site/version.json
    release-notes.txt         本次版本更新说明（检查更新弹窗里展示）
    build.sh                  手工打包脚本，不走 Gradle
    keystore/                 本地签名密钥（不入库）
docs/screenshots/             README 截图
start-web.cmd                 Windows 一键打开本地网页版
site/                         build.sh 生成的静态站点目录（不入库；发布时推到 gh-pages 分支，由 GitHub Pages 提供在线版）
.tools/                       下载的 JDK / Android SDK 与测试脚本（大文件不入库）
```

## 开发

### 前端

直接改 `app/www/index.html`，刷新页面即可，没有构建步骤。

- 存储键：`riji.notes.v1`（按日期存待办/日程）、`riji.diary.v1`（按日期存日记）
- 日程数据结构：`{ id, type: 'event', text, start, end, createdAt }`（`start` / `end` 可为空字符串）
- 待办数据结构：`{ id, text, time, done, createdAt }`

### 自动测试

需要 Node（22+）和本机装有 Edge 或 Chrome（可用环境变量 `RIJI_BROWSER` 指定路径）。

```bash
node .tools/cdp-test.cjs
```

用无头浏览器实际打开页面操作：手机 390×844 与桌面 1280×860 两种尺寸，共 70 项检查（增删改、勾选、日程四种时间填法、日记保存提示、按天导出、合并导入、滑动切月、一句话解析与待办/日程切换、长按语音、语音回调、检查更新路径、布局等），截图输出到 `.tools/shots/`。测试用 `Page.addScriptToEvaluateOnNewDocument` 把页面时钟固定在 2026-12-21 周一 10:00，写死的日期断言不会随真实日期漂移。

### 打安卓包

```bash
bash app/android/build.sh
```

- 在 Windows 的 Git Bash 下运行，需要 `python`、`unzip`、`cygpath`（Git Bash 自带）
- 工具链放在 `.tools/`，目录名需与脚本一致：
  - `jdk-17.0.21.1+2`（JDK 17）
  - `android-16`（Android build-tools 36：`aapt2` / `d8` / `zipalign` / `apksigner`）
  - `android-36`（Android platform 36：`android.jar`）
- 脚本会把中间步骤放到纯英文临时目录执行（路径含中文时 aapt2 会找不到目录），完成后：
  - 根目录输出 `日迹-v{版本号}.apk`
  - 同步 `site/`（网页资源 + `download/riji.apk` + `version.json`）

### 签名

- 密钥文件：`app/android/keystore/riji-release.keystore`（别名 `riji`，**不入库**）
- 口令来源（按顺序）：环境变量 `RIJI_KS_PASS` → `app/android/keystore/keystore.pass`（**不入库**）
- 升级必须用同一把密钥签名，APK 才能覆盖安装并保留数据；仓库里不含密钥，自己打包时请生成并妥善保管自己的密钥
- 密钥文件与口令建议离线备份（丢了就没法再发可覆盖升级的新版）；本项目在 v0.1.10 更换过一次签名密钥，安装过更早版本的设备需要先在设置页导出数据，卸载后重装新版

### 发版 / 更新检查

1. 同步改版本号与说明：
   - `app/www/index.html` 里设置页的 `.ver`（显示 `日迹 · vX.Y.Z · 本机版`，前端从它取当前版本）
   - `app/android/AndroidManifest.xml` 的 `versionCode` 和 `versionName`
   - `app/android/release-notes.txt`（更新说明）
2. 运行 `bash app/android/build.sh`：打出 `日迹-vX.Y.Z.apk`，并同步 `site/`（网页资源 + `download/riji.apk` + `version.json` + `.nojekyll`）
3. 把 `site/` 的内容发布到 `gh-pages` 分支（GitHub Pages 源设为 `gh-pages / root`），线上地址 <https://98-69.github.io/DayTrace/>
4. 新建 Release（tag 如 `vX.Y.Z`）并附上安装包（Release 资产用英文名 `DayTrace-vX.Y.Z.apk`，避免下载链接里的中文转义）

线上地址变了才需要改两处：`app/www/index.html` 里的 `UPDATE_VERSION_URL` 和 `app/android/tools/make_version.py` 里的 `BASE`（需要分享码的托管再填 `SHARECODE`）。

线上检查脚本（部署后核对版本、清单、图标、APK、version.json）：

```bash
node .tools/check-deploy.cjs
```

### 图标

`app/www/icons/` 里的三张 PNG 由 `.tools/make_icons.py` 生成（依赖 Pillow）：

```bash
python -m pip install --target .tools/pylib pillow
PYTHONPATH=.tools/pylib python .tools/make_icons.py
```

## 已知限制

- 数据只在单台设备的本地存储里，电脑与手机不互通，换设备靠导出 txt 导入
- 卸载应用或清除应用数据即丢失，没有云端回收站
- APK 的“检查更新”只能跳转浏览器下载新版，系统安装确认这一步省不掉
- 语音识别依赖手机自带的语音服务或浏览器的语音能力：部分机型可能没有可用的识别服务、口音识别也可能有偏差；不可用时用输入法键盘上的麦克风同样可以说话输入
- “一句话”是按规则解析口语，不是大模型：没覆盖到的说法（如“月底”）会原样当成待办内容，可以改用明确日期；默认记成待办，要日程时在弹窗右上角切一下（时间区间会自动切）
- 测试与打包脚本目前面向 Windows（Edge/Chrome、Git Bash）
- 安卓端真机使用还在陆续反馈中，遇到白屏、闪退或布局问题欢迎提 Issue

## 路线图

- [ ] 番茄钟与每日学习时长记录（按开始时间戳计时，锁屏不丢）
- [ ] 长期 / 临时计划，挂在日期下；长期计划显示坚持天数
- [ ] 重要日子倒计时（自定义 + 节假日）
- [ ] 今日心情：滚轮刻度选择
- [ ] 统计与成就感汇总
- [ ] 安卓系统入口：分享到日迹、长按图标快捷方式、`riji://` 深链接（也用于接小爱捷径 / 系统自动化）

## 许可

个人项目，暂未指定开源许可证。如果你打算直接使用或二次分发，欢迎先开 Issue 说一声。
