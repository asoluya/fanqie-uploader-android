# 番茄上传助手（安卓版）

按 [nianhua666/fanqie-novel-auto-uploader](https://github.com/nianhua666/fanqie-novel-auto-uploader)
的原理做的安卓 App：桌面版用 Playwright 持久浏览器登录番茄作家后台逐章填表发布；
安卓版用 WebView（桌面 UA + Cookie 持久化）复刻同一条链路，JS 注入驱动页面。

## 功能

- 作家后台登录（WebView，登录态持久保存）
- 选书：自动从作家后台作品列表读取书名+发布页链接填入（多本可点选），也可手动填
- 批量上传章节 txt：可多选，整本一文件按「第XXX章」拆章，或一章一文件
- 文本清洗（去夹心空行等）、章节预览（字数/状态）
- 顺序低速上传：章间隔随机延时、失败有限重试
- 发布流程自动化：下一步 → 发布提示 → 风险检测 → 发布设置（AI=否）→ 确认发布
- 不限字数，逐章直接发布
- 断点续传：已传进度落盘
- dry-run 试填不发布

## 用法

1. 打开 App，切到「作家后台」登录，打开目标书。
2. 回「上传」页，书名和发布页链接会自动读入（多本点选一本），选 txt 文件确认章节。
3. 设起始章与间隔，点「开始上传」，自动切到后台页看过程。
4. 未登录时引擎会等待，登录后自动继续。

仅用于自己拥有合法权限的账号与作品。

## 构建

GitHub Actions `build-apk.yml`（workflow_dispatch）构建 release APK（首版 debug 签名）。
本地：`./gradlew assembleRelease`
