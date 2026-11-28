# Activity Monitor 开发知识库

面向**后续开发**的内部知识库：要改哪块代码、影响谁、有什么坑。

- 库本体在 `.kb/kb.sqlite`（随仓库提交，clone 即可用 `kb_search`/`kb_rag` 检索，无需 Python/模型）。
- 改了 `docs/kb/*.md` 必须重跑 `tools/kb-build.ps1` 并**一起提交** `.kb/kb.sqlite`，否则库里还是旧内容。

## 文档地图

| 文档 | 回答什么问题 | 先看它的时机 |
|---|---|---|
| [01-architecture.md](./01-architecture.md) | 两个进程怎么分工、数据怎么流、分层与线程模型、扩展点速查表 | **从这里开始** |
| [02-hook-side.md](./02-hook-side.md) | Hook 侧：hook 哪两个方法、怎么收集 extras、写哪个目录、为什么不能抛异常 | 改 `ActivityHooker` / 加事件字段 |
| [03-read-path-shizuku.md](./03-read-path-shizuku.md) | 模块侧怎么用 Shizuku/Sui 起特权进程读回日志、怎么判成败、三种不可用状态 | 改读取通道 / 排查"没记录" |
| [04-ui-and-state.md](./04-ui-and-state.md) | Compose 界面、ViewModel 状态机、每个交互的完整调用链、旋转保持 | 改界面 / 加筛选 / 加列表字段 |
| [05-disable-and-safety.md](./05-disable-and-safety.md) | 禁用/恢复的完整时序、危险组件三档守卫、动态角色探测、禁用历史 | 改 `ComponentDisabler` / 加危险规则 |
| [06-event-format.md](./06-event-format.md) | 事件行的字节级格式、转义表、加字段的兼容做法 | 动 `HookEventCodec` / `HookExtras`（**必读**） |
| [07-build-release-ci.md](./07-build-release-ci.md) | 依赖版本、SDK、版本号注入、签名、R8、GitHub Actions 发布 | 出包 / 改版本号 / 改包名 |
| [08-tests.md](./08-tests.md) | 19 个 JVM 单测覆盖什么、真机验证清单、新增功能该在哪层加测试 | 提交前 |

## 本轮新增能力的入口

| 能力 | 从哪看起 |
|---|---|
| 本地历史归档（清空 / 移出作用域不再抹掉历史） | [01-architecture.md](./01-architecture.md) 的「已落地的三条新链路」 + `RecordArchive` |
| 诊断面板（为什么这个应用一条记录都没有） | [03-read-path-shizuku.md](./03-read-path-shizuku.md) 第 6 节 + [02-hook-side.md](./02-hook-side.md) 第 5.5 节 |
| 敏感 URI 打码 | [02-hook-side.md](./02-hook-side.md) 第 5.5 节 + `SensitiveUri` |
| 按包 / Activity 筛选面板、5 分钟窗口、刷新节流 | [04-ui-and-state.md](./04-ui-and-state.md) 第 11.5 节 |
| `onResume` 事件与 create/resume 去重 | [02-hook-side.md](./02-hook-side.md) 第 5.5 节 + [06-event-format.md](./06-event-format.md) |

## 仓库里已有的两份一手材料

- [README.md](../../README.md)：面向使用者的功能说明与构建/发布流程。
- [开发经验总结.md](../../开发经验总结.md)：**真机实测**踩过的坑（包可见性、Sui 初始化、Compose 缺 key、
  find 退出码、线程泄漏、R8、gitignore 顺序…），每条都带现象与根因，遇到怪问题先翻它。
- [测试列表.md](../../测试列表.md)：全局测试时按表执行；平时只测改动部分。

## 检索约定

- 语料是中文：用中文术语串检索，不要用整句英文问句。
- 问"改哪里"时带上具体类名，命中率最高（如"ComponentDisabler 参数化调用"）。
- 跨文献综合、要背景或对比时才用 `depth: "deep"`，其余用默认 quick。

## 重建

```powershell
pwsh -File tools/kb-build.ps1            # 增量重建（入库 docs/kb/*.md + 根目录 *.md）
pwsh -File tools/kb-build.ps1 -Force     # 强制重新解析全部文档
```
