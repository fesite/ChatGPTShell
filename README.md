# ChatGPT 套壳 (ChatGPTShell)

把 <https://chatgpt.com/> 套壳为原生 Android 应用的轻量 WebView 壳，带应用内网络代理设置。

## 功能

- 启动即加载 `https://chatgpt.com/`，支持返回、刷新、重试
- 应用内代理设置（仅对本应用生效，不改系统代理）：
  - 支持 HTTP / HTTPS / SOCKS（SOCKS5）代理
  - 支持用户名 / 密码认证：HTTP/HTTPS 代理走 407 认证挑战；SOCKS5 认证由应用内本地回环转发完成（WebView 内置 SOCKS 客户端不支持认证）
  - 修改代理后返回主页自动重载页面
- 支持网页内文件选择上传、`target=_blank` 链接在当前 WebView 打开、`mailto:` 等外部链接跳转
- 网络错误分类提示（DNS、连接失败、超时、代理认证失败、SSL 等）
- 遵循系统约束：不开启明文流量、关闭文件访问与备份、WebView 不可用时明确提示

## 环境要求

- JDK 17
- Android SDK Platform 35、Build-Tools 35.0.0
- Gradle 8.7（可使用仓库内置的 `gradlew`）
- 最低运行系统 Android 8.0（API 26）

## 构建

```bash
./gradlew assembleDebug
```

Release 构建需要签名配置。在项目根目录创建 `keystore.properties`（已被 `.gitignore` 忽略）：

```properties
storeFile=signing/release.jks
storePassword=***
keyAlias=***
keyPassword=***
```

然后执行 `./gradlew assembleRelease`，产物位于 `app/build/outputs/apk/release/`。

## 项目结构

```
app/src/main/
├── AndroidManifest.xml
├── java/com/fesit/chatgptshell/
│   ├── EdgeToEdge.java        # Android 15+ 边到边适配
│   ├── MainActivity.java      # WebView 主页、代理应用、错误处理
│   ├── ProxySettings.java     # 代理配置模型与持久化
│   └── SettingsActivity.java  # 代理设置页
└── res/                       # 布局、图标、颜色、字符串等资源
```

## 说明

- 代理通过 `androidx.webkit` 的 `ProxyController.setProxyOverride` 实现，依赖系统 Android System WebView 支持该能力；不支持时会暂停加载并给出提示，避免代理未生效时直接联网
- HTTP/HTTPS 代理的认证仅对配置的代理主机响应，不会把凭据发送给网站；配置 SOCKS5 用户名/密码时，WebView 通过仅监听 `127.0.0.1` 的本地转发连接上游 SOCKS5 代理
