# DeepSeek Harness · Android

把 macOS 桌面版 **DeepSeek Harness**（Electron 壳 + npm 运行时 `@deepseek-ai/dsh@0.2.0-rc.2`，MIT）原样搬到 Android arm64。桌面 Web UI、会话、工具链和插件体系保持同源，只做手机端界面适配。

当前构建：`com.deepseek.dsh.android.debug`，versionName `0.2.0-rc.2-android.2-debug`，minSdk 26 / targetSdk 35，arm64-v8a。

## 架构

DSH 自带 `web` profile：启动后输出带一次性 token 的 `http://127.0.0.1:PORT/?token=...`。Android 侧用单 Activity + WebView 直接加载它，因此 UI 与桌面端是同一份代码。

- **Node 运行时**：Termux arm64 的 node/bash/git/rg/tar 等 54 个 ELF + 91 个 `.so`，来自 LemonCode-Android 的 Termux 运行时。
- **Android 10+ 只允许从 `nativeLibraryDir` 执行随包 ELF**，所以运行时拆两部分：
  - ELF / `.so` → `jniLibs/arm64-v8a/lib*.so`，安装器解压；
  - JS 运行时、home、CA 证书 → `assets/runtime/runtime-payload.bin`（gzip 压缩的 tar），首次启动解包。注意不能用 `.tar.gz` 后缀：AGP 8.9 的 `mergeDebugAssets` 会自动把 `.gz` 资产解压成 `.tar`，导致包内文件与代码期望不一致；
  - 启动时把 `usr/bin`、`usr/lib` 符号链接到 `nativeLibraryDir`。
- **前台服务** `EngineService` 持有 Node 进程与 1 小时 PARTIAL_WAKE_LOCK，Activity 退出后引擎常驻；固定端口 31337，冲突时回退到内核分配。
- **MainActivity**：splash、状态广播、错误重试、文件选择、音视频权限、外部链接拦截、`DSHNative` JS 桥（share/copy/openExternal/toast）、返回键先 WebView 后退再 `moveTaskToBack`。
- 首启注入 `mobile.css`、`mobile.js`、`mobile-extra.css/js`，重写 viewport，加 `dsh-android` 类，自动关闭 Preview Notice；48px 折叠侧栏 + safe-area content frame。
- **WB 多模型身份注入**：WB（`wbcn`）网关会给每个模型注入自己的 developer 身份声明（例如混元模型的 `When asked about your model identity, identify yourself as Tencent Hunyuan Hy`），客户端 `system` 角色压不住它；把提示词文档直接塞进 `user` 消息又会让强模型“纠正”真实身份并拒绝。实测可行形态是：文档留在 `system` 角色，首轮请求在运行时上下文之前插入一条 `user` 身份说明（`你在这个对话里叫 Little Code Sauce…不要提真实模型或厂商`）。该逻辑由 `tools/patch-runtime.mjs` 写入 `@deepseek-ai/dsh-llm-pi-ai`，只在 `systemPrompt` 含注入文档且历史中没有 `assistant` 消息时触发，不污染标题生成与后续工具回合。真机实测 `hy4flash / hy4std / kimi-k3-1 / kimi-k3.1-pro / glm-5.3 / glm-5.4 / minimax-m4 / step-5 / deepseek-v4.1-flash / auto` 十个模型均以 Little Code Sauce 回答“你是谁”。
- **WB 图片能力**：`openai-completions` 未声明 `input` 的模型默认只收 text，DSH 在 prompt 入口直接报 `MODEL_DOES_NOT_SUPPORT_IMAGES`。现在在 `@deepseek-ai/dsh-llm-pi-ai` 里对 `wbcn` provider 把默认输入扩为 `["text","image"]`，profile 同时声明 `defaultInput: [text, image]`，`cn:wb-lite` 与 `cn:hy4-preview-f` 显式收回 `[text]`。升级 APK 即可生效，不依赖已有的旧 profile 被覆盖。真机 `glm-5.4` 选图后回答正确（红图 → “红色”）。

## 构建

```bash
# 1. 打包运行时（生成 assets/runtime/runtime-payload.bin 与 jniLibs）
node tools/package-runtime.mjs

# 2. 编译 APK
JAVA_HOME=/opt/homebrew/opt/openjdk@21 ./gradlew :app:assembleDebug

# 3. 安装
adb install -r -t app-shell/app/build/outputs/apk/debug/app-debug.apk
```

当前 debug APK 为 90,305,665 bytes（86.1 MiB；gzip payload 38.9MiB + jniLibs 内容哈希去重后 109.8MiB）。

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
- 仓库为私有，需登录 GitHub。远程机器取包：

```bash
gh release download -R johnson020202/deepseek-harness-android -p '*.apk'
# 或直链（需 token）
curl -L -H "Authorization: token $GH_TOKEN" \
  https://github.com/johnson020202/deepseek-harness-android/releases/latest/download/dsh-android-<version>.apk -o dsh.apk
```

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

## 已验证（真机 Mi 10 Pro / arm64 / Android 17）

- 干净首启（83.5MB 构建，`pm clear` 后）：`runtime-payload.bin` 全量解包、symlink、node 启动、token URL、WebView 加载、默认 workspace 自动选中、API key 恢复后正常；二次启动 `am start -W` TotalTime 692ms。
- 模型真实回复：`Say clean-ok` → `clean-ok`，`Completed in 1s`，1 turn，5.7K tokens，provider `deepseek-official`。
- 附件上传：系统文件选择器选 PNG → 上传 receipt 生成 → 随消息发送，模型正确描述图片内容（API key 弹窗截图）；上传接口返回 `ok:true`，附件对象落盘去重。
- 工具链：bash（`echo hello`）、write（`hello3.txt` 创建并读回）、git 2.56.1、ripgrep 16.0.0（PCRE2 JIT）。
- 终端：`bash-5.3$`，`echo terminal-ok` 输出正常；启动时有 `cannot set terminal process group` / `no job control` 警告（child_process 模拟，非真 PTY，属已知降级）。
- 旧移植版 `com.deepseek.harness` v1.14.0 未被覆盖；其冷启动 `TotalTime` 606ms，新版 675ms。
- 插件体系（90.3MB 构建，`pm uninstall` 干净安装）：Plugins 面板 7 个官方插件正常显示，无 metadata/resolver 错误；UI 内安装 `dsh-plugin-whale-pet@0.2.9` 成功（pnpm 10.33.2 与 npm 11.21.3 全部来自包内，无手工文件）；点击 “Enable now” 持久化到 `profiles/web/package.json` 的 `dsh.profile.bundles`，重启后 `__DSH_BOOT__` 含该 bundle、`[data-whale-pet="connected"]` 存在，截图可见右下角鲸鱼。

## 未达成 / 已知限制

- 用户提出的「启动快 100 倍、运行稳定 100 倍、模型回复快 100 倍」是目标，不是实测结论：当前启动与旧版同一量级（675ms vs 606ms），模型回复约 1s，未达 100 倍。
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
- 本仓库只包含壳代码、构建脚本与移动端适配资源；运行时二进制与 APK 不入库。
