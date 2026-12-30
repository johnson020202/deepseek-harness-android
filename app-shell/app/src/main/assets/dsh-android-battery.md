---
name: android-battery
description: 查看这台 Android 手机的电池容量、电量百分比、剩余 mAh 或估算满充容量。Read live battery capacity and charge for this phone.
---

用户询问本机电池时，用 Bash 执行 `android-bridge battery.info`。如果 shell 没有载入这个命令，执行 `node "$DSH_RUNTIME_ROOT/usr/bin/android-bridge" battery.info`。不要用型号查表代替实测。

只引用这次成功查询的结果。区分电量百分比、剩余电荷（mAh）、估算满充容量和出厂设计容量；不要把估算说成额定容量或健康度。null 表示没有可靠读数，不是零。若命令失败，说明无法读取，不猜测数值。
