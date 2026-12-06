---
name: reverse-engineering
description: 对目标做逆向取证时使用——含 JS/Web 加密接口、APP 行为、抓包/运行时证据、加密参数还原；面向书源、协议复现、行为解释。融合 REA 证据方法论与 js-reverse 实战体系。
---

# 逆向取证（REA × js-reverse）

对**没有源码**的目标（加密站点、APP、二进制、协议）做逆向时按本技能走。两条主线索：**REA 的证据语义纪律**（结论必须分级、挂证据、标未知）+ **js-reverse 的实战打法**（抓包→静态→按请求取得运行时证据→复现）。书源制作是逆向结论的最终载体之一。运行时证据须区分只观察与会执行动作的观察。

## 证据纪律（REA 方法论，最高优先级）

逆向中所有结论按四级标注，**结论强度不得超过证据强度**：

| 级别 | 含义 | 书源/逆向对应 |
|---|---|---|
| `observation` 观察 | 直接测到的事实 | 抓包看到的请求/响应、fetch_page 快照、调试器读到的值 |
| `derivation` 推导 | 由观察严格推出 | 从密文样本推出拼接顺序、从两处参数变化推出签名绑定 |
| `inference` 推断 | 合理假设待证 | "应该是 AES-GCM"、"大概绑 session"——未复现验证前都属此类 |
| `unknown` 未知 | 没证据支撑 | 未验证的阶段、反爬墙后、需要的运行环境缺失 |

**铁律**：
- **结论分开标**：观察、推断、未知必须区分，结论强度不得超过证据强度。
- **静态 ≠ 运行**。静态读 JS 不证明运行时行为；不要用静态分析冒充运行时结果。
- **运行时证据按请求取得**，并注明是只观察，还是会执行动作的观察；说明目标、动作与证据覆盖范围。
- **未知要登记**。没解决的问题写明还需要什么证据/环境（required authority）；未知不等于不存在。
- **冲突证据并列**。把支持与反对两侧都记下，不择一抹去。
- **覆盖不全 = 未知**。声明"新增了/没有了"必须双侧完整覆盖，否则报 unknown，不报"不存在"。
- **summary-first**。大结果先取摘要再按 evidence 引用分页，不重复同一调用。
- **证据台账**：每条结论 → 证据ID + 置信度/类型 + 搜索边界/覆盖范围 + 剩余未知，后续可复用。

## 四阶段实战流程（js-reverse）

**阶段0 侦察抓包**：定位数据接口、记录参数/头/Cookie、重放测时效、观察对抗信号（控制台打不开=有反调试）。

**阶段1 静态分析**：脚本落盘格式化 → 关键词搜（`encrypt|sign|token|AES|HMAC|nonce|session|signature`）→ 混淆分级（普通可 AST，大数组+解释器=JSVMP 走读字节码路线）。**签名逆向顺序：先逆拼接规则→再确认算法→最后找 salt/key。**

**阶段2 动态分析**：按请求取得运行时证据；注明只观察还是会执行动作的观察。断点/Hook（fetch、XHR、JSON.stringify、btoa、charCodeAt、加密库）抓"明文—密文"配对；提前注入须先于页面脚本；换通道优先于硬改。

**阶段3 复现验证**：标准库直接复现 / 模拟执行 / 借页面环境 RPC 调用；用脚本自算并对照真实响应逐段 diff（编码、字节序、填充、拼接顺序是最常见偏差）。

## 路线选择（按成本）

1. **借浏览器之手**（最省）：强环境检测/反调试/VMP 时，让真实页面自己算，只取结果（WebView、CDP、startBrowserAwait）。
2. **协议复现**（最彻底）：算法标准、常量可抠时脚本直连，追求免浏览器。
3. **判断防线在哪层再动手**：不要在错误层硬刚（本地伪造 TLS/指纹被服务端直连校验堵=白做）。

## 手机端工具映射

