# ChatImageCode

[ChatImage](https://github.com/kitUIN/ChatImage) 的 Java 8 共享库，负责消息协议、图片加载、缓存、GIF 播放和多人图片传输。库自身不依赖 Minecraft。2.0.0 仅提供 V2 二进制附件协议，已移除 V1 JSON 分片接口。

## 构建与接入

使用 JDK 8 或 17。在 Windows 下执行 `.\gradlew.bat build publishToMavenLocal`，在 Linux 或 macOS 下执行 `./gradlew build publishToMavenLocal`。此命令仅写入本机 Maven 仓库。发布用的无分类 JAR 内含重定位过的 OkHttp、Okio、GIF 解码器与 image4j。运行环境需提供 Gson。

```groovy
repositories {
    mavenLocal { content { includeModule("io.github.kituin", "ChatImageCode") } }
    maven { url "https://maven.kituin.fun/releases" }
}
dependencies {
    implementation "io.github.kituin:ChatImageCode:2.0.0"
}
```

## 解析和显示

```java
ChatImageDescriptor descriptor = ChatImageCode.parse("[[CICode,url=https://example.org/cat.png,name=Cat]]");
ChatImageCode image = ChatImageCode.lazy(descriptor);
if (image.load(config.nsfw)) {
    ChatImageFrame<?> frame = image.getFrame();
    // Render a ready frame or show progress / an error.
}
```

需要保留组件样式时，对同一段连续文字调用 `MessageParser.scan`。每个 `ImageMatch` 的 `[start, end)` 是原文的 UTF-16 下标，可直接用于 `String.substring`。CQ 转义解码和裸链接补全协议只影响描述符。关闭识别的 CQ 码、无效标记和未闭合标记内的 URL 不会作为裸链接返回。

```java
ParseOptions options = new ParseOptions(config.cqCode, config.checkImageUri);
for (ImageMatch match : MessageParser.scan(text, options)) {
    String original = text.substring(match.getStart(), match.getEnd());
    ChatImageCode preview = ChatImageCode.lazy(match.getDescriptor());
    // Replace only this range in the display copy.
}
```

- `ChatImageCode.parseExact` 和 `ChatImageCode.Hover.resolve` 仅接受完整的单个 CICode。包含示例、说明或多个标记的悬停文本应保留原样。
- `parse`、`parseMessage` 和 `lazy` 不读文件、不发请求。混排消息用 `ChatImageCodeTool.parseMessage(text, cqEnabled, uriEnabled, onText, onImage)`。无法解析的标记保留为文本。
- 通过 `load` 的返回值判断是否需要用户确认。确认后使用 `ClientStorage.AddNsfw(image.getUrl(), 1)`，下一次悬停时才加载。使用文本型悬停事件的加载器可保留一个 `ChatImageCode.Hover`，调用 `resolve` 复用解析结果。旧的 `Builder.fromCode` 与 `setUrl` 仍会立即加载。
- 文本字段为 `url,name,pre,suf,nsfw`。编码器处理逗号与终止符转义。JSON 中用 `prefix` 和 `suffix`。`getOriginalUrl()` 保留 URI，`getUrl()` 提供缓存键。

## 本地附件与网络

每个聊天界面创建一个 `ImageAccess.Draft`。选图时用 `select` 生成界面内有效的占位符。拖入或粘贴文件时，最后一个参数传入 `autoUseFileName`，剪贴板位图始终传 `false`。仅 CICode 草稿会自动填名，消息超长时去掉自动名称再检查。提交时调用 `intercept(text, explicit, gameExecutor, send)`，返回 true 时拦截原始提交。所有附件收到并核对 `STORED` 后，游戏线程的 `send` 回调收到替换为 `ci://` 的消息。发送端无法缓存预览时，已确认的上传仍然成功。回调检查当前界面并走原版签名流程。用 `cancelPending()` 取消传输，用 `discard()` 清理离开的界面。默认拒绝通过收到的 `file:///` 链接读取本地文件。

- Play 频道为 `chatimage:v2_c2s` 和 `chatimage:v2_s2c`。每个载荷封装一个完整 `protocol.Frame`，18 至 30,000 字节。确认频道可用后，每个客户端连接仅调用一次 `V2.connect(connection, send)`。接收包调用 `V2.clientReceive(connection, bytes)`。传入独占的帧字节，发送回调由协议工作线程调用，适配器负责调度到正确的游戏线程并复核连接。
- 服务端启动时调用 `V2.startServer(configDirectory)`，接收包时调用 `V2.serverReceive(connection, bytes, reply)`。`chatimageconfig.json` 的 `MaxFileSize` 以 KiB 限制上传，`serverCache.directory` 和 `serverCache.maxFiles` 默认分别为 `ChatImageCache/server` 和 1000。连接键按对象身份比较，不能使用玩家名或跨连接复用的身份。退出时分别调用 `V2.disconnect(connection)` 和 `V2.serverDisconnect(connection)`，服务器停止时调用 `V2.stopServer()`。已提交的附件可在发送者离线后按引用读取，引用不提供私聊隔离。
- 插件可用 `V2.tryStartServer(configDirectory)` 检查配置是否有效，成功后才注册频道。插件卸载时调用 `V2.stopServerAndWait()`。后台恢复索引期间仍可握手，每个连接最多暂存 8 个等待请求。新发布的引用在 120 秒内受数量和容量淘汰保护。如果名额不足，服务端返回 `BUSY`，草稿保留供重试。
- 默认逐片选择 RAW 或 Gzip，运行环境提供可用的 zstd-jni 时还会协商 Zstd。设置 `-Dchatimage.raw=true` 可关闭压缩。只在两端都设置 `-Dchatimage.reuse=true` 时允许同一连接复用已提交内容。断点续传能力关闭。

## 资源管理

- 适配器负责在渲染线程注册纹理。实现 `supportsTextureRelease()`、`scheduleTextureRelease` 和 `releaseTexture` 后启用淘汰。无释放能力的旧适配器保持原行为。
- 纹理预算默认 128 MiB，按最近访问顺序淘汰。原始文件默认在内存保留 64 MiB，溢出部分写入缓存目录下的临时文件，磁盘上限默认 1024 MiB。原图存储不可用时保留已有的唯一纹理副本。支持释放的适配器按纹理预算限制这些副本，预算为零时保留 1 MiB 余量。达到限额则返回 `CACHE_FULL`，可在增大缓存后重试。客户端正常关闭时清理本会话的原图文件。
- 客户端断线时先调用 `V2.disconnect(connection)`，再用 `ClientStorage.clear()` 移除会话文件、释放纹理和清除确认状态。历史记录恢复范围为当前会话。原图从缓存恢复时不重新请求外网。
- 默认文件上限为 10 MiB。两端支持 `DIRECTIONAL_LIMITS` 时，上传遵循服务端上限，下载使用客户端当前上限和协商上限中较小的值。调大接收上限需重连。V2 硬上限为 16 MiB。单帧最多 16 Mi 像素、单边 16384，GIF 与动态 WebP 最多 256 帧、累计 32 Mi 像素。按源帧延时播放，缺失延时按 100 毫秒处理。`gifRate` 直接表示播放倍速，范围 0.1 至 4.0，1.0 为原速。旧配置仅有 `gifSpeed` 时按 `4 / (gifSpeed + 1)` 换算，下次保存只写入 `gifRate`。
- 配置重载失败时保留上次有效值，首次加载失败回退默认值。显式保存采用临时文件替换并保留未知字段。

执行 `gradlew test` 可运行不依赖游戏的回归测试，包含二进制向量、协商、丢包补片、存储配额、草稿、真实回环 HTTP 和历史图片重载。执行 `gradlew test -PtestZstd` 会向测试运行时加入 zstd-jni 并要求自检成功。该依赖不会打进发布包。
