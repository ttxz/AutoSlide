# Gitee 同步与更新源说明

App 的「检查更新」现在同时支持 **GitHub Releases** 和 **Gitee Releases**，按网络情况自动选择。

> **推荐：第 7 节的全自动方案。** Gitee 仓库镜像只同步 Git 对象（分支/tag/提交），不会同步 Release 和附件；
> 配好第 7 节的 Secrets 后，以后只需推一个 `v*` tag，GitHub Release 与 Gitee Release + APK 会自动一起发布。
> 第 3～5 节是手动补传方式，可用于一次性补历史版本或不使用 Actions 时。

## 1. 代码里配置 Gitee 仓库

打开 `AutoSlideApp/app/src/main/java/com/ttxz/autoslide/core/UpdateManager.kt`：

```kotlin
private const val GITHUB_REPO = "ttxz/AutoSlide"
private const val GITEE_REPO = "ttxz/auto-slide"
```

GitHub 主仓库为 `ttxz/AutoSlide`，Gitee 仓库为 `ttxz/auto-slide`。若以后仓库路径变化，把 `GITEE_REPO` 改成实际的 `用户名/仓库名`，重新打包即可。

## 2. 选择更新源的规则

检查更新时会**并发**请求两边接口（连接超时 4 秒 / 读取超时 5 秒）。两边都有新版本时，不会只看接口谁先返回，而是对**实际 APK 下载地址**并发做小流量测速：

1. 只有一边成功：直接使用成功的一边；
2. 两边都成功、版本不同：优先版本号更高的一边（避免 Gitee 同步滞后漏掉新版）；但如果高版本那边 APK 测速不可用，则回退到另一边；
3. 两边都成功且版本相同：取 APK 实测下载速度更快的一边（国内通常 Gitee，海外通常 GitHub）；若两边测速差距在 15% 以内，优先沿用上次使用的源，避免网络抖动导致来回切换；
4. 测速方式：对 APK 下载地址发 GET 请求，最多读取前 128KB（超时上限约 3 秒），统计含首字节延迟的有效吞吐；Gitee 附件地址若忽略 Range 返回完整文件，读满 128KB 就主动断开；
5. 两边都失败：提示失败原因（同时带上 GitHub 和 Gitee 的错误）；
6. 下载阶段仍用系统 DownloadManager；主下载源失败时自动切到另一边的备用源重试一次，再失败才提示下载失败；
7. 更新弹窗会显示本次命中的「下载源：Gitee / GitHub（实测约 xx MB/s）」。

> 这种「小流量 Range 探测 + 失败自动切换 + 记住上次可用源」是多 CDN 客户端的常见做法；真正的下载速度受当前网络、CDN 节点和运营商影响，只能测一个近似值，所以仍保留下载失败回退。

### 接口差异（重要）

- GitHub：`GET https://api.github.com/repos/{owner}/{repo}/releases/latest`，APK 在 `assets` 里。
- Gitee：`GET https://gitee.com/api/v5/repos/{owner}/{repo}/releases/latest` 可以匿名读取；但 **Release 的 APK 需要作为「附件」上传**，`assets` 里通常只有源码 zip/tar.gz，所以 App 拿到 release id 后还会请求：
  `GET https://gitee.com/api/v5/repos/{owner}/{repo}/releases/{release_id}/attach_files?per_page=100`
  从附件里找 `*-release.apk`。
- 因此只建 Gitee Release、不传 APK 附件是不行的，App 会判定该源没有安装包并回退到另一边。

## 3. 把仓库推到 Gitee

先在 Gitee 创建公开仓库（路径与上一步 `GITEE_REPO` 一致），然后本地添加 remote 推送：

```powershell
git remote add gitee git@gitee.com:你的Gitee用户名/AutoSlide.git
git push gitee main
git push gitee --tags
```

> 建议每次发版后同时推 `main` 和 tag 到 GitHub 与 Gitee；只推代码不建 Release 也不影响 App 检查（Gitee 源会自动失败并回退 GitHub）。

## 4. 在 Gitee 创建 Release 并上传 APK

