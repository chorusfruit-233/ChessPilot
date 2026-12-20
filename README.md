# ChessPilot · 多邻国国际象棋助手

[![Build Android APK](https://github.com/chorusfruit-233/ChessPilot/actions/workflows/android-build.yml/badge.svg?branch=master)](https://github.com/chorusfruit-233/ChessPilot/actions/workflows/android-build.yml)
[![Release](https://img.shields.io/github/v/release/chorusfruit-233/ChessPilot)](https://github.com/chorusfruit-233/ChessPilot/releases/latest)
[![License](https://img.shields.io/badge/license-GPL--3.0-blue.svg)](LICENSE)

**[下载合包 APK](https://github.com/chorusfruit-233/ChessPilot/releases/latest) · [安装和排查](docs/USER_GUIDE.md) · [电脑算力](pc/README.md) · [性能实测](docs/PERFORMANCE.md)**

ChessPilot 将 libxposed API 102 模块、控制页和 Stockfish 19 集成到一个 APK。手机可以离线分析，也可连接局域网内的电脑。支持查看推荐箭头、我方胜率估计、对手预测和对应的预备应手。

> 修改多邻国运行行为可能违反服务条款并带来封号风险。请仅在获准的练习和研究环境中使用，遵守对局规则。自动走棋默认关闭。

<p align="center">
  <img src="docs/img/black.png" width="30%" alt="手机本地引擎执黑，推荐 e7e5">
  <img src="docs/img/ponder-ready.png" width="30%" alt="预测黑方 e7e5，已准备 g1f3">
  <img src="docs/img/ponder-hit.png" width="30%" alt="预测命中，控制页显示 g1f3 和箭头">
</p>

上图来自 Android 14 模拟器的测试棋盘，依次展示执黑分析、极限思考完成和预测命中。图中时间仅代表该次测试。

## 安装

1. 使用 ARM64 手机，安装支持 **libxposed API 102** 的框架。APK 最低支持 Android 8.1，实际可用系统还取决于框架和多邻国。
2. 安装 Release 中的 `ChessPilot-…-arm64-v8a-TEST.apk`。从同签名合包更新可直接覆盖安装，原设置会保留。若以前分开安装过模块，请停用旧模块。
3. 在框架管理器里启用 ChessPilot（`com.chessassist`），作用域仅选多邻国（`com.duolingo`）。首次启用后彻底退出多邻国并重开。
4. 打开 ChessPilot，点「启动引擎服务」，允许通知。需要悬浮窗或手动确认走棋时再授予悬浮窗权限。进入练习对局后，展开「连接与诊断」核对版本、执棋颜色和当前局面。

当前内置映射覆盖 **6.105.2 (2497)、6.106.3 (2501)、6.107.4 (2510)** 的已验证 DEX。不同构建按实际 DEX 指纹匹配。未知构建在本机通过 DexKit 识别，成功后缓存接口描述。每次加载仍校验类、方法和字段，不能保证任意后续版本可用。详见[适配说明](docs/REVERSE_ENGINEERING.md)。

## 0.7.0 的主要变化

| 场景 | 行为 |
|---|---|
| 极限思考 | 对方回合搜索预测后的应手。命中时复用完整结果，预算未完成时继续等待。电脑断线后仍可使用已经备好的合法应手 |
| 避和 | 均势或领先且计时局有时间优势时检查重复、逼和等风险。可提前准备避和备选，落子前重新检查棋钟 |
| 自动走棋 | 棋盘与棋谱相互校验。支持后、车、象、马升变。切局、断线或终局会撤销未执行的走棋 |
| 手机引擎 | 主分析和预计算共用一个 Stockfish 进程，按 CPU 能力选择 NEON 或 DotProd。温度过高和内存紧张时限制资源 |
| 电脑引擎 | 更新随附的 [PC 脚本](pc/README.md) 可复用一个连接。搜索支持取消，电脑不可用时手机接手 |
| 控制页 | 小棋盘按执棋方翻转，展示推荐箭头、预备应手、搜索统计和响应时间。可直接复制诊断信息 |
| 待机 | 没有棋盘时不启动引擎，等待事件时暂停走棋线程。控制页可见时自动隐藏悬浮窗 |

主机基准中，预测命中后生成走棋指令的中位时间从约 **406 ms** 降至 **50 ms**。该测试使用已经完成的预计算，不含网络、引擎搜索和点击延迟。测量条件、内存对比和复现命令见[性能报告](docs/PERFORMANCE.md)。

## 构建与验证

使用 JDK 21、Gradle 9.4.1、AGP 9.2.1。Android SDK 需要 `platforms;android-37.0`、`build-tools;36.0.0`、`ndk;26.1.10909125` 和 `cmake;3.22.1`。

```bash
bash tools/fetch_stockfish.sh
./gradlew :app:assembleRelease :app:testDebugUnitTest :module:testDebugUnitTest :app:lintRelease
python3 tools/check_unified_apk.py app/build/outputs/apk/release/app-release-unsigned.apk \
  --nnue app/src/main/cpp/stockfish/src/nn-1a298aa575a0.nnue
```

`module` 是 Android 库。最终 APK 需要签名后安装。GitHub Actions 还会构建主机版 Stockfish，通过 `STOCKFISH_BIN` 启用真实引擎测试，运行 PC、映射和棋规对照测试，并为同一提交打包完整对应源码。

- [用户指南与故障排查](docs/USER_GUIDE.md)
- [热重载、ARM64 和真机验收](docs/API102_CPU.md)
- [构建产物、签名和发布](docs/RELEASE.md)

## 来源与许可

本项目基于 [a1175815821/ChessPilot](https://github.com/a1175815821/ChessPilot)，按 [GPL-3.0](LICENSE) 发布。Release 提供对应源码，包括 [Stockfish 19](https://github.com/official-stockfish/Stockfish/tree/sf_19) 和校验过的 NNUE 文件。DexKit 2.3.0 的 Java 接口与原生库许可见[对应源码](https://github.com/LuckyPray/DexKit/tree/c9cd12a14b75409bebd2f73e4dfc5ff575df3eb8)，许可文本随 APK 分发。
