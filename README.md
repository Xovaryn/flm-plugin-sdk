# FLM 汉化面板 · 插件开发文档与官方示例

这个仓库是 **FLM 汉化面板（注入版）插件体系**的开发者文档，以及我们自己的官方插件源码，用来当示例。

> 本库同时覆盖 **FLM 5.0.4（基线）** 和 **FLM 5.0.5（新增）** 的插件写法；宿主插件接口等级两版都是 **2**。
>
> | 你的客户端 | 先读什么 |
> |---|---|
> | FLM 5.0.4 | `docs/01`～`docs/07`（5.0.4 基线；5.0.4 插件写法全在这里） |
> | FLM 5.0.5 | 先读 `docs/01`～`docs/07`，再读 **`docs/08-5.0.5-新写法与差异.md`**（新控件 `link`/`splashPreview`、后端 `api.engine` 引擎桥、5.0.5 兼容性、新 FlmPanel 方法） |
>
> 只用 5.0.4 已有能力的插件，一个包在 5.0.4 / 5.0.5 上都能用；用了 5.0.5 新能力的插件只能发 5.0.5
> （发布时 `flm_compat` 写 `5.0.5`）。具体见 `docs/08` 第 0 节和 `docs/05`。

## 插件是什么

一个插件就是一个 `.7z` 包，里面放三类东西：

| 内容 | 说明 |
|---|---|
| `classes.dex`（或可执行程序） | 真正干活的代码。宿主会把它装进 **FLM 同一个进程**里跑，可以直接用 Android API |
| `ui/<page>.json` | 声明式界面：页面上有什么控件、点什么、显示什么占位符（`<page>` 就是 `manifest.ui[].page` 的值） |
| `manifest.json` + `FLM_SIGNATURE.json` | 清单（id/版本/入口/需要的宿主接口等级…）和签名 |

插件不单独装 APK，也不单独起进程：面板负责加载、画界面、把用户操作转成一次函数调用给你。
所以插件能做的事 = 面板愿意给的宿主接口，全部**通过反射**调用（原因见 `docs/03-宿主接口.md`）。

## 目录

```
docs/
  01-运行模型.md          插件怎么被加载、生命周期、handle 契约、ctx 字段
  02-包格式与清单.md      .7z 里放什么、manifest 全字段、签名格式与信任
  03-宿主接口.md          宿主（面板）暴露的全部接口，按用途分组，标了接口等级
  04-声明式界面.md        ui/<page>.json 的写法、控件清单、占位符、action 回传、轮询
  05-宿主版本兼容.md      api / flm 字段怎么填，为什么要"按能力检测而不是按版本判断"；5.0.5 的 flm_compat
  06-打包与自测.md        编译、打 7z、签名、本地导入自测、常见坑
  07-官方示例导读.md      官方示例（5.0.4 + 5.0.5）各自演示了什么，先看哪几个文件
  08-5.0.5-新写法与差异.md 5.0.5 新增：link / splashPreview 控件、后端 api.engine 引擎桥、5.0.5 兼容性
examples/
  flm.vocal_src/          人声分离（素材接口 + 进度 + 独立 native 库 + 5 个单元测试场景）
  flm.viz_src/            音频可视化（autostart 常驻 + 自定义绘制 + 大量可调参数）
  flm.convert_src/        音频转换（纯 dex、无 native、参数化操作）
  flm.codec_src/          转码引擎（宿主无关插件的最小形态）
  flm.midiart_src/        MIDI 艺术（数据生成 + 列表渲染）
  flm.pet_src/            桌宠（浮层 + 定时器 + 自定义动画，5.0.4 快照）
  flm.vocal_test_src/     给上面人声分离写的无设备测试桩（假宿主 + 断言）
  5.0.5/
    flm.splash_src/       启动页工坊（5.0.5-only：splashPreview + link + 默认浏览器打开文档仓库）
    flm.pet_src/          5.0.5 桌宠（后端 api.engine.value('transport.state') + 文件桥交给 dex 侧）
```

## 五分钟上手：最小插件

1. **写清单** `manifest.json`：

```json
{
  "id": "flm.hello",
  "name": "示例插件",
  "version": "1.0.0",
  "api": 1,
  "runtime": "dex",
  "entry": "com.flm.hello.Main",
  "dex": "classes.dex",
  "autostart": false,
  "desc": "最小可运行插件：一个按钮，点一下让面板弹个提示。",
  "ui": [{ "page": "main", "title": "示例插件", "data": true }]
}
```

2. **写入口类**（只需要一个 `handle`）：

```java
package com.flm.hello;

public class Main {
    /** 必需：一问一答，返回 JSON 字符串。 */
    public String handle(String op, String argsJson) {
        if ("hello".equals(op)) return "{\"text\":\"你好，插件跑起来了\"}";
        return "{\"text\":\"收到操作：" + op + "\"}";
    }
}
```

3. **写界面** `ui/main.json`（占位符 `{text}` 由 `handle` 返回的 JSON 填充）：

```json
{
  "type": "page",
  "title": { "text": "示例插件" },
  "children": [
    { "type": "title", "text": "示例插件", "desc": "最小可运行插件" },
    { "type": "card", "top": 12, "children": [
      { "type": "row", "label": "状态", "value": "{text}" },
      { "type": "button", "text": "打个招呼", "h": 40, "top": 8, "action": "hello" }
    ]}
  ]
}
```

4. **编译 + 打包 + 签名**（命令细节见 `docs/06-打包与自测.md`）：`javac` → `d8` → `7z a` → 签名。

5. **本地自测**：面板「插件 → 导入插件包」选那个 `.7z`，进去点一下按钮。

## 三条硬规矩

1. **只能通过反射调宿主**：宿主的 dex 过了 R8（混淆 + 字符串加密），插件若静态引用宿主类，构建时会被删掉或改名，运行期直接崩。写法见 `examples/flm.vocal_src/com/flm/vocal/Host.java`。
2. **清单里的 `api` 写你真正用到的最低接口等级**：写大了老面板会判"不兼容"；写小了会调到不存在的方法。等级表见 `docs/05-宿主版本兼容.md`。
   5.0.5 的新增能力（`link`/`splashPreview`、后端 `api.engine`）**不会**让 `api` 等级变大（仍是 2）；它们只能靠 `flm` / `flm_compat = 5.0.5` 限定，见 `docs/08`。
3. **不要硬编码宿主的版本号、路径、域名**：路径从 `ctx` 拿（`filesDir`/`extDir`/`dir`），版本用能力检测（方法在不在），网络与下载交给宿主接口。这一条是踩过坑的——早期有插件把地址写死在代码里，后来换域名得重新发包。

## 关于本库的边界

- **不放任何分发链接**：插件包、下载地址、官方站点的 URL 都不在本库里；需要时由官方渠道提供。
- **不放签名私钥**：私钥只在发布机上（仓库里只有验证用的公钥）。
- `flm.netease_src`（音乐下载）没有放进本库：它依赖第三方服务接口，不适合作为示例。
