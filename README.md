# AutoSlide —— 自动滑屏助手

Android 端自动滑屏助手，Kotlin + Gradle 原生实现，支持无障碍手势滑动、离线 OCR 关键词检测与悬浮球控制。

## 目录

```
AutoSlide/
├── LICENSE                         授权协议（个人非商业免费，商用需授权）
├── docs/
│   ├── 02-实现说明.md              自研实现说明（结构、算法、构建、验证）
│   ├── 03-版本记录.md              版本冻结与真机验证记录
│   └── 04-Gitee发布说明.md         Gitee 同步、Release 附件上传与双源更新说明
├── dist/                           归档产物（本地构建生成，**不入库**）
│                                     命名：AutoSlide-v<版本名>-b<版本号>-<类型>.apk
└── AutoSlideApp/                   Android 工程（Kotlin + Gradle）
    ├── jks/TTXZ.jks                正式签名库（不进版本库）
    └── app/build/outputs/apk/      构建产物（debug / release，本地生成）
```

> 仓库里只放**源码与文档**。签名库（`jks/`）、`keystore.properties`、`local.properties`、
> `dist/` 下的 APK 以及构建缓存都在 `.gitignore` 里，不会提交。
> 拉下来后按「快速开始 / 打正式包」两节自行构建即可；缺少 `keystore.properties` 时 release 会退化成未签名包，不影响 debug 构建。

## 它能做什么

- **自动上滑/下滑/左滑/右滑**：五种节奏（**广告后 / 关键词检测 / 不停顿 / 固定时间 / 随机时间**）+ 对数速度曲线 + 贝塞尔抖动轨迹。
- **只在广告播完才滑（默认）**：检测到广告标记（跳过/关闭广告/右上角倒计时）就等待，广告结束、标记消失后自动滑一次；没有广告时不动，适合红果等短剧的片间广告。默认「严格识别」，正文里出现"广告/赞助/推广"也不会误滑。
- **识别「上滑继续看短剧」结束页**：红果的互动广告播完后会在底部提示「上滑继续看短剧」，出现并稳定约 1 秒就自动上滑一次（一段广告只滑一次）。
- **互动广告贴底上滑**：底部出现「上滑继续看短剧」时，从提示所在位置贴底起手向上滑（避开互动广告内容区的可点击按钮）；一次没生效会换位置最多重试 3 次，仍无效就停手不再空滑（状态提示手动上滑）。
- **应用范围（只在选中的应用里生效）**：首页「应用范围」可勾选抖音、快手、红果等应用（支持搜索，常见视频/短剧应用排在前面）；开启后只有当前应用在列表里才滑动、自动点击、自动连播，切到其它应用自动暂停且不做任何操作。小窗播放时按小窗里的应用判断；开启但未选应用时不会操作任何应用。
- **小米小窗 / 分屏自适应**：自动识别目标应用窗口的位置和大小，滑动起点、终点、距离都按窗口范围缩放（含矮画中画窗口）；若系统连续 5 次取消手势或拒绝派发（硬失败证据，不靠猜页面文字/事件），会停手并提示，点悬浮窗「◎」即可重新定位窗口并恢复滑动。停的只是滑动循环，不影响自动跳过广告、自动连播。
- **高速挡防连翻**：「广告后」「关键词」两种模式的手势时长下限 800ms，等效速度上限约 70；速度推到更高时仍按 800ms 执行，避免系统按惯性一次翻过两页。
  **一段广告最多只滑一次**：滑完还会用页面文字指纹确认"这一滑有没有生效"，不会出现"滑过广告后又把刚续播的短剧滑上去"。