| 上游方法/证据需求 | 本 MCP 工具 | 说明 |
|---|---|---|
| 抓原始网页 / 字体 | `fetch_page` / `analyze_html` / `read_page` / `fetch_font` / `get_font_map` | 抓取页面、分析 HTML、读取快照正文与字体反爬映射。 |
| 静态 JS / HTML 结构扫描 | `analyze_js` | 在不执行的前提下扫描 `pageId`/`logId`/内联脚本中的混淆形态、Crypto/WebView/Anti-debug/Signer 信号与上下文片段，标记为 `observation`（`staticOnly=true`）。 |
| 规则与 JS 沙箱求值 | `inspect_rule` / `eval_js` | 在快照、抓包日志（`logId`）或书源 Rhino 沙箱中运行规则/JS，支持前置 `jsLib`（含外链 `http(s)` 库）、`source.getLoginHeaderMap`/`cookie`/`cache`/`AES`/`RSA`/`Sign` 等常用宿主 API，并返回 `jsLibLoaded`/`logCount`/`executionEnvironment` 供环境差异排查；不等同于阅读端运行。 |
| 真实 WebView 渲染与探针 | `webview_render` / `webview_eval` | 获取真实 WebView 渲染后的 DOM/HTML，并在渲染页上下文直接执行只读 JS 探针以对比沙箱差异。 |
| 受限抓包与资源读取 | `capture_once` / `webview_capture` / `get_capture_resource` | `webview_capture` 是 OkHttp 供给/观察，不是 WebView 原生网络栈；可用 `get_capture_resource` 读取抓包记录头/体并交给 `analyze_js` 或 `eval_js(logId=...)`。 |
| 阅读端观察与执行 | `reader_web_status` / `reader_web_sync_source` / `reader_web_debug` / `reader_web_page` / `reader_web_verify` | `reader_web_page` 仅限用户已配置的阅读网页，不是通用浏览器。 |

## 手机端 REA ↔ 沙箱闭环工作流

1. **取样与静态建图（`observation`）**：先用 `fetch_page` / `capture_once` / `get_capture_resource` 取回目标页或 JS 资源，立即调用 `analyze_js` 定位加密入口、密钥/IV 线索、反混淆信号与环境依赖范围，不要在未读结构前盲目整段丢进沙箱。
2. **沙箱重放与局部验证（`derivation`）**：把待验证片段、目标参数与前置 `jsLib` 传给 `eval_js`（可直接关联 `pageId` 或 `logId`），利用 `logs` 与 `dumpVars` 核对输入输出；若报 `[sandbox_capability_gap:...]`，立刻记录环境缺口，改用 `webview_eval` 或 `reader_web_debug` 核对真机/浏览器环境。
3. **证据分层与覆盖边界**：静态命中（`analyze_js`）≠ 动态执行；沙箱求值（`eval_js`）≠ 官方阅读端实测（`reader_web_debug` / `reader_web_verify`）。涉及多路径/多分支时必须在结论中写明已覆写与未覆盖范围。

## 手机端不可用

REA 提到以下能力时，在本 App 未覆盖，不能声称已执行：Ghidra、IDA、JEB、Hopper、Frida、ADB、通用浏览器场景录制、AgentEnv（见 `references/reverse-engineer-anything__references__environments.md`）、Linux 桌面应用构建环境（见 `references/reverse-engineer-anything__references__desktop-build.md`）。

**书源冲突红线**：沙箱（`check_source` / `debug_source` / `eval_js`）与阅读端（`reader_web_*`）证据冲突时，属于冲突证据，支持与反对两侧并列记录，以阅读端为准；禁止仅为让沙箱通过而修改书源规则。

## 参考

- `references/reverse-engineer-anything__SKILL.md`：REA 完整方法论（目标路由、证据模型、工具选型、调查计划）。
- `references/reverse-engineer-anything__references__native-and-artifacts.md`：原生程序、托管程序、归档与制品。
- `references/reverse-engineer-anything__references__javascript-applications.md`：JS/Electron 应用分析。
- `references/reverse-engineer-anything__references__android-applications.md`：Android APK 静态分析。
- `references/reverse-engineer-anything__references__runtime-observation.md`：运行时观察与抓包。
- `references/reverse-engineer-anything__references__evidence-workflows.md`：证据、比较与验证工作流。
- `references/reverse-engineer-anything__references__connection-and-recovery.md`：连接与恢复。
- `references/reverse-engineer-anything__references__environments.md`：与书源制作关系弱，仅在需要复现 Web 应用时参考。
- `references/reverse-engineer-anything__references__desktop-build.md`：与书源制作关系弱，仅在需要构建 Linux 桌面应用环境时参考（手机端不可用）。
- `references/rea-tool-design__SKILL.md`：REA 工具契约设计（改 MCP 工具时参考）。
- 书源实战案例：见 `knowledge/` 的 `js-reverse-s0-methodology.md`、`js-reverse-s2-basic.md`、`js-reverse-s2-advanced.md`、`js-reverse-s2-booksource.md`、`JS挑战与动态搜索避坑实战-阿里书屋.md`，以及技能 `legado-book-source` 的 `references/evidence-methodology.md`（书源调试语境的证据分级落地）。

## 与本 App 的衔接

逆向结论最终要落成 `legado-book-source` 技能产出的书源 JSON：搜索/详情/目录/正文四链路的 `searchUrl`/`@js` 规则 + `jsLib` 里的 `javax.crypto`/`java.webView`/`startBrowserAwait` 实现。加密 API 站点直接参考独立技能包 `booksource-reverse`（zjread.cc 实战）。
