# 小米小窗增强

包名 `cn.pylin.xmxczq`，面向 HyperOS（Android 16+）的纯 `libxposed:api:102` 模块。无桌面图标、无权限、无界面提示、支持热重载。

## 环境要求

- Android 16+（API 36+）小米 HyperOS
- 支持 libxposed API 101/102 的 LSPosed 框架
- 模块作用域：`system`、`com.android.systemui`（静态作用域自动生效）

## 功能

1. 解除多小窗数量上限（含游戏小窗，上限设为 256）
2. 贴边小窗强制保持前台
3. 解除小窗应用黑名单与不可缩放限制
4. 任意通知点击与下拉以小窗打开
5. App 跨应用跳转以小窗打开

## 核心判定逻辑

通知点击与跨应用跳转共用唯一白名单：**目标包具备桌面启动入口（`ACTION_MAIN` + `CATEGORY_LAUNCHER`）**，判定结果按进程内存缓存。

- 通知路径：点击通知直接走原生小窗选项，不受目标是否为当前前台应用限制。
- 跨应用路径：跳过桌面（动态解析 `CATEGORY_HOME`）、Shell、SystemUI 发起的启动及同包名内跳转；其余仅目标有桌面图标时注入小窗，系统弹窗、选择器、互传面板、设置子页等无图标组件天然放行。

## 构建

```bash
export SIGN_STORE_FILE=/path/to/keystore.jks
export SIGN_KEY_ALIAS=alias
export SIGN_STORE_PASS=store_password
export SIGN_KEY_PASS=key_password
./gradlew clean assembleRelease
```

产物输出路径：`app/build/outputs/apk/release/app-release.apk`

## 项目结构

```text
app/src/main/
├── AndroidManifest.xml
├── java/cn/pylin/xmxczq/Hook.java
├── res/
│   ├── drawable/ic_module*.xml
│   └── values/strings.xml
└── resources/META-INF/xposed/
    ├── java_init.list
    ├── module.prop
    └── scope.list
```
