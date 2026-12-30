# SCLib-Jin

安卓端「我去图书馆」**定时预约**助手：到点自动提交当天/明天座位预约，带本机验证码识别、Cookie 保活、后台保活。

- 包名 `cn.sxufe.igolib`　minSdk 26（Android 8.0+）/ targetSdk 34　arm64-v8a
- 纯 Java（无 Kotlin、无 gradle、无 AndroidX 源码依赖入包以外的构建系统），`aapt` + `javac` + `d8` + `apksigner` 手工构建
- 界面用 [Material Components for Android 1.6.1](https://github.com/material-components/material-components-android)
- 验证码识别用 [ddddocr](https://github.com/sml2h3/ddddocr) 的 ONNX 模型 + [onnxruntime](https://github.com/microsoft/onnxruntime)（本机推理，不联网）

## 截图

| 预约 | 高级选项 | 设置 · 登录 |
|---|---|---|
| ![预约](docs/screenshots/01-reserve.jpg) | ![高级选项](docs/screenshots/02-reserve-options.jpg) | ![设置登录](docs/screenshots/03-settings-login.jpg) |

| 后台 / 保活 | 验证码 | 指南（抓包取 Cookie） |
|---|---|---|
| ![后台](docs/screenshots/04-settings-keepalive.jpg) | ![验证码](docs/screenshots/05-settings-captcha.jpg) | ![指南](docs/screenshots/06-guide.jpg) |

> 截图为 v4.8，v4.9 起主题色统一成蓝色（按钮/底栏/开关由默认紫+青改为蓝）。

## 功能

| 模块 | 说明 |
|---|---|
| 登录 | 粘贴微信授权链接（含 `code=`）换 Cookie，或直接粘贴完整 Cookie |
| 场馆 / 座位 | 加载场馆列表、座位布局，勾选目标座位（按列表顺序依次尝试） |
| **定时预约** | 今日预约（`reserueSeat`）/ 明日预约（`prereserve` 排队通道 + 预热 + save + 验证），可设定 `HH:mm:ss` 到点执行 |
| 执行模式 | 快速模式（直接连续提交）/ 常规模式（每轮先查座位表，可捡漏其他空座） |
| 定时机制 | 前台服务 + `PARTIAL_WAKE_LOCK` + `setAlarmClock` 触发闹钟 + 10 分钟看门狗 + 开机广播恢复 |
| 验证码 | 本机 ddddocr 识别；失败自动换图重试；次数用尽/连续失败则弹通知让用户看图输入 |
| 预先获取验证码 | 今日/明日两个开关（同原版 `prefetchCaptchaToday/Tomorrow`）：开启后每个座位都直接取码→识别→带码提交 |
| Cookie 保活 | 前台服务，每 5~30 秒随机发一次 `index` 查询，失效即通知并停止（同原版 `KeepCookiesValidService`） |
| 其它 | 药丸状分段按钮切目标/模式、捡漏、场馆未开放继续等待、退座、Cookie 有效期显示、运行日志、设置页「指南」（抓包取 Cookie 步骤） |

## 安装

到 [Releases](../../releases) 下载最新 `SCLib-Jin-vX.Y.apk` 安装（覆盖安装即可，同一签名）。

> 国产 ROM 建议在系统设置里给本应用：自启动、后台活动、省电策略「无限制」，最近任务里「加锁」。

## 使用

1. 「设置 → 登录」：粘贴微信授权链接或 Cookie → 「解析链接 / 保存 Cookie 并验证」。
   - 怎么抓 Cookie：App 内「**指南**」标签页有 4/5 两步截图级说明（ProxyPin 找到 `wechat.v2.traceint.com` → `POST /index.php/graphql/` → 请求头里的 `Cookie`，须同时含 `Authorization` 与 `wechatSESS_ID`）。
2. 「设置 → 场馆」：加载并选择场馆。
3. 「预约 → 目标座位」：选座位。
4. 「预约」：选「今日 / 明日」+「常规 / 快速」，设「定时开始」的时间 → 点「**开始预约**」。
5. 想先验证链路：点「立即执行」（不看定时，约 2 秒后触发）；「验证码识别自测」可看本机 OCR 效果。

## 构建

依赖工具：Linux + JDK 17 + `aapt`（`apt-get install -y aapt`）+ Python 3。

```bash
python3 tools/bootstrap.py     # 下载 SDK 构件 / Material / onnxruntime / ddddocr 模型（一次性）
./build.sh                     # 输出 SCLib-Jin.apk
```

`tools/bootstrap.py` 会准备（不入库，见 `.gitignore`）：

- `deps/`：build-tools r34（`d8.jar` / `apksigner.jar`）、platform-33（给 aapt 读资源）、platform-35（给 javac）
- `mdc-jars/` + `res_mdc/`：由 `tools/deps.txt`（43 个固定版本的 Maven 坐标）解出的 Material/androidx jar 与资源
- `jni/ort-classes.jar` + `lib/arm64-v8a/*.so`：onnxruntime-android 1.16.3
- `assets/ddddocr.onnx`（common.onnx）+ `assets/dddd_charset.txt`（`CHARSET_BETA` 的 0-9A-Za-z 索引映射）

CI 见 [`.github/workflows/build.yml`](.github/workflows/build.yml)（push 后自动出 APK artifact）。

### 构建流程（`build.sh`）

1. `aapt package -S res -S res_mdc -J build/gen` → 资源表 + `R.java`
2. `javac`（classpath：android-35 jar + `ort-classes.jar` + 43 个 mdc jar）编译 `src/`、`R.java`、`libr-src/`
3. `d8 --min-api 26` → `classes.dex`（含 ORT 与 androidx 的 class）
4. `pack.py`：把 `classes.dex` 插进 aapt 的 base.apk，并把 `resources.arsc`/`.png`/`.dex` 做 4 字节对齐（`0xD935` alignment extra）
5. `apksigner` 签名（v1+v2+v3，`ks.jks` 口令 `android`）
6. `aapt dump badging` 自检

### 为什么不用 gradle / aapt2

构建机是 arm64 Linux，Google 只提供 x86_64 的 `aapt2`，AGP 又强制用 aapt2。所以走 `aapt`(v1) + 手写打包。为此做的兼容处理都在 `tools/bootstrap.py` 里：

- Material **1.7+（MD3）用不了**：它的资源里有 aapt2 专属的 `<macro>`；这里用 1.6.1（Material 2），并把 `@macro/x` 内联替换掉
- aapt v1 不认 `<id/>` / `attr format="..." name="android:*"` / 百分号 dimen → 预处理成 `<item type="id">` / 去掉 `format` / 改 `0dp`
- aapt v1 不支持跨文件 `@id` → 预扫描 `@+id` 生成 `ids.xml`
- AAR 的 `classes.jar` 不带各库自己的 `R` 类 → `gen_libr.py` 按 dex 里的字段引用重建 13 个包的 `R` 类（`libr-src/`，已入库）
- `lifecycle-common` 需 2.2.0（`LifecycleEventObserver`）、`customview` 需 1.1.0（`Openable`）

## 目录

```
AndroidManifest.xml      文本清单（交 aapt 编译）
src/cn/sxufe/igolib/     全部 Java 源码（约 2800 行）
  MainActivity.java      界面（MDC 组件 + 底部导航：预约/设置/日志/指南）
  ReserveService.java    预约引擎：今日/明日 × 常规/快速 × 定时/看门狗/保活联动
  KeepCookieService.java Cookie 保活（对齐原版 KeepCookiesValidService）
  BootReceiver.java      开机/更新后恢复任务
  Api.java               GraphQL 协议：登录/场馆/座位/预约/退座/明日预约/排队/验证码
  Ws.java                自写 WebSocket 客户端（RFC6455，用于 prereserve 排队通道）
  Captcha.java           模板匹配 OCR（ddddocr 失败时的兜底）
  DdddOcr.java           ddddocr ONNX 推理（onnxruntime-android）
  Ocr.java               识别入口：ddddocr → 模板 → 人工
  CaptchaBridge.java     服务↔界面 之间传验证码
  Store.java             SharedPreferences 封装
  Templates.java         从 IGoLibrary 抽取的 GraphQL 模板
res/  res_mdc/  mdc-jars/  libr-src/  tools/  build.sh  pack.py  gen_libr.py
```

## 免责声明

- 本项目仅用于学习交流（Android 构建流程、协议交互、ONNX 推理等），不是「我去图书馆」的官方客户端，与任何学校/图书馆无隶属或合作关系。
- 使用前请确认不违反所在学校、场馆及平台的使用规则；因使用本工具产生的任何后果由使用者自行承担。
- 本项目是**独立重写**的实现：协议细节参考 [IGoLibrary](https://github.com/EJianZQ/IGoLibrary)（MIT）的公开实现，
  验证码模型来自 ddddocr（MIT），不包含任何第三方闭源客户端的代码或资源。

## 致谢 / 第三方许可

| 组件 | 许可 | 用途 |
|---|---|---|
| [Material Components for Android](https://github.com/material-components/material-components-android) 1.6.1 | Apache-2.0 | 界面组件 |
| [androidx](https://developer.android.com/jetpack)（appcompat/core/…） | Apache-2.0 | 界面基础库 |
| [onnxruntime](https://github.com/microsoft/onnxruntime) 1.16.3 | MIT | ONNX 推理（android） |
| [ddddocr](https://github.com/sml2h3/ddddocr) | MIT | 验证码识别模型 `common.onnx` + 字符集 |
| [IGoLibrary](https://github.com/EJianZQ/IGoLibrary) | MIT | GraphQL 协议模板来源 |

## License

[MIT](LICENSE)
