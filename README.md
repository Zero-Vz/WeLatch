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

只处理**收到的撤回**。自己撤回的消息不做任何改动（照常替换成微信的提示）。

## 撤回提示怎么来的（1.1.0）

微信的"XXX撤回了一条消息"不是一个独立消息，而是**原消息那一行被就地改写**：
`l51.u.c()` 用 `f9.E3(talker, svrId)` 取出该行，把内容改成提示、类型改成 10000，再用
`f9.ee(msgId, tip, flag)` 写回。所以早先版本整段跳过 `c()` 能保住消息，却拿不到任何提示
（只能弹 Toast）。

1.1.0 改成只挡那一次写回：`ee` 被拦下 → 数据库里那行保持原样；同时把微信已经拼好的提示
（**含它自己解析出来的人名**，群昵称/备注规则都不用我们重写）复制成一条新的 type=10000
消息，尾部加"（已保留）"再插回去。

这套映射是读 DEX 得到的，不是猜的：`e9.A1(e9)` 是克隆辅助方法，逐字段 getter/setter 成对
复制，得到 `getMsgId/setMsgId`、`I0/n1`(msgSvrId)、`getType/setType`、`getCreateTime/a1`、
`N0/s1`(talker)、`j/Z0`(content) 等；顺序与 `convertFrom()` 打印的
"msgId / msgSvrId / type / createTime / talker / flag / content" 一致，而 `c()` 在写回前
正好调用 `Z0()` 与 `setType()`，把 content 和 type 钉死。

降级：插入失败也照样挡写回（宁可没有提示也不丢消息），此时回落到 Toast；插入成功则不再弹窗。

1.2.0 修正：`setMsgId/setType/n1/a1` 声明在 `e9 → ny0.q3 → hn.c8` 的祖父类里，而
`XposedHelpers.findMethodExact` 只在传入的类上 `getDeclaredMethod`，于是全部抛
`NoSuchMethodError`，副本保留了原 msgId，插入被主键冲突挡回 -1；同时 `Ic` 的 -1 被当成成功，
所以既没有提示也没有 Toast。现在按继承链逐级查找，并且把 `id <= 0` 当作失败去试下一个插入方法。
`c()` 返回后若发现该行已被别的分支删除，会用 `E3` 取到的那份副本补回去。

1.4.0：提示改成"插完就通知"。`ee` 的实现是 `update 那一行 → doNotify() → c1(op3.l0(talker,
"update", msg, flag))`，拦掉它连通知一起没了，所以之前插的行虽然进了库，界面却完全不知道。
现在插入走 `f9.xc(tip)`——它就是 `processAddMsg` 用的 `zc(tip, false)`，内部插库后自己调用
`doNotify()` + `c1(op3.l0(talker, "insert", tip, flag))`，和微信自己收消息的路径一致，
所以提示当场出现；插入点也从"c() 返回之后"提前到"拦下 ee 的那一刻"，不再依赖 handler 后续分支。

（1.3.0 曾把 `f9.hb` 当成"插入并通知"的入口，实测反汇编它其实是
`SELECT count(msgId) FROM ...`，一次通知都不发，判断错误，已删除。）

1.4.1：提示出现的同一次撤回里，`l51.u.c()` 还会 post 一个 `l51.r` 任务，它就是
"删除本地文件"那一步——日志 `[deleteLocalFile] id:%s type:%s`，随后调用
`l51.ba.f(msg, flag)` 发出 `DeleteMsgEvent`，语音文件和原图由媒体插件删掉。只保住数据库那一行、
不保住文件，就会出现"消息还在但语音播不了、转文字失败、图片显示已清理只剩模糊缩略图"。
`l51.r` 在整个 dex 里只于 `l51.u.c()` 中被创建，所以跳过它的 `run()` 只影响模块刚保留的那条消息。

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

## 1.5.1（修复预览类型、重新进入错位、删除连坐）

- **预览错成 `[消息]`**：8.0.80 的撤回处理会就地改写 k4 取回的那一行（先 `c1`/`w3` 改正文、
  `setType` 改成提示类型），再把它交给 `Nd(J,f9,Z)`。1.5.0 在 `Nd` 拦截时才读原消息类型，
  读到的已经是提示本身，于是落到默认的 `[消息]`。现在在 `k4` 取到消息的瞬间（`onFetched`）
  就快照 `msgId/svrId/talker/field_type/field_content/field_createTime`，预览一律用快照：
  图片 `[图片]`、语音 `[语音]`、文字 `"正文"`、49 的 XML 预览等全部按原消息类型走。
  类型统一 `& 0xFFFF` 取低 16 位（微信在 `field_type` 高位放了本地标记位，如
  `0x10002710`、`0x11002712`、`0x37000031`）。
- **重新进入时先在上方、再跳到下方并多出时间戳**：提示行原来复制原消息 `createTime`，
  同一秒内与 `Nd/msgSvrId` 等排序键打平，重进聊天后不同查询路径给出的同秒顺序不一致。
  现在提示 `createTime = 原消息 + 1 秒`，按 `createTime` 排序永远是「原消息 → 提示」，
  不会再先出现在上方，也不会多出时间分隔。
- **删除原消息把提示一起删掉**：原来提示的 `field_type` 写的是裸 `10000`。微信查历史/刷新
  的 SQL 有 `not (type = 10000 and isSend != 2)` 过滤，会把裸 10000 且 isSend=0 的行排除
  （重进/删除后刷新时提示就「消失」）。微信自己生成的本地提示用的是带标记的类型
  （`f9.W2()` 检查 `0x10002710`/`0x10002712`/`0x11002712`），现在提示行也写成
  `0x10002710`，与原生撤回提示完全一致：历史查询能查到、删除原消息不会再连坐提示；
  被 `Nd` 之后若原消息行被微信删掉，也用快照重建（`restoreCopy`）而不是克隆已被改写的提示行。
- 版本 1.5.1（versionCode 1501）。

## 1.5.0（适配微信 8.0.80_3202）

8.0.80 把相关混淆名全部换掉，模块按版本 Profile 解析（`MsgStore`）：
8.0.80 用 `c61.t.c` / `com.tencent.mm.storage.g9` / `com.tencent.mm.storage.f9`，取消息 `k4`、
写回 `Nd`、插入并通知 `Yb`、清理任务 `c61.q`；8.0.79 仍走原有映射。字段统一用 ORM 列名字段
（`field_content` 等）读写，不受访问器改名影响。

提示定位到被撤回消息的下方：提示行的 createTime 复制原消息的 createTime，加上更大的 msgId，
按时间+msgId 排序就紧跟原消息。

提示文本追加原消息预览：`"xx" 撤回了一条消息（已保留）："文字"`；语音 `：[语音]`、图片 `：[图片]`，
视频/表情/名片/位置/文件/链接/小程序/转账/红包等按类型显示对应 `[...]` 标签。
