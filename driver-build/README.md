# driver-build — 自编译打印驱动

cPrint 内置的原生驱动（`app/src/main/assets/driver/packs/`）全部从上游
开源源码自行交叉编译，不再使用任何第三方预编译二进制。本目录保存
fetch / build 脚本、我们维护的兼容层和补丁，任何人都可以复现打包产物
（GPL 合规的对应源码）。

| 驱动 | 上游 | 版本 | 许可证 | 覆盖机型 |
|------|------|------|--------|----------|
| brlaser | Debian pool `brlaser_6.2.8.orig.tar.gz` | 6.2 | GPL-2.0+ | Brother 单色激光（约 40 款） |
| splix | `github.com/OpenPrinting/splix` @ `5e1d28fd` | 2.0.0 | GPL-2.0+ | Samsung/Dell/Xerox/HP GDI 激光（109 款） |
| escpr | 待做（Debian pool / AOSP `external/epson-inkjet-printer-escpr`） | 1.8.x | GPL-2.0+ | Epson 喷墨 |
| hplip | 待做（Debian pool `hplip_3.26.4+dfsg0`） | 3.26.x | GPL-2.0+/MIT | HP 激光/喷墨 |
| gutenprint | 待做（`gimp-print/gutenprint` 5.3.x，需自写 IJS 服务端） | 5.3.x | GPL-2.0+ | 1300+ 各品牌 |

## 构建环境

- Android NDK 27（`$NDK` 或脚本里的默认路径）
- ppdc（CUPS PPD 编译器；macOS 自带 `/usr/bin/ppdc`）—— 仅 splix 需要
- `zip`/`xz`

## 复现打包产物

```sh
driver-build/brlaser/fetch.sh && driver-build/brlaser/build.sh
driver-build/splix/fetch.sh  && driver-build/splix/build.sh
```

每个 build.sh 完成：拉取上游源码 → 打 cPrint 补丁 → 双 ABI 交叉编译 →
链接 `libdrv<name>JNI.so` → 组包（`exec_x86_64.txz` + `exec_arm_64.txz` +
`data.txz`）→ 写入 `app/src/main/assets/driver/packs/pkg_<id>_<ver>.zip`。

## 补丁内容（与上游的差异）

### brlaser（patches/brlaser-6.2.8-cprint.patch）
1. `main()` 改为 `extern "C" int brlaser_main()`，供 JNI 壳 fork 调用。
2. 删除依赖 `cupsInteger[10..12]` 的高级参数（DENSITY/DEVBIASADJUST/
   PAPERFEEDSPEED/RAS1200 判定）：我们的 CUPS 光栅写入端不生成这些字段，
   6.2.8 读到 0 会推出 `DENSITY=-100` 等错误 PJL；删除后打印机走默认值。
3. 删除 `&l0S` 显式单面复位与 `&u<t>R`/`*t<r>R` 分辨率指令中的 ras1200 分支。

### splix（patches/rastertoqpdl-main.patch）
1. `main()` 改为 `extern "C" int splix_main()`。

## 自写兼容层（compat/）

Android 上没有 CUPS 运行库，两个驱动共用一套最小实现（均为我们移植自
OpenPrinting CUPS `cups/raster-stream.c` 的逻辑 + 手写 PPD 解析）：

- `cups_raster_compat.c`：CUPS Raster v1（RaSt 原始行）/ v2（RaS2
  修改版 PackBits）读取器，含 libcups 的 81 字换字节序交换。
  **magic 常量必须是磁盘大端值**：`"RaS2"` = `0x52615332`、`"RaSt"` =
  `0x52615374`。
- `ppd_compat.c`（仅 splix）：最小 libppd 子集（`ppdOpenFile/
  ppdMarkDefaults/ppdFindAttr/ppdFindMarkedChoice/ppdPageSize/ppdClose`
  + `cupsParseOptions/cupsMarkOptions/cupsFreeOptions`）。
- `jni/drv_<name>_jni.c`：JNI fork 壳，暴露
  `Java_com_nokoprint_core_DrvWrapper_<name>_doExec/doWait/doDestroy`，
  三根管道接 stdin/stdout/stderr，遵循 NokoPrint 风格的 doExec 协议，
  这样 app 侧的 `NativeDriver` 加载器无需感知差异。

## PPD 数据说明

- splix PPD 由 ppdc 从上游 `.drv` 生成（fetch.sh 内完成），104 个。
- `extra_ppd/` 里的 5 个家族合并式 PPD（`ml191x`/`ml331x`/`scx4623`/
  `scx4650`/`scx4x21`）来自旧版 splix 快照的打包方式，现行 `.drv` 不再
  拆出同名文件；作为 GPL 文本数据保留以覆盖这批机型。
- brlaser 使用手写的 `ppd/generic-brother-mono.ppd`（Brother 单色激光
  通用参数，机型匹配走 driver_catalog.json 的 1284DeviceID 表）。

## 已知限制

- splix 关闭 JBIG 压缩（`-DDISABLE_JBIG`，避免引入 jbig85 依赖），
  输出比 JBIG 版本大数倍，功能等价。
- brlaser/splix 的单页管线已在模拟器验证（exit=0、QPDL/PCL 头正确）；
  真机验证仍是全量驱动 QA 的一部分。
