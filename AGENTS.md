# 仓库约定

- 任何可安装的改动完成后，必须发版：`tools/release.sh` 递增版本（`-android.N` + `versionCode`）、构建、推送 main 与 tag `v<versionName>`、创建 GitHub Release 并上传 `dsh-android-<version>.apk` 与 `.sha256`。远程机器只依赖 Release 下载安装。
- 版本号只增不减；同一版本不重复发 Release。
- APK、`runtime/`、`jniLibs/`、`dist/`、凭据与 token 一律不入库。认证只从 `~/.gh_token` 或 `GH_TOKEN` 读取，不写入 git 配置或命令行参数。
- `release.sh` 固定 clean 构建：AGP 增量打包遇到大文件增删会在 APK 里留下空洞（逻辑体积翻倍）。
