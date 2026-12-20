# 在电脑上运行 Stockfish

可选功能。ChessPilot 默认在手机上运行，使用电脑算力时请同步更新 `pc_engine.py`。新版主分析、极限思考和避和搜索共用一条连接，每条连接只启动一个 Stockfish 进程。

## 连接手机

1. 让电脑和手机接入同一个可信的局域网。服务使用明文 TCP，传输当前棋盘、必要的走棋历史和分析结果。请勿把端口映射到公网。
2. Windows 安装 Python 3.8 或更高版本（含 `py` 启动器），双击 `start-pc-engine.bat`。首次启动会从 Stockfish 官方发布页下载 19 版 Windows x86-64 universal，校验压缩包 SHA-256 后提取引擎。已有本地引擎时可直接指定路径。
3. 出现 `listening` 后保持窗口打开。用 `ipconfig` 查看电脑的局域网 IPv4 地址，例如 `192.168.1.5`。防火墙仅允许可信的专用网络入站连接。
4. 在手机「高级设置」里选择「自动」或「远程电脑」，填写电脑 IP 和端口 `41718`，点「测试远程连接」。开局后查看控制页的实际后端。手机上的「狂暴模式」只调整本地引擎。
5. 退出时按 Ctrl+C。服务会关闭客户端连接并回收引擎子进程。

建议按需指定监听地址和手机 IP。例如电脑是 `192.168.1.5`，手机是 `192.168.1.66`，可在本目录运行

```powershell
py -3 pc_engine.py --host 192.168.1.5 --allow-client 192.168.1.66 --threads 8 --hash 512
```

Linux 或 macOS 请先安装 Stockfish。若引擎不在 PATH 中，请用实际路径替换下例的 `/usr/games/stockfish`。

```bash
python3 pc_engine.py --engine /usr/games/stockfish --selftest
python3 pc_engine.py --engine /usr/games/stockfish --allow-client 192.168.1.66
```

## 资源设置

| 参数 | 默认值 | 用途 |
|---|---|---|
| `--host` | `0.0.0.0` | 全部 IPv4 接口。可指定电脑的局域网地址 |
| `--port` | `41718` | 电脑服务端口。手机本地桥接使用 41717 |
| `--allow-client` | 无限制 | 允许的手机 IPv4 地址，可重复传入。不能替代防火墙或加密 |
| `--max-clients` | 2 | 并发连接上限，兼容旧手机端和额外的连接测试 |
| `--engine` | 自动查找 | 指定可信的 Stockfish 可执行文件 |
| `--threads` | 逻辑核心数减 2，限制在 1–16 | 每个引擎的搜索线程数 |
| `--hash` | 物理内存的 1/8，限制在 64–2048 MiB，读取失败用 512 MiB | 每个引擎的置换表大小，另需网络权重和搜索内存 |
| `--movetime` | 3000 毫秒 | 手机未指定搜索预算时的默认时长 |
| `--depth` | 0 | 默认固定深度，0 表示按时间 |
| `--selftest` | 关闭 | 从初始局面分析一次并退出 |

同时连接多台手机时要为每个进程预留 CPU 和内存。时间模式容易控制等待时长，固定深度在复杂局面下可能长时间占用 CPU。

## 断线与故障排查

- 手机无法连接时，先确认电脑窗口还在运行、手机 IP 在允许列表内、端口和地址正确。访客 Wi-Fi 常会隔离设备。监听地址 `0.0.0.0` 不能用作手机端的目标 IP。
- 电脑不可用时，手机会转到本地引擎。本局优先保持本地运行，下一局在重试冷却期结束后再尝试连接。也可点「测试远程连接」恢复。
- 对方走出预测棋时，完成并通过校验的应手可直接使用。未达极限思考预算时继续等待，猜错则停止旧搜索。电脑离线时，手机仍可使用已经收到的完整预计算结果。
- 若下载失败或系统架构不匹配，可从 [Stockfish 官方网站](https://stockfishchess.org/download/) 取得可信的本地版本，使用 `--engine` 指定。

## 协议和测试

每行一条 UTF-8 JSON 消息。协议 2 的 `info` 返回版本、线程、Hash 和预算。手机通过 `analyse` 或 `ponder` 请求搜索，用请求 ID 关联结果。支持已核验的 `historyFen`、`historyMoves` 和限定候选的 `searchMoves`。客户端优先使用显式深度，其次使用显式时间。

`ponder_info` 只报告进度。指定 `bounded` 和 `autoResult` 时由服务端在搜索完成后返回最终结果，旧客户端仍可使用 `ponderhit`。`stop` 会取消当前搜索并返回 `stopped`。单条请求的上限为 16 KiB。

在仓库根目录运行真实引擎回归

```bash
STOCKFISH_BIN=/usr/games/stockfish python3 -W error::ResourceWarning -m unittest discover -s pc -v
```
