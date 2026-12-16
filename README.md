# WxAutoLike（微信朋友圈新发动态自动点赞）

LSPosed 模块，基于 libxposed API 102，适配微信 8.0.65。只给**新发布**的朋友圈自动点赞；旧朋友圈、浏览到的历史内容不会被处理。

## 功能

- 监听 `SnsInfo` 表的新写入，只有模块启动后发布的新帖才处理；
- 微信主进程后台每 55 秒触发一次官方 `NetSceneSnsSync`（失败时用时间线刷新兜底）；
- 检测到新帖入库后约 2.5 秒，调用微信自带点赞接口提交，不需要打开朋友圈页面；
- 跳过广告、自己的朋友圈和已点赞内容；
- 每天 01:00–07:00 暂停轮询、新帖处理和延迟点赞；
- 无 UI、无开关，LSPosed 中勾选后生效。

## 环境要求

- LSPosed，libxposed API 102；
- 手机端实际验证环境：Android 16 / 微信 8.0.65（国内版 8.0.65）。

## 安装

1. 下载 [releases/WxAutoLike-1.4.0.apk](releases/WxAutoLike-1.4.0.apk)；
2. 安装后在 LSPosed 中启用，作用域勾选微信；
3. 强制停止并重新打开微信；
4. 日志标签：`WxAutoLike`（LSPosed 日志中查看）。

## 注意

- 依赖微信 8.0.65 的混淆类名（`com.tencent.mm.plugin.sns.model.d6`、`c3`、`l4` 等），微信更新后可能需要重新适配；
- 模块只在微信主进程运行，不需要关闭「Xposed API 调用保护」；
- 微信进程被系统彻底杀掉后不会继续轮询；
- 自动点赞属于对微信的自动化操作，是否使用请自行判断。

## 源码

- `app/src/main/java/com/dsh/wxautolike/AutoLikeModule.java`：模块全部逻辑；
- `app/src/main/AndroidManifest.xml`、`app/src/main/resources/META-INF/xposed/`：模块清单与 LSPosed 元数据。

## 许可

仅供个人学习与测试使用。
