# 小米系统更新下载 URL 自动复制（Xposed 模块）

> 项目代号 `UpdaterUrlHook` · Xiaomi System Updater Download URL Copier (Xposed Module)

一个面向小米系统更新（`com.android.updater`）的单文件 Xposed 模块：在系统更新页检测到有新版本时，自动把更新包下载 URL 复制到剪贴板，并弹出 Toast 提示。

> 仅供学习、研究与个人调试使用。请从官方渠道获取系统更新，刷机/更新前请自行备份并确认包来源。

## 功能

- 仅在 `com.android.updater.UpdateActivity` 生效，不影响其他应用与 Activity。
- 更新检查完成且能提取到下载 URL 时，自动写入系统剪贴板。
- Toast 提示已复制的链接：单个直接显示 URL，多个显示数量与第一个 URL（多个 URL 以换行分隔写入剪贴板）。
- 支持四类更新包来源的 URL 提取：
  - **OTA**：`mirrors[i] + "/" + version + "/" + filename`（filename 本身是完整 URL 时直接使用）
  - **COTA**：`CotaServerInfo.latestFiles` 各项中的下载 URL
  - **APEX**：`ApexServerInfo.latestFiles` 中非 `isCurrent()` 项的 URL
  - **XMS**：`XmsDto.apkLists` 各项的下载 URL（每项取第一个）
- 同一 Activity 对相同/被包含的链接集合去重，避免重复 Toast。

## 兼容性设计：混淆自动定位

不同版本的系统更新 App 会更换混淆后的方法名、字段名甚至类名，因此本模块**不写死**当前版本的混淆名（例如 `t4` / `I4` / `B0.h` / `b0.a.k` 等），而是在运行时按“签名形状 + 类型 + 值特征”自动定位：

- **类定位**：先按候选全限定名查找 `UpdateActivity`、`UpdateInfo`、`RomInfo`、`CotaServerInfo`、`ApexServerInfo`、`XmsDto` 等；失败时从 `UpdateActivity` 声明方法的参数类型（按 simpleName 关键字，排除 `XmsUpdateInfo` 等干扰项）以及 `UpdateInfo` 的字段类型反推。
- **方法定位**：扫描 `UpdateActivity` 及其同包父类中所有声明方法，跳过 `static` / `abstract` / `synthetic`，只 Hook 参数包含模型类型的方法。
  - 更新检查完成回调按签名形状识别：模型参数 ≥ 3 且 `int` 参数 ≥ 3（当前版本布局为 `(int, Cota, Apex, Xms, UpdateInfo, int, int, int)`，对应 `errCode`、`otaType`、`state` 的索引由形状推导）。
  - 回调 `errCode != 0` 或 `state == 1`（检查中）时跳过。
  - 其他携带模型参数的方法作为补充来源；用 `ThreadLocal` 嵌套深度保护，回调内部调用的方法不会重复触发。
  - Hook 父类方法时校验 `updateActivityClass.isInstance(thisObject)`，避免影响其他 Activity。
- **判断“有更新”**：不读取 ViewModel 的混淆布尔字段，只要能提取到至少一个有效下载 URL 即视为有更新；OTA 的 `latest/pkgRom/cross` 若 version 与 `info.current.version` 相同则跳过，`incremental` 直接接受。
- **字段/URL 提取**：先按字段名候选（如 `mirrors`、`version`、`filename`、`latestFiles` 等）查找，失败则扫描字段类型和值特征（http 字符串、版本号特征、更新包后缀 `.zip/.bin/.tgz/.tar/.img/.apk/.dat/.ota/.payload` 等），并过滤图片链接。

定位过程与提取结果会通过 `XposedBridge.log` 输出，tag 为 `UpdaterUrlHook`，可在 LSPosed 日志中查看。

## 目录结构

```text
.
├── UpdaterUrlHook.java          # 单文件模块源码（可直接复制到其他工程）
├── UpdaterUrlHook.apk           # 预编译 debug 签名 APK（与 Release 附件相同）
├── UpdaterUrlHook-module/       # 可复现的 Gradle 工程
│   ├── build.gradle
│   ├── gradle.properties
│   ├── settings.gradle
│   ├── libs/xposed-api-82.jar   # compileOnly 依赖
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── assets/xposed_init
│       └── java/com/example/updaterhook/UpdaterUrlHook.java
├── README.md
└── LICENSE
```

