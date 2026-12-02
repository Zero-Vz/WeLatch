# WeLatch

微信 8.0.79_3182 Play 的单一功能防撤回模块。当前形态是 **Xposed 模块（APK）**，需要 Vector（原 LSPosed）或任意兼容 rovo89 Xposed API 的框架。

## 为什么不再是 Zygisk 模块

0.5.0–0.8.3 是自研 Zygisk + LSPlant + Dobby。在这台 Android 17（sdk 37）设备上失败，证据链完整：

1. 该 ROM 的 `libart.so` 被 LTO + strip，`ClassLinker::SetEntryPointsToInterpreter`、
   `Instrumentation::GetOptimizedCodeFor`、`RegisterNative`、`FixupStaticTrampolines`、
   `DexFile_setTrusted`、`art_quick_to_interpreter_bridge` 都只剩机器码、没有符号，
   dlsym 与 `.symtab` 都找不到（模块自带的 ELF 解析器已逐条 dump 验证）。
2. 因此 `lsplant::Init()` 永远返回 false。0.8.3 用 no-op shim 顶掉其中几个符号后，
   Init 从「符号阶段就放弃」（hooks_ok=0）推进到「装了一个内联 hook 才失败」（hooks_ok=1），
   但仍有 9 个核心符号缺口，无法补齐。
3. Init 未完成时调用 `Hook()` 是未定义行为：0.8.2 的 tombstone 落在
   `HookEntry.bootstrap → HookBridge.hook → nativeHook → lsplant::Hook → liblsplant.so`，微信白屏闪退。

框架层早就解决过同一问题：JingMatrix 的 LSPosed 分支（现名 Vector）在 v1.10.0 的
release notes 里明确写了针对 Android 15 stripped libart 的移植，v2.1 起支持 Android 17。
所以模块改为只用 Xposed API，ART 侧交给框架。

## 结构

```
src/xposed/
  AndroidManifest.xml        xposedmodule / xposedminversion / 说明
  assets/xposed_init         com.silentguard.welatch.xposed.ModuleMain
  res/values/strings.xml
  java/com/silentguard/welatch/xposed/
    ModuleMain.java          入口，仅 com.tencent.mm
    RevokeHooks.java         两条撤回路径的 hook
    Notice.java              「撤回了一条消息（已保留）」Toast
scripts/build_apk.sh         aapt2 + javac + d8 + zipalign + apksigner
```

`src/native/`、`src/payload/`、`webroot/`、`customize.sh` 等是 0.8.x Zygisk 版本的遗留，
现在不参与构建，仅作参考。

## 目标点（对 8.0.79 的 DEX 逐条解析确认，非猜测）

| 场景 | 目标 |
|---|---|
| 接收撤回 | `l51.u.c(String, long, com.tencent.mm.modelbase.p0, String, String, String)`，唯一引用 `doRevokeMsg xmlSrvMsgId=%d talker=%s isGet=%s` 的方法，唯一调用方是 `l51.u.p7`（sync 分发） |
| 自己撤回 | `com.tencent.mm.modelsimple.d1.<init>(storage.e9, String, String)` + `onGYNetEnd(int,int,int,String,network.y0,byte[])` |

拦截方式：跳过原方法体（删除消息行的就是这段代码）。`d1` 需要额外把 scene 队列收尾，
否则 pending scene 永远不释放，`completeScene()` 就是补这一步。

## 安装

1. 卸载旧的 WeLatch Zygisk 模块（Magisk/KernelSU 模块列表里删除），重启。
2. 安装 `WeLatch.apk`。
3. Vector 管理器里启用模块，作用域勾选微信。
4. 完全结束微信再打开。

日志：`XposedBridge.log` 输出在 Vector 的日志页，标签 `[WeLatch]`。

## 两个必须记住的坑

1. **`<meta-data>` 必须在 `<application>` 内部**。写在 `<manifest>` 下作为兄弟节点时，
   aapt2 不报错、APK 正常安装、`ApplicationInfo.metaData` 却是空的，
   于是管理器里根本看不到这个模块（1.0.0 就是这样）。`scripts/verify_apk.py`
   会解析编译后的二进制清单校验这一点，构建末尾会自动跑，不通过就失败。
2. **签名密钥固定在 `keystore/welatch.p12`**（自签名、口令 `welatch`，个人模块用途）。
   每次 CI 重新生成密钥会导致覆盖安装时报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`。
