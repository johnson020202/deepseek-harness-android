# Android 能力桥：小米 15 Pro 验收
目标：2410DPN6CC / HyperOS。测试文件为用户自己选择的 Leica-R2.1.apk。此表是测试步骤，不是通过记录；不要用其他设备的结果填入。

## 在 DSH 终端使用

保持 DSH 在前台。运行以下命令时，先用系统选择器选中自己的 APK，再把返回的 `files[].handle` 复制到后续命令；它不是文件路径。

```sh
android-bridge device.info
android-bridge files.pick
android-bridge files.list
android-bridge fs.hash HANDLE
android-bridge pkg.parse HANDLE
android-bridge pkg.installApk HANDLE
android-bridge pkg.status SESSION_ID
```

`pkg.installSplits BASE_HANDLE SPLIT_HANDLE ...` 将基础 APK 和同一应用的 splits 写入**同一会话**，基础 APK 放首位。参数也可写作 `android-bridge pkg.parse --json '{"handle":"..."}'`。返回码：0 表示 RPC 调用成功（不等于安装成功），1 表示操作失败，2 表示用法、连接或协议错误。若交互式 shell 未载入命令函数，可使用 `node "$DSH_RUNTIME_ROOT/usr/bin/android-bridge" device.info`。

文件选择每次最多 16 个、合计 1.5 GiB；需要暂存空间和安装会话空间，大文件安装前先检查 `dataAvailableBytes`。重新选取、应用进程退出后不要复用旧句柄。解析返回 `parseState`，以 `null` 与 `exception` 区分两种失败。Android 13 及以上支持本桥的会话安装；首次按引导开启「安装未知应用」后重新执行命令。只有观察到系统回调 `status=0`（STATUS_SUCCESS）才表示成功。`unknown` 或空状态不是成功。

## 真机验收记录方法

| 步骤 | 在哪里做 | 通过条件与需保存的证据 |
| --- | --- | --- |
| 升级 | 安装前后分别查看应用版本，使用 Quiet 通道更新，不卸载 | 包名相同，签名证书摘要相同，版本递增。原有会话可打开，终端可执行命令。 |
| 确认身份 | 在 **DSH 应用自己的终端** 运行 `id`、`android-bridge device.info` | 保存原始输出。不要用 `adb shell id` 替代，不把其他手机的 UID 当成本机 UID。 |
| 授权文件 | 运行 `android-bridge files.pick`，在系统文件选择器选择下载目录中的 APK | 能获得选择结果。取消选择不得创建可用句柄；未选择的文件不能靠直接传路径读取。 |
| 检查源文件 | 使用选择结果对应的句柄调用 `fs.stat`、`fs.hash` | 大小与选中的文件一致；SHA-256 能与同一份文件的独立摘要对比。该项不授予整个 Download 目录的访问权限。 |
| 解析 | 对同一句柄调用 `pkg.parse` | 保存原始 JSON。若包管理器返回 null，单独记录“无 PackageInfo”，不能虚构异常或把 null 当作包损坏证据。 |
| 安装 | 在应用前台调用 `pkg.installApk`，阅读系统安装确认框，确认来源可信后手动继续 | 分别保存会话 ID、需确认状态以及最后状态和消息。仅拉起界面不算安装成功。若 APK 签名或系统包版本冲突，保留失败原因，不卸载系统相机。 |
| 回归 | 重开 Web UI，查看升级前的会话，在终端再次执行 `id` | 页面、会话及终端均正常；关闭应用后不应留下独立于应用运行的设备控制服务。 |

**发布范围**：用户选择文件后诊断，由 Android 系统确认安装。没有承诺任意外部路径可读、所有已装包可见、任意 Intent 或跨应用输入操作。不要为了过验收打开 root、移除系统相机或通过 ADB 代替用户确认安装。
