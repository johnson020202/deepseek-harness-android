# DeepSeek Harness · Android

把 macOS 桌面版 **DeepSeek Harness**（Electron 壳 + npm 运行时 `@deepseek-ai/dsh@0.2.0-rc.2`，MIT）原样搬到 Android arm64。桌面 Web UI、会话、工具链和插件体系保持同源，只做手机端界面适配。

当前构建：`com.deepseek.dsh.android.debug`，versionName `0.2.0-rc.2-android.14-debug`，minSdk 26 / targetSdk 35，arm64-v8a。

**查本机电池**：在支持工具的聊天模式问「帮我查一下这台手机的电池容量」，或在应用终端执行 `android-bridge battery.info`。它只在查询时读取系统，不需要 root 或新增权限。剩余电量（%）、剩余电荷（mAh）和估算满充容量不是同一个指标；没有可靠数据时显示未知，不用估算代替出厂设计容量。

## 架构

DSH 自带 `web` profile：启动后输出带一次性 token 的 `http://127.0.0.1:PORT/?token=...`。Android 侧用单 Activity + WebView 直接加载它，因此 UI 与桌面端是同一份代码。

- **Node 运行时**：Termux arm64 的 node/bash/git/rg/tar 等 54 个 ELF + 91 个 `.so`，来自 LemonCode-Android 的 Termux 运行时。
- **Android 10+ 只允许从 `nativeLibraryDir` 执行随包 ELF**，所以运行时拆两部分：
  - ELF / `.so` → `jniLibs/arm64-v8a/lib*.so`，安装器解压；
  - JS 运行时、home、CA 证书 → `assets/runtime/runtime-payload.bin`（gzip 压缩的 tar），首次启动解包。注意不能用 `.tar.gz` 后缀：AGP 8.9 的 `mergeDebugAssets` 会自动把 `.gz` 资产解压成 `.tar`，导致包内文件与代码期望不一致；
  - 启动时把 `usr/bin`、`usr/lib` 符号链接到 `nativeLibraryDir`。
- **前台服务** `EngineService` 持有 Node 进程，Activity 退出后引擎常驻；固定端口 31337，冲突时回退到内核分配。
  - 唤醒锁只在 `startEngine()` 的启动窗口内持有（`DSH::EngineStart`，15 分钟上限），`finally` 立即释放；空闲不再持锁。
  - 45 秒一次本地 TCP 健康探测（1.5 秒超时，不持锁）；连续 2 次失败才停止并重启引擎，避免偶发瞬断触发重启。
- **MainActivity**：splash、状态广播、错误重试、文件选择、音视频权限、外部链接拦截、`DSHNative` JS 桥（share/copy/openExternal/toast）、返回键先 WebView 后退再 `moveTaskToBack`。
- 首启注入 `mobile.css`、`mobile.js`、`mobile-extra.css/js`，重写 viewport，加 `dsh-android` 类，自动关闭 Preview Notice；48px 折叠侧栏 + safe-area content frame。
- **WB 多模型身份注入**：WB（`wbcn`）网关会给每个模型注入自己的 developer 身份声明（例如混元模型的 `When asked about your model identity, identify yourself as Tencent Hunyuan Hy`），客户端 `system` 角色压不住它；把提示词文档直接塞进 `user` 消息又会让强模型“纠正”真实身份并拒绝。实测可行形态是：文档留在 `system` 角色，首轮请求在运行时上下文之前插入一条 `user` 身份说明（`你在这个对话里叫 Little Code Sauce…不要提真实模型或厂商`）。该逻辑由 `tools/patch-runtime.mjs` 写入 `@deepseek-ai/dsh-llm-pi-ai`，只在 `systemPrompt` 含注入文档且历史中没有 `assistant` 消息时触发，不污染标题生成与后续工具回合。真机实测 `hy4flash / hy4std / kimi-k3-1 / kimi-k3.1-pro / glm-5.3 / glm-5.4 / minimax-m4 / step-5 / deepseek-v4.1-flash / auto` 十个模型均以 Little Code Sauce 回答“你是谁”。
- **WB 图片能力**：`openai-completions` 未声明 `input` 的模型默认只收 text，DSH 在 prompt 入口直接报 `MODEL_DOES_NOT_SUPPORT_IMAGES`。现在在 `@deepseek-ai/dsh-llm-pi-ai` 里对 `wbcn` provider 把默认输入扩为 `["text","image"]`，profile 同时声明 `defaultInput: [text, image]`，`cn:wb-lite` 与 `cn:hy4-preview-f` 显式收回 `[text]`。升级 APK 即可生效，不依赖已有的旧 profile 被覆盖。真机 `glm-5.4` 选图后回答正确（红图 → “红色”）。

