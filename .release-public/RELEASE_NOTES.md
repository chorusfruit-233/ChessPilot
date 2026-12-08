适配多邻国 **6.107.4（2510）** 的 ARM64 APK。ChessPilot 按 DEX 指纹选择新版棋盘映射，DexKit 会从短局结算处理器定位实际读取的计时器字段。新版的开局、执棋颜色、结算和升变接口均已用实际 APK 核对。

### 安装

本次发布的是已验证的 `ChessPilot-0.6.9-arm64-v8a-TEST.apk`，使用这次测试构建的一次性签名。适合全新安装，已安装同一测试包的设备可以继续使用。覆盖 v0.6.8 需要原有签名，后续覆盖此测试包需要同一测试证书的密钥。

合包含 libxposed API 102 模块、控制页和 Stockfish 引擎，包名为 `com.chessassist`。使用时需要支持 API 102 的框架。

### 验证

GitHub 上的 55 项 Kotlin、9 项映射和 8 项真实 Stockfish 回归全部通过。APK 已通过 v2/v3 签名、对齐和 API 102 打包核验。Android 真机对局待验证。[构建记录](https://github.com/chorusfruit-233/ChessPilot/actions/runs/48084857862)