- **自动点击"跳过"广告**：切到定时/关键词等模式时生效，无障碍节点树优先（毫秒级、零截图开销），OCR 兜底；内置排除词表防误点，节点树与 OCR 均限定在目标窗口内，小窗播放不会点到窗外。
- **关键词检测**：截图 + **离线中文 OCR**（模型随 APK 打包，不联网），识别到关键词才翻页。
- **多词输入的格式**：关键词 / 广告识别词 / 自动点击词共用同一套分隔规则 —— 中文逗号「，」、英文逗号「,」、顿号「、」、分号「；;」、竖线「|」、换行都可以，混用也认；首尾空格自动去掉，重复词自动去重。所以"广告,赞助"和"广告，赞助"效果完全一样。
- **抖音 / 快手自动连播**：切过去自动帮你打开"自动连播 / 自动上滑"（读不到开关状态就不动作）。
- **悬浮球控制面板**：方向键 / 暂停 / 收起 / 拖动吸边；单击展开、连点两下停止滑动。
- **明确的开始 / 停止 / 退出**：首页「运行控制」和悬浮面板里都有开始/停止按钮与实时状态（等待广告 / 检测到广告 / 已滑动 / 已停止），悬浮球绿「滑」灰「停」，常驻通知同步。
  「停止」只停滑动、保留悬浮球与常驻通知（用的时候常驻）；「退出应用」会依次停滑动 → 移除悬浮球 → 关常驻通知 → **关闭无障碍服务** → 结束进程，内存真正释放。通知栏的「退出」同样走这条流程。
- **常驻通知 + 保活**：前台服务 + 开机恢复 + 快捷磁贴 +（可选）ADB 授权后自动恢复无障碍开关。

> v1.0.3 起「动作列表 / 录制回放 / 导出配置 / 导入配置」整块**在界面上隐藏**（首页卡片与悬浮面板入口都不再显示）。
> 实现代码、已录制的宏、备份数据全部保留，改 `core/FeatureFlags.kt` 里的 `MACRO_UI = true` 重新打包即可恢复。
> 相关说明见 `docs/02-实现说明.md` 第 8 节。

## 快速开始

```bash
git clone git@github.com:ttxz/AutoSlide.git
cd AutoSlide/AutoSlideApp
```

```powershell
$env:JAVA_HOME = 'D:\01.Develop_Tools\06.JDK\ms-17.0.17'   # 换成你的 JDK 17

# 出 debug + release 两个包，并归档到 dist/（推荐）
.\gradlew.bat :app:distAll

# 装到手机（文件名带版本号，按 dist/ 里实际生成的替换）
adb install -r ..\dist\AutoSlide-v1.0.4-b104-debug.apk
```

安装后依次开启 **无障碍服务 / 悬浮窗 / 常驻通知** 三项权限，点「显示悬浮窗」即可用。
详见 `docs/02-实现说明.md`。

## 打包与产物命名

版本号只在 `AutoSlideApp/app/build.gradle.kts` 顶部改两行（`appVersionCode` / `appVersionName`），
APK 文件名会自动带上这两个值，不需要手改名字：

```
AutoSlide-v<versionName>-b<versionCode>-<debug|release>.apk
例：AutoSlide-v1.0.0-b100-release.apk
```

| 命令 | 作用 | 产物路径 |
| --- | --- | --- |
| `:app:distAll` | debug + release 一起出并归档（推荐） | `dist/AutoSlide-v…-debug.apk`、`dist/AutoSlide-v…-release.apk` |
| `:app:releaseToDist` | 只出正式包并归档 | `dist/AutoSlide-v…-release.apk` |
| `:app:debugToDist` | 只出调试包并归档 | `dist/AutoSlide-v…-debug.apk` |
| `:app:assembleRelease` | 只构建不归档 | `app/build/outputs/apk/release/AutoSlide-v…-release.apk` |
| `:app:assembleDebug` | 只构建不归档 | `app/build/outputs/apk/debug/AutoSlide-v…-debug.apk` |

构建结束后 Gradle 会直接打印绝对路径（`release APK → …` / `debug APK → …`）。

## 签名

签名信息在 `AutoSlideApp/keystore.properties`（`storeFile` 指向 `jks/TTXZ.jks`，相对 `AutoSlideApp/`），
该文件与 `jks/` 都已写进 `.gitignore`，不进版本库。

```properties
storeFile=jks/TTXZ.jks
storePassword=******
keyAlias=TTXZ
keyPassword=******
```