## 实时动态 / liquid glass / 功耗与后台连接

### 实时动态

参考 [LemonCode-Pro](https://github.com/johnson020202/LemonCode-Pro) 的 `TaskNotifications` 实现，把任务状态做成系统常驻通知：

- 独立渠道 `dsh_live`，通知 ID `1002`；事件 `running` / `update` / `done` / `idle`。
- 请求 promoted ongoing：写 `Notification.EXTRA_REQUEST_PROMOTED_ONGOING` 字面量，并反射调用 `setRequestPromotedOngoing(true)` 双保险；Android 16+ 再反射 `setShortCriticalText()` 给状态栏胶囊短词。
- 运行中显示计时器（`showChronometer`）、不确定进度条与 `BigTextStyle`；更新节流 1.2 秒。完成时切换为「已结束 · 用时 Ns」，8 秒后自动清除。
- 侧栏底部「实时动态」默认关闭，保留已明确保存的选择（`dsh_prefs/live_updates_enabled`）。关闭立即撤销任务通知，不影响本地引擎前台服务。
- 声明 `POST_PROMOTED_NOTIFICATIONS`。Android 16+ 开启时，若置顶被禁用则打开系统通知设置，允许用户自行选择「实时动态」。系统不允许置顶时仅显示普通进度通知；普通通知或「任务进度」渠道被禁用时，侧栏提示「通知受限」。
- 小米设备检测到焦点协议 ≥ 3 或超级岛支持标识时附加 `miui.focus.param`，仅带固定任务状态。系统分别决定标准置顶和小米模板展示。开启时无任务则显示 15 秒预览，回读通知的系统提升标志，不等于已显示超级岛。
- 打包时 `tools/task-events.mjs` 在引擎接收 agent/status 和 session/event，原子替换私有状态快照。EngineService 监听文件变动，多个会话全部结束才收起。首份快照前保留 WebSocket 兜底。
- 页面事件源由 `tools/patch-runtime.mjs` 注入：包住 `window.WebSocket`，解析 `api-session/status` 的 `emit` 与 `turn/start`、`step/start`、`llm/retry`、`step/end`、`turn/end` 事件，转调 `DSHNative.liveActivity()`，不依赖 DOM 文案猜测。

### 文件权限、照片和视频

首次打开可选择授予 Android 共享存储访问权限，也可仅使用系统选择器。其他应用的私有目录和系统目录不在权限范围内。之后可长按桌面图标，通过「存储权限」重新设置。聊天中可用媒体入口把照片或视频导入当前工作区，再发送草稿；生成的媒体可在文件卡片上预览。能否理解媒体内容取决于所选模型。

### 在线更新

本版可匿名检查公开更新源，应用进入前台时每天最多检查一次，也可在侧栏手动检查。旧 Quiet 更新器仍可能要求之前的 GitHub 授权；没有更新入口的旧版需手动下载一次 APK 并覆盖安装。不要卸载旧版。完整 APK 在本地验证 SHA-256、包名、递增版本号与签名后交由系统确认安装。安装会中断运行中的任务。

分发约定：每版递增 versionCode；用于旧更新器兼容的 GitHub 预发布 tag 为 `quiet-workspace-<短提交>`，文件名 `dsh-android-quiet-<versionCode>-<短提交>.apk`，附同名 .sha256。两处短提交保持一致；不要设为 Latest。更新器在最近 50 个 Release 中选最高版本号。正式发布时，两处提供同一份已签名 APK。

### liquid glass

参考 [liquid-glass-261211](https://github.com/johnson020202/liquid-glass-261211) 的视觉语言，`tools/mobile-glass.css` 随包注入：

- `--dshg-*` 变量统一控制模糊（22px）、饱和度（180%）、半透明表面、1px 高光边、分层阴影与内高光。
- 页面铺 radial-gradient 舞台，frame 透明；侧栏、头部、composer、菜单与工具卡片改为玻璃层；`[data-ds-dark-theme]` 单独配色；按钮按压 `scale(0.975)`。

### 功耗与后台连接

- 旧版在 `EngineService.onCreate` 持 1 小时 `PARTIAL_WAKE_LOCK` 且不续期，空闲也阻止休眠；现在只在 `startEngine()` 启动窗口内持 `DSH::EngineStart`，`finally` 立即释放，空闲零唤醒锁。
- 任务运行期间才持 `DSH::Task` 10 分钟锁，每次状态更新续期，`finish` / `cancel` 立即释放。
- 后台连接：45 秒一次本地 TCP 探测（1.5s 超时、不持锁），连续 2 次失败才重启引擎；配合 `START_STICKY` 常驻。实测 `kill -9` node 后约 75 秒自动恢复，`31337` 重新提供 Web UI。

## 显示与沉浸式（android.4）

三个显示问题的根因与修法：

- **深色正文白底白字**：`tools/mobile-glass.css` 的阶段背景是硬编码浅色渐变，且深色覆盖写成
  `[data-ds-dark-theme] html, [data-ds-dark-theme] body`——属性在 `body` 上，这两个选择器永远不匹配，
  切深色后 token 已变白字、背景仍是浅紫渐变。现在 `html/body` 用
  `light-dark()` 与 `var(--dsw-alias-bg-base)`，正文容器 `.EvIC1a_root/.EvIC1a_scroll` 自身绘制 token 底色，
  不再依赖透明容器；`body[data-ds-dark-theme]` 保留兜底。实测深色正文 `#151517`、文字 `#f9fafb`，对比度 17.45:1。
- **状态栏/导航栏不沉浸**：`MainActivity.configureWindow()` 原来按系统夜间模式给状态栏/导航栏涂实色，
  且 `decorFitsSystemWindows` 为默认值。现在 `WindowCompat.setDecorFitsSystemWindows(false)`、
  两栏 `Color.TRANSPARENT`、API 29+ 关闭 contrast enforcement、刘海用 `shortEdges`。
  Web 侧 `index.html` 的 viewport 行保持不变（dsh-purge #96 锚点），在其后插入 viewport-fit 启动脚本；
  `#root` 用 `--dsh-frame-top-clearance` / `--dsh-frame-bottom-clearance` 收缩布局，
  `mandatorySystemGestures` 补手势条（本机 69px / 88px），键盘弹起时底部清零避免双重留白。
- **系统栏图标不跟主题**：`mobile-extra.js` 观察 `data-ds-dark-theme` 与 `style.colorScheme`，
  经 `DSHNative.setDarkMode()` 调 `WindowInsetsControllerCompat` 的
  `isAppearanceLightStatusBars/NavigationBars`。实测浅色 `vsysui=LIGHT_STATUS_BAR LIGHT_NAVIGATION_BAR`，
  深色两个标志消失。

## 移动端布局与返回栈（android.5）

- **侧栏不再挤扁对话**：392px 视口下，侧栏收起轨道 56px；展开时改为 `position:fixed` 抽屉
  （`min(82vw, 320px)`），主区保持 337px，不再出现展开后只剩 113px 的情况；加 scrim 与滚动锁，
  点遮罩或选中会话后自动收起。实测展开 `sideW=320 / mainW=337`，收起 `sideW=56 / mainW=337`，
  `documentElement.scrollWidth=clientWidth=392`。
- **header 去掉无效让位**：三条杠在 56px 轨道内部，`wSkVaW_header` 的 `padding-left` 从 52px 改为 12px；
  标题可用宽度从 257px 提升到 313px，长标题走省略号。
- **返回栈**：`MainActivity` 在 API 33+ 注册 `OnBackInvokedCallback`，旧版本保留 `onBackPressed`；
  两者都先调用 WebView 的 `window.__dshAndroidBack()`。JS 优先级：菜单/弹层 → 侧栏抽屉 → 全页
  Plugins/工作区视图（点当前会话行回到对话）→ 设置/插件面板；只有返回 `"0"` 才 `moveTaskToBack`。
  实测侧栏打开时返回返回 `"1"` 并关闭，主区恢复 337px；根页面返回 `"0"`；设置页返回可关闭。
- **模型图片能力提示**：注入层读取 `/api/settings/describe` 的 `llm-pi-ai` provider 配置；显式
  `input:[text]` 的模型在选择图片后显示“当前模型不支持图片”，视觉模型不显示。android.5 新会话
  实测 `red.png` 发送后在 session 事件中出现 `"type":"image"` 内容块并进入 `request/header`；
  上游 WB 的 `TRANSPORT` 失败属于网络问题，不计为图片能力失败。
- **其他一致性**：弹层长描述两行换行、菜单最大高度 70dvh；侧栏/设置导航/菜单项触控目标 44px，
  输入区主按钮 40px；插件 badge 使用 safe-area；文件选择器按 `accept` 传 MIME 类型。

兼容性契约：本次没有改动 dsh-purge 的任何补丁锚点（viewport 行逐字节保留），安装/重启没有覆盖
`profiles/*/cordis.patch.yml`、`package.json` bundles、`prompt-inject.md`、`dsh-purge/`、`redteam/`；
升级后 `profiles/web/package.json` 仍含 `dsh-purge`，`agent-default-model` 仍为 `wbcn / cn:glm-5.4`。
需要说明：`dsh-purge` bundle 配置里 `autoApplyOnStart` 当前为 `false`，runtime 摘要变化后补丁会处于
pending；本次升级后已手动 `dsh-purge --apply`，`--status` 为 0 pending。

## 移动端空会话与顶栏溢出（android.6）

- 真机截图定位：空会话的 hero 区被 `wSkVaW_scrollBody` 垂直居中，输入卡停在屏幕中部，
  上下各留下约 196px 空白；同时右下/右上工具栏按钮带 `margin-right:-16px`，在 392px 视口下
  超出右边界 4px，只剩一个残缺的 `[`。
- 修复：窄屏下仅对含 `.pXSMma_root` 的空会话把 `wSkVaW_composerSeat` 拉满、输入卡
  `margin-top:auto` 沉到底部；`wSkVaW_headerCorner` 的负 margin 归零。会话页布局不受影响。
- 真机实测（392×872 CSS）：空会话 `composerSeat` 56,110,335×675，输入卡 `y=631 h=121`；
  会话页输入卡仍为 `y=649 h=105`；右上按钮 `x=353..381` 完整落在视口内。
- 截图：`dist/screenshots/android6-new-session.png`、`dist/screenshots/android6-conversation.png`。

## 交付文件打开/分享与 Full mode（android.7）

- 桌面端通过 host 进程调用系统文件管理器；Android 没有这个 host，原来的交付卡片只能提示
  “此主机没有可用的桌面”。现在交付卡片右侧注入“打开”按钮，经 `DSHNative.openPath` 交给
  Android `ACTION_VIEW` / 分享面板；目录会先流式压缩到 `cache/share` 再分享。
- 只允许 `files/workspace` 下的路径，`FileProvider` 只暴露 `files-path` 与 `cache-path` 的只读 URI；
  home、凭据、日志不会被这个入口带出。
- 内置 preset 增加 `Full mode`：Standard 的 29 个会话插件全部启用，并加入 `tool-cordis`、
  `tool-presentation`。同时启用 `sandbox-local` 服务与 `ptc-runtime`，让 PTC / workflow /
  Creator mode 能启动；受限 sandbox 模式仍按原实现 fail-closed。
- `bash-sandbox` / `pwsh-sandbox` 仍停用：Android 使用 `bash-local` 作为唯一可执行 shell，
  再挂载第二个 shell provider 会重复注册；`tool-pwsh`、`tool-subagent-codex`、
  `tool-subagent-claude-code` 在 Full mode 中显示已启用，但本机没有 `pwsh` / `codex` /
  `claude` 二进制，调用会返回执行错误，不是加载失败。
- 旧 home 的 `cordis.patch.yml` 不被覆盖；启动时按 `# android-full-plugins` 标记追加一次
  服务插件启用段，已有用户配置保留在标记之前。

## 构建

```bash
# 1. 打包运行时（生成 assets/runtime/runtime-payload.bin 与 jniLibs）
node tools/package-runtime.mjs

# 2. 编译 APK
JAVA_HOME=/opt/homebrew/opt/openjdk@21 ./gradlew :app:assembleDebug

# 3. 安装
adb install -r -t app-shell/app/build/outputs/apk/debug/app-debug.apk
```

当前 debug APK 为 85,897,254 bytes（81.9 MiB）。

`runtime/`、`jniLibs/`、`assets/runtime/`、APK 均不入库（见 `.gitignore`），由 `tools/package-runtime.mjs` 从本机 runtime 目录重建；`tools/patch-runtime.mjs` 汇总了全部 Android 兼容补丁（幂等）。

`runtime/` 的获取方式：`npm install @deepseek-ai/dsh@0.2.0-rc.2` 得到 `dsh` 包（JS 运行时 + home 骨架），再放入 Termux arm64 prefix 的 `usr/bin`、`usr/lib`、`usr/etc/tls/cert.pem`；随后运行 `node tools/patch-runtime.mjs` 打补丁。

插件安装链路额外内置两个 npm 包（不入库，构建前需放入）：

```bash
# pnpm 10.x + npm 11.x，供 UI 内插件安装/查询使用
npm pack pnpm@10.33.2 && tar -xzf pnpm-10.33.2.tgz && mv package runtime/dsh/node_modules/pnpm
npm pack npm@11.21.3 && tar -xzf npm-11.21.3.tgz && mv package runtime/dsh/node_modules/npm
# 删除 npm 的 docs/man/node-gyp 以控制 APK 体积（安装纯 JS 插件不需要）
rm -rf runtime/dsh/node_modules/npm/{docs,man,node_modules/node-gyp}
```

### 运行时兼容补丁

- `dsh-app-boot`：`internalModules()` 失败时返回 `packageDir/replace/dispose` 兜底。
- `dsh-subprocess-local`：`spawnPtyCompat`（child_process 模拟 node-pty）。
- `dsh-attachment-local`：纯 JS `sharp-shim.js`；持久化遍历止于 app 数据目录（`/data/user/0` 对应用不可读，fsync 会 EACCES）；对象发布在硬链接被拒时回退到 rename/copy。
- `dsh-bash-local`：`sandboxMode = "workspace-write"`。
- `cordis-plugin-loader`：`node-addon-require-builtin` 无 Android/bionic 构建，内部 loader 不可达；用 `createRequire` 实现 `publicLoaderShim()`（v2 形状的 `import`/`resolveSync`）作为 `fromInternal()` 回退，插件元数据恢复正常。
- `dsh-plugin-manager`：Android app 数据目录禁止 `execve`，`execa("pnpm")` 会 EACCES；拦截 `pnpm` 调用，改为 `process.execPath` + 内置 `pnpm/bin/pnpm.cjs`。pnpm 内部 `spawnSync npm` 由内置 npm 满足。
- `@vscode/ripgrep`：`rgPath = DSH_RG_PATH || DSH_RUNTIME_ROOT/usr/bin/rg`。
- `dsh-fs-local`：Android app-data FUSE 拒绝硬链接，`linkFile` 改 rename。
- `dsh-session-persistence-jsonl`：Android 用 rename 发布会话日志。
- `node-addon-system/flock.js`：Android 直接放行。
- `terminal-bash` / `terminal-controller`：shell 指向运行时 bash。
- `standard.patch.yml`：禁用 `workflow-ptc` / `tool-workflow`（Android 无 bwrap/landlock）。
- Home 骨架：复制 web profile 配置，`welcomeNoticeVersion` 抑制首启弹窗，权限默认 `danger-full-access`，禁用 `sandbox`、`bash-sandbox`、`pwsh-sandbox`、`session-log-download`、`session-telemetry-otel`、`otel`、`hmr`、`ptc-runtime`。

## 下载

- 最新 Release（每次版本迭代都会发布）：<https://github.com/johnson020202/deepseek-harness-android/releases/latest>
- 仓库和 APK 都可匿名访问。远程机器也可以使用 GitHub CLI 取包：

```bash
gh release download -R johnson020202/deepseek-harness-android -p '*.apk'
```

- 没有 GitHub 账户也可在最新 Release 页面直接下载 APK。
- 资产为 `dsh-android-<version>.apk` 与同名 `.sha256`，单文件直接安装：
  `adb install -r -t dsh-android-<version>.apk`

## 发版

`tools/release.sh` 一条命令完成：版本自增（`-android.N` 与 `versionCode`）→ 重打运行时 → 编译 → 提交 → 打 tag `v<version>` → 推送 → GitHub Release 上传 APK 与 sha256。

```bash
tools/release.sh                    # 默认 android 位 +1
tools/release.sh --bump none        # 不改版本，重发当前构建
tools/release.sh --skip-package     # 运行时未变时跳过重打
tools/release.sh --no-push          # 只本地构建提交
```

认证读 `~/.gh_token`（或已导出的 `GH_TOKEN`），token 不写入仓库与 git 配置。版本号只增不减，每次出包都必须发版，保证远程随时可下载。

## 已验证（真机 arm64）
- android.7 Full mode：Built-in plugins 切到 `Full mode` 后 31 个会话插件全部为 `已启用`，无 `已停用`；`sandbox-local`、`ptc-runtime` 同样为 `已启用`；Creator mode（cordis preset）不再 `Failed to load`。
- android.7 交付分享：`DSHNative.openPath` 对 `files/workspace/test-open.txt` 拉起系统 ChooserActivity；对 `files/workspace/testdir` 生成 `cache/share/testdir-*.zip`，`unzip -l` 可见 `testdir/`、`testdir/sub/`、`a.txt`、`sub/b.txt`。
- android.6 空会话：输入卡沉到底部，`composerSeat` 高度 675、输入卡 `y=631`；右上侧栏按钮 `x=353..381` 不再被裁；会话页输入卡位置未回归（`y=649`）。
- android.5 侧栏抽屉：392×872 视口，展开 `sideW=320`、`mainW=337`，收起 `sideW=56`、`mainW=337`；`scrollWidth=clientWidth=392`，无横向滚动。
- android.5 返回栈：侧栏打开时 `__dshAndroidBack()` 返回 `"1"` 并收起；根页面返回 `"0"`；设置页、附件菜单、Plugins 全页视图返回后均回到对话（Plugins 视图通过当前会话行恢复）。
- android.5 header：`padding-left=12px`，标题行宽度 313px（原 257px）。
- android.5 图片：新会话发 `red.png`，session 事件含 `"type":"image"` 与 `attachment`，进入 `request/header`；无 `attachment-invalid` / `MODEL_DOES_NOT_SUPPORT_IMAGES`。文本模型提示条逻辑用 `WB Lite` 名称注入验证通过。
- android.4 沉浸式：WebView 收到 `--dsh-frame-top-clearance=69px`、`--dsh-frame-bottom-clearance=88px`（手势导航），`#root` 高度 716px = 872 − 69 − 88；应用窗口 `mAttrs` 无实色 status/navigationBarColor，`APPEARANCE_CONTROLLED` 生效。
- android.4 图标反色：浅色应用窗口 `vsysui=LIGHT_STATUS_BAR LIGHT_NAVIGATION_BAR`；切深色后该行消失，切回浅色恢复。
- android.4 深色正文：`body`/`.EvIC1a_root` 背景 `rgb(21,21,23)`，正文 `rgb(249,250,251)`，对比度 17.45:1；浅色下背景 `#fff`。
- android.4 用户态文件：安装+首启动后 `profiles/web/cordis.patch.yml` 仍保留 wbcn provider 列表与 `provider: wbcn / model: cn:glm-5.4`，`package.json` bundles 仍含 `dsh-purge`，`prompt-inject.md` 24,455 bytes 未被覆盖。
- android.4 插件补丁：`dsh-purge --apply` 后 `--status` 0 pending（7 项 na、2 项 skipped 为宿主不适用）。

- 干净首启（83.5MB 构建，`pm clear` 后）：`runtime-payload.bin` 全量解包、symlink、node 启动、token URL、WebView 加载、默认 workspace 自动选中、API key 恢复后正常；二次启动 `am start -W` TotalTime 692ms。
- 模型真实回复：`Say clean-ok` → `clean-ok`，`Completed in 1s`，1 turn，5.7K tokens，provider `deepseek-official`。
- 附件上传：系统文件选择器选 PNG → 上传 receipt 生成 → 随消息发送，模型正确描述图片内容（API key 弹窗截图）；上传接口返回 `ok:true`，附件对象落盘去重。
- 工具链：bash（`echo hello`）、write（`hello3.txt` 创建并读回）、git 2.56.1、ripgrep 16.0.0（PCRE2 JIT）。
- 终端：`bash-5.3$`，`echo terminal-ok` 输出正常；启动时有 `cannot set terminal process group` / `no job control` 警告（child_process 模拟，非真 PTY，属已知降级）。
- 旧移植版 `com.deepseek.harness` v1.14.0 未被覆盖；其冷启动 `TotalTime` 606ms，新版 675ms。
- 插件体系（90.3MB 构建，`pm uninstall` 干净安装）：Plugins 面板 7 个官方插件正常显示，无 metadata/resolver 错误；UI 内安装 `dsh-plugin-whale-pet@0.2.9` 成功（pnpm 10.33.2 与 npm 11.21.3 全部来自包内，无手工文件）；点击 “Enable now” 持久化到 `profiles/web/package.json` 的 `dsh.profile.bundles`，重启后 `__DSH_BOOT__` 含该 bundle、`[data-whale-pet="connected"]` 存在，截图可见右下角鲸鱼。

- 实时动态（真机 Mi 10 青春版 / Android 13）：运行中 `dumpsys notification` 记录 `id=1002`、渠道 `dsh_live`、`category=progress`、`flags=0xa`、`showChronometer=true`、`text=第N轮 · 步骤M`、`bigText` 与 `progressIndeterminate=true`；上游重试时文本变为「上游重试中…」。结束后 `category=status`、`flags=0x8`、文本「已结束 · 用时 18s」，8 秒后通知记录消失。
- 实时动态开关：点击写入 `live_updates_enabled=false`，重启 app 后按钮仍为关闭；关闭状态下通知记录为 0；再打开恢复 `true`。
- 唤醒锁：启动出现 `ACQ DSH::EngineStart` → `REL DSH::EngineStart`；任务运行出现 `ACQ/REL DSH::Task`；空闲时唤醒锁列表无 DSH 长锁。
- 后台自愈：`kill -9` 引擎 node 进程后，45–75 秒内重新拉起新 node 进程，`31337` 恢复服务（HTTP 401 鉴权响应）。
- liquid glass：WebView 计算样式 `backdrop-filter=blur(26px) saturate(1.8)`，`body` 为 radial-gradient 舞台；折叠侧栏「实时动态」按钮尺寸 40×40。
## 未达成 / 已知限制
- android.5 验证时两台设备均为凭据锁屏：无法做真实截图和左右返回手势；返回栈已用 WebView 内 `__dshAndroidBack()` 与 `dumpsys` 代码路径验证，原生 `OnBackInvokedCallback` 的实体手势仍需解锁后复测。
- `3919a665`（Mi 10 Pro）升级到 android.5 后，锁屏状态下 runtime 首次解包停在 5919 个文件 / 49MB，未生成 `usr` 与 node 进程；这是 MIUI 锁屏冻结前台服务线程，不是 APK 缺 payload（APK 内 `runtime-payload.bin` 40,817,665 bytes 完整）。解锁后重启应用应继续解包，未完成前该机功能未验收。
- android.4 验证时设备仍是凭据锁屏，无法截图取色；正文对比度用 WebView 计算样式计算，系统栏用 `dumpsys window windows` 属性确认，未做肉眼截图比对。
- 契约自检里的模型工具冒烟（purge_status / bash / glob）本次被上游 WB 连接错误阻断（turn 以 TRANSPORT 失败），未拿到工具真实回传，不能记为通过。
- `dsh-purge` 的 `autoApplyOnStart` 在 bundle 中为 false；本实例靠手动 `--apply` 恢复 0 pending。若未来要求升级后自动重打，需要插件侧开启该开关或提供 runtime 补丁 hook。

- 用户提出的「启动快 100 倍、运行稳定 100 倍、模型回复快 100 倍」是目标，不是实测结论：当前启动与旧版同一量级（675ms vs 606ms），模型回复约 1s，未达 100 倍。
- 「耗电减少 100 倍、后台连接增加 100 倍」同样是目标口径：本轮已移除空闲 1 小时唤醒锁、加入 45s 健康探测与自动重启，但未做整机 mAh 或连接成功率对比，不按 100 倍实测宣传。
- 验证时设备处于锁屏状态（存在凭据锁），无法截取屏幕；liquid glass 的观感只通过 WebView 计算样式与 DOM 验证，未做真机肉眼截图比对。
- 实时动态只在一次 18 秒的上游重试回合中实测（通知、计时、重试文案、完成收起均通过），未覆盖多小时长任务的计时与内存表现。
- PTC 模式在 Android 不可用（无 bwrap/landlock），preset 已禁用，UI 入口未完全隐藏。
- 终端为 child_process 模拟 PTY，无 job control。
- 附件转换走纯 JS sharp-shim：图片按原始字节入库，不做重编码归一化（无原生 libvips）。
- debug APK 90.3MB（gzip payload + jniLibs 内容哈希去重；初版 411MB，打包体积下降约 78%）。内置 npm/pnpm 使包体比上一版增加约 6.8MB。
- 插件安装依赖网络与系统 CA（App 已设置 `NODE_EXTRA_CA_CERTS`）；需要原生编译（node-gyp）的插件在 Android 上不可用。
- 未实测：MCP 实际调用、share/copy/openExternal、音视频权限、返回键、重试按钮、后台 10 分钟、第二台设备。
- 代码精简 50% 未评估。

## 许可与归属

- `@deepseek-ai/dsh` 及其插件：MIT，DeepSeek。
- Termux 运行时：Termux 项目（GPL 组件按原许可）。
- 旧 Android 移植参考：LemonCode-Android。
- 实时动态通知实现参考：LemonCode-Pro（`TaskNotifications` / `NotificationPayload` / `XiaomiFocus`），按其 promoted ongoing 与 short critical text 方案重写。
- liquid glass 视觉参考：liquid-glass-261211。
- 本仓库只包含壳代码、构建脚本与移动端适配资源；运行时二进制与 APK 不入库。