需要 Gitee 私人令牌（设置 → 安全设置 → 私人令牌，勾选 `projects` 相关权限），通过环境变量传入，**不要把 token 写进仓库**。

### 方式 A：网页手动（最简单）

Gitee 仓库页 → 「发行版」→「新建发行版」：

1. 标签选择已推送的 tag（如 `v1.0.15`）；
2. 标题、说明填版本更新内容；
3. 在「附件」里上传 `dist/AutoSlide-v1.0.15-b115-release.apk`。

### 方式 B：命令行 / PowerShell（API）

```powershell
$env:GITEE_TOKEN = "你的Gitee私人令牌"
$owner = "你的Gitee用户名"
$repo  = "AutoSlide"
$tag   = "v1.0.15"
$apk   = "E:\05.workspace\TTXZ\AutoSlide\dist\AutoSlide-v1.0.15-b115-release.apk"

# 1) 创建 Release（返回 JSON 里的 id 就是 release_id）
$release = Invoke-RestMethod -Method Post `
  -Uri "https://gitee.com/api/v5/repos/$owner/$repo/releases" `
  -Body @{
    access_token = $env:GITEE_TOKEN
    tag_name     = $tag
    name         = "AutoSlide $tag"
    body         = "更新说明..."
    prerelease   = "false"
  }
$releaseId = $release.id

# 2) 上传 APK 附件（用 curl.exe 走 multipart/form-data）
curl.exe -s -X POST `
  "https://gitee.com/api/v5/repos/$owner/$repo/releases/$releaseId/attach_files" `
  -F "access_token=$env:GITEE_TOKEN" `
  -F "file=@$apk"
```

### 验证 Gitee 源

```powershell
curl.exe "https://gitee.com/api/v5/repos/你的Gitee用户名/AutoSlide/releases/latest"
curl.exe "https://gitee.com/api/v5/repos/你的Gitee用户名/AutoSlide/releases/RELEASE_ID/attach_files"
```

确认附件里有 APK，且 `browser_download_url` 可以匿名访问下载。

## 5. 每次发版的推荐流程

1. 构建 APK（`:app:distAll`）；
2. GitHub 创建 Release 并上传 APK（现有流程）；
3. Gitee 推送 tag，创建 Release 并上传同一个 APK 附件；
4. 在只连国内网络 / 只连海外网络的设备上分别点「检查更新」，弹窗会显示实际选中的下载源和实测速度；可以通过日志 `AutoSlideUpdate` 查看两边测速结果。

## 6. 注意

- Gitee 公开仓库创建 Release / 上传附件通常要求账号完成实名认证，且附件有单文件大小限制（当前 APK 约 56MB，正常可上传）。
- 发布前务必确认两边 APK 的 `versionCode` / `versionName` 与 tag 一致；App 优先比较安装包文件名里的 `-b<versionCode>-release.apk`。
- 如果以后 Gitee 仓库是私有的，匿名接口会返回 404/401，需要改成带 token 的方案；目前按公开仓库设计，不内置任何 token。

## 7. 全自动发版与同步（推荐）

`.github/workflows/release-sync.yml` + `.github/scripts/sync_gitee_release.py` 实现一次发版双端同步：

```
推送 v* tag / GitHub 发布 Release / 手动触发
  → Actions 用 Secrets 恢复 TTXZ.jks，构建已签名 release APK
  → 校验签名 CN=TTXZ
  → 创建或更新 GitHub Release 并上传 APK
  → 等待 Gitee 镜像同步该 tag（约 2 分钟）
  → 创建或复用同名 Gitee Release，上传同一个 APK 附件（同名同大小则跳过）