- **debug 与 release 使用同一张证书**：两个包包名相同、签名相同，可以互相覆盖安装，
  不会再出现 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`。代价是 debug 包会覆盖掉手机上已装的正式包（反之亦然）。
- 证书：`CN=TTXZ`，SHA-256 `C91596C614510C3723DA3046583B7D9AB18E2FF8ABEA2A659AC2AEE3207DA7AFC`。
- **v1 + v2 + v3 三种签名方案全开**（`minSdk 30` 也显式打开 v1/v2），Android 7 及以上都能装。
- ⚠️ 该证书与早期（v1.2.6 及更早）的 debug 包**不同**，
  所以首次切换到这一版时必须先 `adb uninstall com.ttxz.autoslide` 再装。之后只要都用这个 jks，就能正常覆盖升级。
- 换机器/CI 上没有 `keystore.properties` 时，release 会退化成未签名包、debug 退回系统默认调试签名，不阻断构建。

## 停止 vs 退出（内存占用）

| 操作 | 滑动 | 悬浮球 | 常驻通知 | 无障碍服务 | 进程内存 |
| --- | --- | --- | --- | --- | --- |
| 首页「停止」/ 悬浮球双击 | 停 | 保留 | 保留 | 保留（系统绑定） | **仍占用** |
| 返回键 / 切到别的 App | 继续或停（看状态） | 保留 | 保留 | 保留 | **仍占用** |
| 「退出应用」/ 通知栏「退出」 | 停 | 移除 | 关闭 | **关闭（disableSelf）** | **释放** |

关键在于**无障碍服务是系统绑定的组件**：只要它开着，进程就必须存活，与界面是否销毁无关。
返回键只是 `finish()` 掉 Activity，无障碍服务还在，所以内存照旧；在最近任务里划掉也会被系统重新拉起来。

要真正退出，只能用「退出应用」（其他卡片底部，红色）或通知栏的「退出」。它会：

```
停滑动 → 移除悬浮球 → 停常驻通知 → disableSelf() 关闭无障碍 → Process.killProcess() 结束进程
```

代价：无障碍开关变成关闭状态，下次使用要重新打开；如果你用 ADB 授过 `WRITE_SECURE_SETTINGS`
（`adb shell pm grant com.ttxz.autoslide android.permission.WRITE_SECURE_SETTINGS`），
再次打开本应用会自动恢复，并提示「已自动恢复无障碍服务」。

验证是否真的退出了：

```bash
adb shell ps -A | grep autoslide      # 退出后应当没有输出
adb shell dumpsys meminfo com.ttxz.autoslide   # 退出后该包名不存在
```

## 授权协议

本项目采用自定义的「个人免费 / 商用需授权」协议，详见 [LICENSE](LICENSE)。

- **个人非商业用途免费**：个人学习、研究、自用可免费下载、安装、运行和修改源码；
- **商业用途必须获得授权**：出售、付费分发、商业产品/服务集成、企业内部生产经营使用、广告/引流变现等任何商业用途，均须事先联系作者取得书面授权；
- 分享或二次分发需保留版权声明、作者署名和 `LICENSE`，且不得用于商业用途。

商业授权请联系：https://github.com/ttxz/AutoSlide （Issues 或主页公布的联系方式）。

## 说明

- 全部识别与自动化都在本机完成，不上传任何屏幕内容。
- 「检查更新」会并发读取 GitHub Releases 与 Gitee Releases 的公开接口，两边都有新版本时对实际 APK 地址做小流量测速（前 128KB）再选源：版本号高者优先（测速不可用时回退另一端），版本相同选实测下载更快的源（国内通常 Gitee，海外通常 GitHub），速度相差 15% 内沿用上次的源；主源下载失败自动切备用源重试。启动后每 24 小时最多自动检查一次，也可在「我的」页手动检查。Gitee 仓库配置与发版步骤见 `docs/04-Gitee发布说明.md`。
- 无账号、授权码或后台联网服务功能。
- 自动化操作可能违反目标应用的用户协议；使用前请阅读 [LICENSE](LICENSE)（个人非商业用途免费，商业使用需取得作者授权）。
