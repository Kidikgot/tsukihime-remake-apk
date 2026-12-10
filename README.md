# 月姬 · 重制版（全年龄一体式直装 Android APK 工程）

本工程将 [`heruixii/tsukihime-remake-web-all-ages`](https://github.com/heruixii/tsukihime-remake-web-all-ages)（`v1.9.5-Portable.zip`，1.31 GB）打包为**单个一体式直装 Android `.apk`（装完即玩、100% 离线、无需额外放数据包）**，并针对 Android WebView 深度适配了**存档无损继承、双向导入/导出与切后台自动防丢档备份**。

---

## 一、核心适配亮点

1. **一体式零拷贝离线引擎 (`SpaAssetServer.kt`)**
   - 所有音频（`.opus` / `.m4a` / `.mp3`）、高清立绘/CG（`.webp` / `.png` / `.jpg`）及 WebAssembly 解码器（`.wasm`）在 APK 内以非二次压缩方式（`noCompress`）存储，直接走 `AssetFileDescriptor` 零拷贝流式读取并完整支持 **HTTP 206 Range** 请求与 **SPA History 路由 (`wouter`) 回退**。
   - 覆盖 `aapt2` 默认忽略下划线目录的规则，确保所有游戏资源 100% 完整打入 APK。
   - 默认横屏全屏沉浸（隐藏状态栏/导航栏）、锁定 `textZoom = 100` 防止系统大字体破坏对话框排版、开启 `mediaPlaybackRequiresUserGesture = false` 实现角色语音与 BGM 自动连播、屏幕常亮防息屏。

2. **100% 存档无损继承与防丢档 (`SaveBridge.kt` & `MainActivity.kt`)**
   - **游戏内「导入数据」原生打通**：修复 Android WebView 默认无法点击 `<input type="file">` 及无法点选 `.thfull` / `.thweb` 自定义后缀的问题。
   - **游戏内「导出数据」原生打通**：在页面第 0 毫秒拦截 `Blob URL` + `<a download="...thfull">`，调用 Android 系统文件保存器将 `.thfull` / `.thweb` 导出到手机 `Download` 等任意目录（同时在应用专属 `exports/` 目录自动保留副本）。
   - **PWA `window.launchQueue` 原生桥接**：支持直接在手机文件管理器中点选 `.thfull` 文件并用本应用打开导入，也可在游戏内随时按**手机返回手势/返回键**呼出快捷菜单一键导入/导出全量快照。
   - **切后台自动备份 + 永久固定签名**：每次切入后台自动落盘备份全量 `localStorage`；GitHub Actions 首次构建自动生成并保存固定签名证书 `app/release-signing.jks`，后续更新版本直接**覆盖安装即可保留全部存档**。

---

## 二、零本地环境获取 `.apk` 步骤（无需安装 Node.js / JDK / Android SDK / Git）

### 第 1 步：把本工程上传到你的 GitHub 仓库（二选一）

#### 方法 A：双击脚本一键上传（最推荐，自动包含隐藏的 `.github` 编译流水线）
1. 在 GitHub 网页右上角点 `+` -> **New repository**，创建一个空仓库（例如命名为 `tsukihime-apk`，**Private 私有**或 **Public 公开**均可，私有仓库同样免费支持 Actions 和 Releases）。
2. 打开 GitHub **Settings** -> 最底部 **Developer settings** -> **Personal access tokens** -> **Tokens (classic)** -> **Generate new token (classic)**，勾选 **`repo`** 和 **`workflow`** 两项权限，生成并复制 `ghp_...` 开头的 Token。
3. 双击本目录下的 **`双击一键上传到GitHub.bat`**，按提示填入用户名、仓库名和 Token，10 秒即可自动上传完毕并触发云端打包！

#### 方法 B：GitHub 网页直接上传
1. 在新建的空仓库页面点击 **`uploading an existing file`**。
2. 将本目录下的 `app`、`gradle.properties`、`build.gradle.kts`、`settings.gradle.kts`、`.gitignore`、`README.md` 拖入上传框提交。
3. 再点击仓库顶部的 **`Actions`** -> **`set up a workflow yourself`**，将本目录 `.github/workflows/build-apk.yml` 的内容粘贴进去，文件名填 `build-apk.yml` 并点击 **`Commit changes`**。

### 第 2 步：等待云端自动打包并下载直装 `.apk`
1. 打开你仓库顶部的 **`Actions`** 标签页，可以看到 **`Build All-in-One Tsukihime APK`** 正在运行（云端会自动下载 1.31 GB 的 `v1.9.5-Portable.zip` 并编译签名，全程约 **5 ~ 10 分钟**）。
2. 变成绿色勾号 `✔` 后，点击你仓库首页右侧的 **`Releases`**（发行版），即可直接下载 **`Tsukihime-Remaster-AllAges-v1.9.5.apk`**（约 1.35 GB）到安卓手机安装游玩！

---

## 三、如何把已有存档继承到 APK 中？

1. **从旧网页版或电脑离线版导出存档**：
   打开你之前游玩的网页版或电脑版，进入 **「设置 (Config) → 高级 (Advanced) → 导出数据 (Export Data)」**，会下载得到一个 `.thfull` 文件（包含所有路线进度、存档槽位、好感度、流程图与重制版设置；单档则为 `.thweb`）。
2. **传到安卓手机并导入（任选一种方式）**：
   - **方式 1（推荐）**：打开手机上装好的 **月姬 · 重制版** App -> 进入 **「设置 → 高级 → 导入数据」** -> 在弹出的系统文件选择器里选中刚才传到手机的 `.thfull`（或 `.thweb`）文件，即可无损继承全部进度！
   - **方式 2**：在游戏主界面按一下手机的**返回键 / 返回手势** -> 在弹出的菜单中点击 **「导入外部存档 (.thfull / 全量快照)」** 选择文件。
   - **方式 3**：直接在手机文件管理器里点击 `.thfull` 文件 -> 选择使用 **「月姬 · 重制版」** 打开，确认弹窗即可导入。
