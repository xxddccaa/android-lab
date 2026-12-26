# Android 实战实验室 · 渐进式学习大纲（20 个微型实验）

> 每篇配套文章遵循「5 段快乐阅读模板」：
> 1. 一句话直觉 + 跨栈类比（Go / React / Linux）
> 2. 踩坑版 vs 正解版真实可跑实验代码 + 实测输出
> 3. 一张 Mermaid 底层原理图
> 4. 3 个直击盲区的灵魂反问 Q&A
> 5. 1 个 5 分钟手痒小挑战

## 阶段 1：现代 Android 地基（Kotlin & 协程）
- **Lab 01**：Kotlin 协程与结构化并发（对比 Go goroutine：为什么 `GlobalScope` 是泄漏陷阱，`SupervisorJob` 如何隔离故障）
- **Lab 02**：`Flow` / `StateFlow` / `SharedFlow` 实战（冷流 vs 热流、背压与防抖）
- **Lab 03**：协程取消传播与异常处理陷阱（`CancellationException` 千万别吞、`withContext(NonCancellable)`）
- **Lab 04**：Kotlin 类型系统精华（`sealed class` 状态机、值类、扩展函数、委托属性）

## 阶段 2：Jetpack Compose 声明式 UI
- **Lab 05**：Compose 心智模型与状态驱动（对比 React：Slot Table 与 `remember` / `rememberSaveable`）
- **Lab 06**：重组（Recomposition）踩坑实验（为什么 Lambda / 不稳定集合导致过度重组，实测重组计数）
- **Lab 07**：副作用 API 全景（`LaunchedEffect` / `DisposableEffect` / `SideEffect` / `produceState`）
- **Lab 08**：自定义 Layout、手势与丝滑动画（`Modifier` 链顺序为什么生死攸关）

## 阶段 3：现代架构与本地持久化
- **Lab 09**：`ViewModel` + UDF 单向数据流与屏幕旋转存活原理
- **Lab 10**：Room + Flow 离线优先架构（单源真相 SSOT 与事务迁移）
- **Lab 11**：OkHttp / Retrofit / SSE / WebSocket 实时流客户端（断线重连与心跳退避）
- **Lab 12**：依赖注入与模块化（Hilt / 手动 DI 容器对比，如何写出秒跑的纯 JVM 单测）

## 阶段 4：Android 系统底层硬核
- **Lab 13**：Activity / Fragment / Process 生命周期与低内存杀进程恢复（`SavedStateHandle`）
- **Lab 14**：`Handler` / `Looper` / `MessageQueue` 与主线程卡顿（ANR / Choreographer 16.6ms 掉帧真相）
- **Lab 15**：Binder IPC 原理与跨进程通信实战（为什么 Android 不用传统 Linux Socket/Pipe）
- **Lab 16**：后台任务与通知保活真相（`WorkManager`、Foreground Service、Doze 省电限制）

## 阶段 5：端到端实战闭环（为自研客户端练兵）
- **Lab 17**：移动端 Markdown + 代码高亮 + 流式打字机渲染优化
- **Lab 18**：安全存储与鉴权（Android Keystore + Encrypted DataStore + Token 刷新拦截器）
- **Lab 19**：冷启动与渲染性能优化（Baseline Profiles、Perfetto / Macrobenchmark 实测）
- **Lab 20**：综合小项目：把前面所有积木拼成一台轻量「实时任务监控与对话」Android App
