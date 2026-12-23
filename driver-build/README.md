# driver-build — 自编译打印驱动

cPrint 内置的原生驱动（`app/src/main/assets/driver/packs/`）全部从上游
开源源码自行交叉编译，不再使用任何第三方预编译二进制。本目录保存
fetch / build 脚本、我们维护的兼容层和补丁，任何人都可以复现打包产物
（GPL 合规的对应源码）。

| 驱动 | 上游 | 版本 | 许可证 | 覆盖机型 |
|------|------|------|--------|----------|
| brlaser | Debian pool `brlaser_6.2.8.orig.tar.gz` | 6.2 | GPL-2.0+ | Brother 单色激光（约 40 款） |
| splix | `github.com/OpenPrinting/splix` @ `5e1d28fd` | 2.0.0 | GPL-2.0+ | Samsung/Dell/Xerox/HP GDI 激光（109 款） |
| escpr | Debian pool `epson-inkjet-printer-escpr_1.8.10.orig.tar.gz` | 1.8.10 | GPL-2.0+ | Epson ESC/P-R 喷墨（全系列，引擎与型号无关） |
| hplip | Debian pool `hplip_3.26.4+dfsg0.orig.tar.xz` | 3.26.4 | GPL-2.0+/MIT | HP 激光/喷墨（881 PPD + 2 个手写 Generic 兜底；ZJS/PCLm/JetReady/HBPL1 暂缺，见下） |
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

### escpr（patches/escpr-1.8.10-cprint.patch）
1. 补 `#include "epson-escpr-services.h"`（上游 filter.c 用了 obsClear 却没
   包含声明，老编译器靠隐式声明混过去）。
2. `main` 改名 `escpr_main`（JNI 壳入口）。
3. argc 兼容 13 参数协议（NokoPrint 惯例：argv[0]=.so 路径、无 quietmode
   参数），缺省 quietmode="Off"；上游 CUPS 惯例 14 参数仍然支持。

编译注意（都踩过）：
- 必须带 lib/Makefile.am 里的 8 个 `-DGCOMSW_*` 功能宏，否则协议函数表
  为空，SendCommand 跳空指针（SIGSEGV）。
- `-fcommon`：epson-escpr-api.c 与 filter.c 重复定义 jobFnc/epsCmnFnc 等
  全局，靠 common symbols 合并。
- 引擎按 300dpi 或 600dpi 收原始行；页流 = 每页一个页号字节 + 裸行。

### hplip（patches/hplip-3.26.4-cprint.patch）
1. EncapsulatorFactory：ljzjstream/ljzxstream/quickconnect/ljjetready/hbpl1
   分支改为返回 NULL（这些封装需要 libjpeg；Job::Init 会干净地报
   NO_PRINTER_SELECTED）。暂缺机型：LaserJet 1018/1020/1022（ZJS）、
   PCLm 新机、Business Inkjet（HBPL1）——后续引入 libjpeg-turbo 补齐。
2. 4 个源文件的 `#include "utils.h"` 改为 `../../common/utils.h`：避免
   与 prnt/hpcups/Utils.h 冲突（大小写不敏感文件系统上会错解析）。
3. `main` → `extern "C" int hpcups_main`（JNI 壳入口）。
- 编译加 `-DDISABLE_IMAGEPROCESSOR`（imageProcessor 库上游不含在
  hplip 源码里，且只影响 ljzjstream 通道）。
- PPD：上游 ppd/hpcups 881 个 + 2 个手写 Generic PCL 5c/5e PPD（未知
  HP 机型的路由兜底，`*hpPrinterLanguage` 分别为 ljcolor/ljmono）。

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