```

### 一次性配置（只需做一次）

1. **Gitee 私人令牌**：Gitee → 头像 → 设置 → 安全设置 → 私人令牌，勾选 `projects`（建议只开必要的仓库权限，设置过期时间），复制保存。
2. **GitHub Secrets**：GitHub 仓库 → Settings → Secrets and variables → Actions → New repository secret，添加：

| Secret | 用途 |
|---|---|
| `GITEE_TOKEN` | 上一步的 Gitee 私人令牌 |
| `KEYSTORE_BASE64` | `TTXZ.jks` 的 Base64 文本 |
| `KEYSTORE_PASSWORD` | 签名库密码 |
| `KEY_ALIAS` | 签名别名 `TTXZ` |
| `KEY_PASSWORD` | 签名密钥密码 |

其中 `KEYSTORE_BASE64` 在本地生成（不要把 jks 或明文密码提交到仓库）：

```powershell
# PowerShell（在项目根目录执行）
[Convert]::ToBase64String([IO.File]::ReadAllBytes("AutoSlideApp\jks\TTXZ.jks")) | Set-Clipboard
```

```bash
# Git Bash / Linux / macOS
base64 -w0 AutoSlideApp/jks/TTXZ.jks
```

3. **可选 Variables**：默认 `GITEE_REPO = ttxz/auto-slide`；若以后 Gitee 仓库路径变化，在 Settings → Secrets and variables → Actions → Variables 中添加 `GITEE_REPO = 你的用户名/仓库名` 覆盖默认值，无需改代码。

### 关于 GitHub 写权限（403 时）

创建/上传 GitHub Release 需要写权限。如果 Settings → Actions → General → Workflow permissions 中
「Read and write permissions」被组织策略禁用（呈不可选状态），用自定义令牌替代默认 `GITHUB_TOKEN`：

1. GitHub 头像 → Settings → Developer settings → Personal access tokens → **Fine-grained tokens** → Generate new token；
2. Repository access 只选 `ttxz/AutoSlide`，Permissions → Repository permissions → **Contents: Read and write**；
3. 把生成的 token 存为仓库 Secret `GH_RELEASE_TOKEN`。工作流优先使用它，未配置时退回 `GITHUB_TOKEN`。

### 以后发版（一条命令）

```bash
# 改完版本号并打包验证后
git add -A && git commit -m "release: v1.0.25"
git tag -a v1.0.25 -m "v1.0.25-b125"
git push origin main && git push origin v1.0.25
```

之后无需手动操作；可在 GitHub Actions 页查看日志。补传历史版本：Actions → `Build, Release & Sync to Gitee` → Run workflow → 在下拉框选 `latest`（自动取仓库版本号最高的 tag）或指定已有 tag；新增 tag 后选 `latest` 即可，无需修改工作流。

### 设计说明

- **只同步当前 tag 的正式包**，不批量补历史版本，避免撞上 Gitee 单仓库 1 GB 附件配额（v1.0.28 起仅保留 `arm64-v8a`，release APK 约 25 MB，单附件上限 100 MB）。
- **幂等**：同名 Release 复用、同名同大小附件跳过，可安全重复运行；同步 tag 等待镜像刷新，避免 Release 指向不存在的 tag。
- **签名保护**：未配置签名 Secrets 时工作流直接失败，不会发出未签名包；构建后还会用 `apksigner` 校验证书 DN 为 `CN=TTXZ`。
- **解耦**：Gitee 镜像负责代码和 tag，Actions 负责 Release 元数据与 APK 附件，两边互不阻塞；`GITEE_TOKEN` 未配置时 GitHub Release 仍会照常发布，并打印跳过提示。
- **跨境上传提速**：v1.0.28 把 APK 从约 56 MB 瘦到约 25 MB（去掉模拟器与 32 位 OCR 库），同步脚本的等待/超时/重试也相应收紧。若仍遇到跨境链路不稳定，可在本机（国内网络）直接补传：下载 GitHub 对应 Release 的 APK，到 Gitee Release 页「上传附件」，或本机运行 `python3 .github/scripts/sync_gitee_release.py --repo ttxz/auto-slide --tag <tag> --apk <apk路径> --token <Gitee令牌>`。
- **彻底避免跨境大文件（可选）**：开通 Gitee Go 在国内流水线构建并调用官方 `release@gitee` 插件发版，APK 全程不出国内；代价是需在 Gitee 侧另配 Android 构建环境与签名变量。
