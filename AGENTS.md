# DailyFortunes
Forge 1.20.1 / Java 17, installed on both sides. Preserve the approved FortuneArt assets and mechanics in docs/gameplay.md. Pure service package must not reference Minecraft, so Manager can embed it. All JDBC/IO stays on bounded background workers. Commit before consuming physical receipts; UUID/date unique, results immutable, replacement rotates validity tokens. No fake players or pre-admission player writes. Never bundle secrets, runtime data, or test profiles. Run build and service checks before delivery. UI standards: ../pixelmcmanager/forge/pixelmcmanager-forge-1.20.1/web-console/docs/插件页面风格规范.md.

## 模组接口准则

新增或变更跨模组联动、玩家数据、Manager/Hub provider、聚合、缓存或变化通知前，必须阅读并遵循 `../pixelmcmanager/forge/pixelmcmanager-forge-1.20.1/docs/模组接口规范.md`。领域数据和规则仍由本模组拥有；保留独立运行与可选 Manager 接入。只在提交完成后通知变化，隔离 UUID/作用域/会话，不把管理或可信服务端能力自动开放给玩家。接口变更同时更新契约、兼容检查和实际迁移状态；各加载器分支须分别核对。