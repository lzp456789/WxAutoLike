# WxAutoLike

> 只给「新发布」的微信朋友圈自动点赞的 LSPosed 模块，适配微信 8.0.65。

[![GitHub stars](https://img.shields.io/github/stars/lzp456789/WxAutoLike?style=flat-square)](https://github.com/lzp456789/WxAutoLike/stargazers)
[![GitHub release](https://img.shields.io/github/v/release/lzp456789/WxAutoLike?style=flat-square)](https://github.com/lzp456789/WxAutoLike/releases)
[![License](https://img.shields.io/github/license/lzp456789/WxAutoLike?style=flat-square)](LICENSE)
![LSPosed](https://img.shields.io/badge/LSPosed-libxposed%20API%20102-blue?style=flat-square)
![WeChat](https://img.shields.io/badge/WeChat-8.0.65-07C160?style=flat-square)
![Android](https://img.shields.io/badge/Android-16%20tested-3DDC84?style=flat-square)

---

## 这个项目是什么

**WxAutoLike** 是一个很轻的 LSPosed 模块：当有朋友发布新的朋友圈时，它会在微信后台运行期间自动点赞，不需要你打开朋友圈页面，也不需要无障碍权限。

它解决的是「**新发朋友圈**」的自动点赞，而不是一键给历史朋友圈刷赞。旧朋友圈、翻列表才出现的旧内容不会被当成新帖处理。

模块没有界面、没有开关、没有配置文件，LSPosed 里勾选微信并重启即可。

> 如果你觉得项目有用，点一个 **Star** 就是最好的支持。⭐

## 特性

| 特性 | 说明 |
|---|---|
| 只处理新发布 | 监听 `SnsInfo` 表的新写入，按 `createTime` 判断，超过 1 小时直接忽略 |
| 后台主动同步 | 微信主进程每 55 秒触发一次官方时间线刷新（h3 / NetSceneSnsTimeLine），不依赖用户打开朋友圈 |
| 官方点赞接口 | 查询到 `SnsInfo` 后调用微信自带点赞流程，不模拟屏幕点击 |
| 过滤 | 跳过广告、自己发布的内容、已经点过赞的内容 |
| 夜间暂停 | 每天 01:00–07:00 暂停轮询、新帖处理和延迟点赞 |
| 轻量 | 只在微信主进程加载；appbrand、xweb、push 等子进程不参与 |
| 无界面 | 无 Activity、无悬浮窗、无无障碍服务、无配置文件 |
| 使用现代 API | 基于 libxposed API 102，不依赖旧版 `de.robv.*` API |

## 工作流程

```mermaid
flowchart TD
    A[微信主进程启动] --> B[安装 SnsInfo 数据库 hook]
    A --> C[启动后台轮询线程]
    C --> D[每 55 秒调用 d6.e 官方时间线刷新]
    D -->|llz0.o1.f 拦截时| E[直接构造 h3 时间线场景发送]
    B --> F[检测 SnsInfo 表写入]
    F --> G{是否新发布?<br/>非广告 / 非自己 / 未点赞}
    G -->|是| H[延迟约 2.5 秒查询 SnsInfo]
    H --> I[调用 d6.n 官方点赞接口]
    G -->|否| J[忽略]
```

简单说：

1. 模块在微信主进程启动时安装数据库 hook 和后台轮询线程；
2. 后台线程每 55 秒调用官方时间线刷新 `d6.e(1, "", false, false, 0)`，内部构造 `h3`（`NetSceneSnsTimeLine`），把朋友圈内容拉到本地；
3. 新帖写入 `SnsInfo` 表后，模块读取 `snsId` 和 `createTime`；
4. 确认它确实是模块启动后新发布、且不是广告/自己/已点赞的内容；
5. 延迟约 2.5 秒后，调用 `d6.n(SnsInfo, 1, null, 0)` 完成点赞。

## 兼容性

| 项目 | 版本 |
|---|---|
| 模块版本 | 1.6.0-timeline |
| LSPosed | 2.x，libxposed API 102 |
| 微信 | 8.0.65 国内版（2960） |
| Android | Android 16 实测，minSdk 26 |
| 架构 | 纯 Java/DEX，无 native 库 |
| 作用域 | 仅微信主进程 `com.tencent.mm` |

> 微信 8.0.65 的类名是混淆的，其它微信版本没有适配。微信升级后相关类名可能变化，模块可能失效，需要重新分析适配。

## 安装

1. 从 [Releases](https://github.com/lzp456789/WxAutoLike/releases) 下载最新 APK；
2. 安装 APK；
3. 打开 LSPosed 管理器，启用 **微信朋友圈自动点赞**，作用域勾选 **微信**；
4. 强制停止微信，然后重新打开；
5. 保持微信进程在后台运行即可，不用停留在朋友圈页面。

**不需要**关闭 LSPosed 的「Xposed API 调用保护」。  
模块只处理微信主进程；微信分身/多开进程不支持。

## 后台验证记录

1.6.0-timeline 在 Android 16 / 微信 8.0.65 上实测：

- 后台时间线刷新连续返回 `errType=0 errCode=0`；
- 新帖写入后自动点赞，不需要打开朋友圈页面；
- 一次成功案例：朋友圈 17:52:49 发布，模块 17:53:35 检测到入库，17:53:38 完成点赞，约 **49.5 秒**；
- 微信启动后第一次刷新曾返回 `errType=9`，下一轮（55 秒后）恢复为 `errType=0`。

## 验证是否生效

在 LSPosed 日志里搜索标签 `WxAutoLike`，正常情况下会看到：

```text
[WxAutoLike] installed db hooks=4, pid=xxxx
[WxAutoLike] timeline: d6.e invoked
[WxAutoLike] timeline: h3 response errType=0 errCode=0 msg=0
[WxAutoLike] new post detected snsId=-3369... user=wxid_*** createTime=...
[WxAutoLike] liked snsId=sns_table_-3369... user=wxid_***
```

说明：

- `installed db hooks=4`：数据库 hook 安装成功；
- `timeline: d6.e invoked` / `timeline: h3 response ...`：后台时间线刷新已发出并返回；`errType=0` 表示成功，启动早期偶发的 `errType=9` 会在下一轮恢复；
- `new post detected`：检测到新帖写入；
- `liked`：点赞接口调用已执行。

日志里的 `user` 和 `snsId` 是运行信息，实际输出取决于你的好友和帖子。

## 已知限制

- **只适配微信 8.0.65**，其他版本需要重新适配；
- **微信进程必须存活**。被系统彻底杀掉或强行停止后，模块不会继续轮询；
- 轮询间隔是 55 秒，加上网络请求和 2.5 秒延迟，**实际耗时仍可能超过 1 分钟**；实测后台成功案例约 49.5 秒（发布 17:52:49 → 点赞 17:53:38）；
- 只监听 `SnsInfo` 表写入；只有时间线刷新成功、新帖真正写入数据库后才会触发；微信启动早期首次刷新可能返回 `errType=9`，自动跳过并在下一轮重试；
- 模块启动前一小时内发布、但在启动后才首次同步下来的帖子，可能会被当成可处理的新帖；
- 自己发布内容的过滤依赖当前登录 wxid 读取成功；读取失败时会退回普通过滤逻辑；
- 微信风控、账号状态、网络环境都会影响使用，无法保证账号安全，也无法保证每一条都能点成功；
- 当前版本没有白名单、每日上限、随机延迟等配置，只有源码中的固定逻辑。

## 常见问题

**会点旧朋友圈吗？**  
不会主动扫描历史列表。只处理模块启动后写入 `SnsInfo` 表的记录，并额外限制发布时间在 1 小时内。

**需要打开朋友圈页面吗？**  
不需要。1.6 起后台会调用与打开朋友圈相同的时间线刷新（`h3`），把新帖内容拉到本地；只要微信主进程在后台运行即可，被系统杀掉后不会继续。

**为什么有时候超过 1 分钟才点赞？**  
55 秒轮询周期 + 微信网络请求耗时 + 2.5 秒入库等待，最坏情况下会超过 1 分钟；息屏进入 Doze 时可能更久。

**需要无障碍权限吗？**  
不需要，也不使用模拟点击。

**有界面可以设置吗？**  
1.6.0-timeline 没有界面，也没有开关；LSPosed 中启用即可。

**微信更新后还能用吗？**  
不一定。模块依赖 8.0.65 的混淆类名和字段名，升级后需要根据新版本重新适配。

## 项目结构

```text
.
├── README.md
├── CHANGELOG.md
├── LICENSE
├── app/
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/dsh/wxautolike/AutoLikeModule.java
│       ├── res/values/strings.xml
│       └── resources/META-INF/xposed/
│           ├── java_init.list
│           ├── module.prop
│           └── scope.list
└── releases/
    └── WxAutoLike-1.6.0-timeline.apk
```

## 构建说明

仓库直接提供已签名 APK，日常使用下载 Release 即可。源码只有一个 Java 文件：

- 模块入口：`app/src/main/java/com/dsh/wxautolike/AutoLikeModule.java`
- 编译依赖：Android SDK（`android.jar`、`aapt`、`dx`/`d8`、`zipalign`、`apksigner`）和 libxposed API 102 的 `classes.jar`
- 当前 APK 的签名是本地调试签名，仓库没有附带签名密钥

## 许可

[MIT](LICENSE)

## English Summary

WxAutoLike is a lightweight LSPosed module (libxposed API 102) for **WeChat 8.0.65**. It automatically likes **newly published** Moments posts while WeChat is running in the background. It only hooks the main WeChat process, triggers the official timeline refresh (h3 / NetSceneSnsTimeLine) every 55 seconds in the background, filters ads/self/already-liked posts, and pauses between 01:00 and 07:00. It does not process historical Moments content that is only viewed in the timeline, and it has no UI.

**Status:** tested on Android 16 with WeChat 8.0.65 (China build). Other WeChat versions are not supported.

## 支持项目

如果这个模块帮你省了事，欢迎：

- 给仓库点一个 **Star** ⭐
- 在 [Issues](https://github.com/lzp456789/WxAutoLike/issues) 反馈问题或建议
- 在 [Releases](https://github.com/lzp456789/WxAutoLike/releases) 下载最新版本

自动化操作存在账号风险，建议先了解相关限制再决定是否使用。