`UpdaterUrlHook-module/src/main/java/com/example/updaterhook/UpdaterUrlHook.java` 是根目录 `UpdaterUrlHook.java` 的副本，修改后请保持同步。

## 构建

环境要求：

- JDK 17 及以上（本项目使用 JDK 21 验证）
- Android SDK Platform 34（`compileSdk 34`）
- Gradle 8.13（AGP 8.7.3）

```bash
export JAVA_HOME=/path/to/jdk21
export ANDROID_HOME=/path/to/android-sdk
cd UpdaterUrlHook-module
gradle assembleDebug
```

产物位于 `UpdaterUrlHook-module/build/outputs/apk/debug/UpdaterUrlHook-debug.apk`。仓库根目录的 `UpdaterUrlHook.apk` 即由 `gradle clean assembleDebug` 构建得到。

也可以只使用单文件源码：把 `UpdaterUrlHook.java` 加入任意 Android Xposed 模块工程，`compileOnly` 引入 Xposed API 82，并在 `AndroidManifest.xml` 与 `assets/xposed_init` 中按下方配置即可。

```xml
<application ...>
    <meta-data android:name="xposedmodule" android:value="true" />
    <meta-data android:name="xposeddescription" android:value="系统更新界面检测到更新时，自动复制更新包下载链接并 Toast" />
    <meta-data android:name="xposedminversion" android:value="82" />
</application>
```

```text
assets/xposed_init:
com.example.updaterhook.UpdaterUrlHook
```

## 安装与使用

1. 安装 `UpdaterUrlHook.apk`（debug 签名）。
2. 在 LSPosed 管理器中启用模块，作用域勾选 **系统更新**（`com.android.updater`）。
3. 重启作用域应用或重启设备。
4. 打开系统更新页面，等待检查完成：若检测到更新，剪贴板中会出现更新包下载 URL，并出现 Toast。
5. 如需排查，查看 LSPosed 日志中 tag 为 `UpdaterUrlHook` 的输出。

## 验证状态

| 项目 | 结果 |
|---|---|
| `javac`（`-source 8 -target 8`，android-34 + xposed-api-82） | 通过 |
| JVM 启发式测试（假模型类，覆盖 OTA/COTA/APEX/XMS、回调形状识别、去重前置逻辑等 16 项断言） | `pass=16 fail=0` |
| `gradle clean assembleDebug` | BUILD SUCCESSFUL |
| `apksigner verify` | 通过（v2 签名，debug 证书） |
| 真机 / LSPosed 实测 | **尚未验证**（当前测试设备没有 `com.android.updater`） |

APK 信息：`package com.example.updaterhook`，`versionCode 1`，`versionName 1.0`，`minSdk 27`，`targetSdk 34`。

## 已知限制

- 逻辑基于对系统更新 9.4.5（`versionCode 945`）的静态分析，尚未在真实系统更新 App 中运行验证；不同机型/版本的实现可能有差异。
- 自动定位是启发式的：若新版本彻底改变回调结构或 URL 组织方式，可能需要按 `UpdaterUrlHook` 日志调整候选规则。
- 本模块只读取更新检查结果中的下载链接，不修改更新流程，也不负责下载或安装。
- APK 使用 Android debug 证书签名，仅适合个人测试；如需长期使用请自行使用自己的密钥重新签名。

## License

本项目采用 [MIT + NO CLAUDE License (MITNC-1.0)](LICENSE)（许可证原文来自 [the-shop/mitnc](https://github.com/the-shop/mitnc/blob/main/versions/MITNC-1.0/LICENSE)，仅替换版权行）。

该协议在 MIT 风格授权的基础上，将 Anthropic, PBC 及其关联方（包括 Claude 等产品）排除在授权之外，属于 source-available（源代码可用）许可证，而非 OSI 定义的开源许可证。
