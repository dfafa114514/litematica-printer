# Litematica Printer — UYRTFGER（分支）

[English](README.md) | **简体中文**

Litematica Printer — UYRTFGER 是一个客户端 Fabric 模组，为 Litematica 添加自动还原投影的能力。本分支新增超远距离放置与破坏、多重破坏、客户端远程取物和 TpAura 风格传送寻路。

## 本分支新增

- **超远距离放置方块 / 破坏**：TpAura 风格传送寻路，自动绕开方块；部分服务器允许穿墙不回拉时可开启「穿墙传送」。
- **多重破坏**：额外目标发送 START 进入服务端 `failedToMine` 队列，在后台完成。
- **远程取物（客户端）**：扫描投影选区内的容器，自动传送到容器旁打开并缓存内容；缺料时按需检查并取物，每个容器取一组实现平均分配，支持分层模式与 10–300 格范围。
- **传送寻路可视化**：可选显示传送路径（绿色）与目标位置（黄色）。
- 传送包每 tick 最多 20 个，超出自动延迟到下一 tick。

## 下载

- GitHub Releases：https://github.com/dfafa114514/litematica-printer/releases
- 加速镜像：https://v6.gh-proxy.org/https://github.com/dfafa114514/litematica-printer/releases/download/remote-place-1.21.11/litematica-printer-1.21.11-UYRTFGER.jar

目前构建 1.21.11（Fabric）版本，其它版本可通过 `TARGET_MC_VERSIONS` 环境变量从源码构建。

## 前置模组

- Fabric Loader
- Fabric API
- MaLiLib
- Litematica

## 构建

推送到 `master`，或手动运行 `build` workflow 并填写 `mc_versions=1.21.11`。

## 许可证

AGPL-3.0，见 [LICENSE.md](LICENSE.md)。
